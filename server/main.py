from contextlib import asynccontextmanager
from datetime import datetime, timezone, timedelta
from email.utils import parsedate_to_datetime
from uuid import UUID
import asyncio
from pathlib import Path
import logging
from typing import Dict, List, Literal, Optional
import hmac
import json
import os
import sqlite3
import urllib.error
import urllib.request

from fastapi import Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import HTMLResponse, JSONResponse
from pydantic import BaseModel, Field, StrictInt, StrictStr, validator

DB_PATH = Path(__file__).parent / "spoonwatch.db"
MAX_BODY_BYTES = 1_048_576
MAX_BATCH_EVENTS = 100
MAX_ITEMS_PER_EVENT = 100
MAX_GP = 2_000_000_000_000
MAX_OUTBOX_ATTEMPTS = 10
OUTBOX_POLL_SECONDS = 2
logger = logging.getLogger("spoonwatch.outbox")


@asynccontextmanager
async def lifespan(app):
    init_db()
    with sqlite3.connect(DB_PATH, timeout=10) as conn:
        # Recover work leased by a process that stopped before recording its result.
        conn.execute("UPDATE discord_outbox SET status = 'pending' WHERE status = 'sending'")
        conn.commit()
    worker = asyncio.create_task(discord_outbox_worker())
    try:
        yield
    finally:
        worker.cancel()
        try:
            await worker
        except asyncio.CancelledError:
            pass


app = FastAPI(lifespan=lifespan)

# Load the optional local .env before validating deployment configuration.
env_file = Path(__file__).parent.parent / ".env"
if env_file.exists():
    for line in env_file.read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            key, value = line.split("=", 1)
            os.environ.setdefault(key.strip(), value.strip())


def load_group_tokens() -> Dict[str, List[str]]:
    raw = os.getenv("SPOONWATCH_GROUP_TOKENS", "")
    if not raw:
        raise RuntimeError("SPOONWATCH_GROUP_TOKENS must be configured before startup")
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise RuntimeError("SPOONWATCH_GROUP_TOKENS must be valid JSON") from exc
    if not isinstance(parsed, dict) or not parsed:
        raise RuntimeError("SPOONWATCH_GROUP_TOKENS must map group codes to token arrays")
    result: Dict[str, List[str]] = {}
    seen = set()
    for group, tokens in parsed.items():
        if not isinstance(group, str) or not group.strip() or len(group) > 64:
            raise RuntimeError("SPOONWATCH_GROUP_TOKENS contains an invalid group code")
        if not isinstance(tokens, list) or not tokens:
            raise RuntimeError("Each group must have at least one bearer token")
        clean = []
        for token in tokens:
            if not isinstance(token, str) or len(token) < 24 or len(token) > 512:
                raise RuntimeError("Bearer tokens must be strings between 24 and 512 characters")
            if token in seen:
                raise RuntimeError("A bearer token must not be assigned more than once")
            seen.add(token)
            clean.append(token)
        result[group] = clean
    return result


def load_discord_min_gp() -> int:
    raw = os.getenv("DISCORD_MIN_GP", "1000000")
    try:
        value = int(raw)
    except ValueError as exc:
        raise RuntimeError("DISCORD_MIN_GP must be an integer") from exc
    if value < 0 or value > MAX_GP:
        raise RuntimeError(f"DISCORD_MIN_GP must be between 0 and {MAX_GP}")
    return value


GROUP_TOKENS = load_group_tokens()
DISCORD_MIN_GP = load_discord_min_gp()


class EventItem(BaseModel):
    id: StrictInt = Field(gt=0, le=10_000_000)
    name: Optional[StrictStr] = Field(default=None, max_length=100)
    qty: StrictInt = Field(default=1, gt=0, le=2_000_000_000)
    value: StrictInt = Field(default=0, ge=0, le=MAX_GP)

    class Config:
        extra = "forbid"


class EventPayload(BaseModel):
    rsn: StrictStr
    type: Literal["LOOT", "CLOG", "PET", "DEATH"]
    source: StrictStr = Field(min_length=1, max_length=200)
    createdAt: Optional[StrictStr] = Field(default=None, max_length=64)
    totalValue: StrictInt = Field(default=0, ge=0, le=MAX_GP)
    items: List[EventItem] = Field(default_factory=list, max_items=MAX_ITEMS_PER_EVENT)
    eventId: Optional[StrictStr] = Field(default=None, min_length=36, max_length=36)

    @validator("eventId")
    def validate_event_id(cls, value: Optional[str]) -> Optional[str]:
        if value is None:
            return None
        try:
            parsed = UUID(value)
        except (ValueError, AttributeError) as exc:
            raise ValueError("eventId must be a UUID") from exc
        if str(parsed) != value.lower():
            raise ValueError("eventId must use canonical UUID format")
        return str(parsed)

    @validator("rsn")
    def normalize_rsn(cls, value: str) -> str:
        value = value.strip()
        if not 1 <= len(value) <= 12:
            raise ValueError("rsn must contain 1 to 12 non-whitespace characters")
        return value

    @validator("source")
    def normalize_source(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("source must not be blank")
        return value

    class Config:
        extra = "forbid"


class EventBatch(BaseModel):
    groupCode: StrictStr = Field(min_length=1, max_length=64)
    events: List[EventPayload] = Field(min_items=1, max_items=MAX_BATCH_EVENTS)

    @validator("groupCode")
    def normalize_group(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("groupCode must not be blank")
        return value

    class Config:
        extra = "forbid"


class BodyLimitMiddleware:
    """Reject oversized request bodies while streaming, before JSON/Pydantic parsing."""
    def __init__(self, app, max_bytes: int):
        self.app = app
        self.max_bytes = max_bytes

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope.get("method") not in ("POST", "PUT", "PATCH"):
            await self.app(scope, receive, send)
            return

        received = 0
        too_large = False

        # Buffer only up to the limit. The wrapped receive replays the bounded body.
        chunks = []
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            if message["type"] != "http.request":
                continue
            chunk = message.get("body", b"")
            received += len(chunk)
            if received > self.max_bytes:
                too_large = True
                break
            chunks.append(chunk)
            if not message.get("more_body", False):
                break

        if too_large:
            response = JSONResponse({"detail": "Request body exceeds 1 MB"}, status_code=413)
            await response(scope, receive, send)
            return

        body = b"".join(chunks)
        sent = False

        async def replay_receive():
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": body, "more_body": False}
            return {"type": "http.request", "body": b"", "more_body": False}

        await self.app(scope, replay_receive, send)


app.add_middleware(BodyLimitMiddleware, max_bytes=MAX_BODY_BYTES)


def authorized_groups(
    authorization: Optional[str] = Header(default=None),
) -> set:
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=401, detail="Bearer token required")
    supplied = authorization[7:].strip()
    if not supplied:
        raise HTTPException(status_code=401, detail="Bearer token required")

    allowed = set()
    matched = False
    # Compare against every configured candidate; never log or echo the supplied token.
    for candidate_group, tokens in GROUP_TOKENS.items():
        for candidate in tokens:
            equal = hmac.compare_digest(supplied, candidate)
            matched = matched or equal
            if equal:
                allowed.add(candidate_group)
    if not matched:
        raise HTTPException(status_code=401, detail="Invalid bearer token")
    return allowed


def require_group_access(requested_group: str, allowed_groups: set) -> str:
    if requested_group not in allowed_groups:
        raise HTTPException(status_code=403, detail="Token is not authorized for this group")
    return requested_group


def init_db():
    """Apply additive, transactional SQLite migrations without rewriting legacy rows."""
    with sqlite3.connect(DB_PATH, timeout=10) as conn:
        conn.execute("PRAGMA foreign_keys = ON")
        conn.execute("BEGIN IMMEDIATE")
        version = conn.execute("PRAGMA user_version").fetchone()[0]
        if version > 2:
            raise RuntimeError(f"Database schema version {version} is newer than this application")

        if version < 1:
            conn.execute("""
                CREATE TABLE IF NOT EXISTS events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_code TEXT NOT NULL,
                    rsn TEXT,
                    event_type TEXT,
                    source TEXT,
                    total_value INTEGER,
                    payload_json TEXT NOT NULL,
                    received_at TEXT NOT NULL
                )
            """)
            conn.execute("PRAGMA user_version = 1")
            version = 1

        if version < 2:
            columns = {row[1] for row in conn.execute("PRAGMA table_info(events)")}
            if "event_id" not in columns:
                conn.execute("ALTER TABLE events ADD COLUMN event_id TEXT")
            conn.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_events_group_event_id
                ON events(group_code, event_id)
            """)
            conn.execute("""
                CREATE TABLE IF NOT EXISTS discord_outbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_row_id INTEGER NOT NULL REFERENCES events(id),
                    payload_json TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending'
                        CHECK(status IN ('pending', 'sending', 'sent', 'failed')),
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_attempt_at TEXT NOT NULL,
                    last_error TEXT,
                    created_at TEXT NOT NULL,
                    sent_at TEXT
                )
            """)
            conn.execute("""
                CREATE INDEX IF NOT EXISTS idx_discord_outbox_due
                ON discord_outbox(status, next_attempt_at, id)
            """)
            conn.execute("PRAGMA user_version = 2")
        conn.commit()


def _claim_outbox_item():
    now = datetime.now(timezone.utc).isoformat()
    with sqlite3.connect(DB_PATH, timeout=10) as conn:
        conn.execute("BEGIN IMMEDIATE")
        row = conn.execute(
            """SELECT id, payload_json, attempts FROM discord_outbox
               WHERE status = 'pending' AND next_attempt_at <= ?
               ORDER BY id LIMIT 1""",
            (now,),
        ).fetchone()
        if row is None:
            conn.commit()
            return None
        changed = conn.execute(
            "UPDATE discord_outbox SET status = 'sending', attempts = attempts + 1 WHERE id = ? AND status = 'pending'",
            (row[0],),
        ).rowcount
        conn.commit()
        if not changed:
            return None
        return {"id": row[0], "payload": row[1], "attempt": row[2] + 1}


def _send_discord_webhook(webhook_url: str, payload_json: str):
    request = urllib.request.Request(
        webhook_url,
        data=payload_json.encode("utf-8"),
        headers={"Content-Type": "application/json", "User-Agent": "SpoonWatch"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            response.read()
            return {"ok": 200 <= response.status < 300, "status": response.status}
    except urllib.error.HTTPError as exc:
        retry_after = exc.headers.get("Retry-After")
        return {"ok": False, "status": exc.code, "retry_after": retry_after, "error": f"HTTP {exc.code}"}
    except Exception as exc:
        return {"ok": False, "status": None, "error": str(exc)[:500]}


def _retry_delay(result, attempt: int) -> int:
    if result.get("status") == 429:
        raw = result.get("retry_after")
        if raw:
            try:
                return max(1, min(3600, int(float(raw) + 0.999)))
            except ValueError:
                try:
                    when = parsedate_to_datetime(raw)
                    return max(1, min(3600, int((when - datetime.now(timezone.utc)).total_seconds())))
                except (TypeError, ValueError, OverflowError):
                    pass
    return min(3600, 5 * (2 ** min(attempt - 1, 9)))


def _finish_outbox_item(item, result):
    now = datetime.now(timezone.utc)
    if result.get("ok"):
        with sqlite3.connect(DB_PATH, timeout=10) as conn:
            conn.execute(
                "UPDATE discord_outbox SET status = 'sent', sent_at = ?, last_error = NULL WHERE id = ?",
                (now.isoformat(), item["id"]),
            )
            conn.commit()
        return

    status = result.get("status")
    transient = status is None or status in (408, 425, 429) or status >= 500
    terminal = not transient or item["attempt"] >= MAX_OUTBOX_ATTEMPTS
    if terminal:
        new_status = "failed"
        next_attempt = now.isoformat()
    else:
        new_status = "pending"
        next_attempt = (now + timedelta(seconds=_retry_delay(result, item["attempt"]))).isoformat()
    with sqlite3.connect(DB_PATH, timeout=10) as conn:
        conn.execute(
            """UPDATE discord_outbox
               SET status = ?, next_attempt_at = ?, last_error = ?
               WHERE id = ?""",
            (new_status, next_attempt, result.get("error", "Webhook delivery failed")[:500], item["id"]),
        )
        conn.commit()


async def discord_outbox_worker():
    while True:
        webhook_url = os.getenv("DISCORD_WEBHOOK_URL", "").strip()
        if not webhook_url:
            await asyncio.sleep(OUTBOX_POLL_SECONDS)
            continue
        try:
            item = _claim_outbox_item()
        except Exception:
            logger.exception("Unable to claim Discord outbox work")
            await asyncio.sleep(OUTBOX_POLL_SECONDS)
            continue
        if item is None:
            await asyncio.sleep(OUTBOX_POLL_SECONDS)
            continue
        try:
            result = await asyncio.to_thread(_send_discord_webhook, webhook_url, item["payload"])
            _finish_outbox_item(item, result)
        except Exception:
            logger.exception("Discord outbox worker failed while processing row %s", item["id"])
            # A DB/worker error must not kill the lifespan task. A restart also
            # recovers rows left as sending.
            try:
                with sqlite3.connect(DB_PATH, timeout=10) as conn:
                    conn.execute(
                        """UPDATE discord_outbox
                           SET status = 'pending',
                               next_attempt_at = ?,
                               last_error = ?
                           WHERE id = ? AND status = 'sending'""",
                        (
                            (datetime.now(timezone.utc) + timedelta(seconds=30)).isoformat(),
                            "Outbox worker internal error",
                            item["id"],
                        ),
                    )
                    conn.commit()
            except Exception:
                logger.exception("Unable to restore Discord outbox row %s", item["id"])
                await asyncio.sleep(OUTBOX_POLL_SECONDS)


init_db()


@app.post("/events")
async def receive_events(batch: EventBatch, allowed_groups: set = Depends(authorized_groups)):
    group_code = require_group_access(batch.groupCode, allowed_groups)
    now = datetime.now(timezone.utc).isoformat()
    events = [event.dict(exclude_none=True) for event in batch.events]
    accepted = 0
    deduplicated = 0
    webhook_url = os.getenv("DISCORD_WEBHOOK_URL", "").strip()

    # Event insert and outbox enqueue commit atomically. Duplicate event IDs never
    # produce a second notification. Legacy clients without eventId remain accepted.
    with sqlite3.connect(DB_PATH, timeout=10) as conn:
        conn.execute("PRAGMA foreign_keys = ON")
        conn.execute("BEGIN IMMEDIATE")
        for ev in events:
            event_id = ev.get("eventId")
            cursor = conn.execute(
                """INSERT OR IGNORE INTO events
                   (group_code, event_id, rsn, event_type, source, total_value, payload_json, received_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    group_code,
                    event_id,
                    ev["rsn"],
                    ev["type"],
                    ev["source"],
                    ev.get("totalValue", 0),
                    json.dumps(ev, allow_nan=False),
                    now,
                ),
            )
            if cursor.rowcount == 0:
                deduplicated += 1
                continue

            accepted += 1
            event_row_id = cursor.lastrowid
            meets_threshold = ev["type"] != "LOOT" or ev.get("totalValue", 0) >= DISCORD_MIN_GP
            if webhook_url and meets_threshold:
                message = (
                    f"**{ev['rsn']} - {ev['type']}** | {ev['source']} "
                    f"({ev.get('totalValue', 0):,} gp)"
                )
                if event_id:
                    message += f" · event {event_id}"
                outbox_payload = json.dumps({"content": message}, allow_nan=False)
                conn.execute(
                    """INSERT INTO discord_outbox
                       (event_row_id, payload_json, status, attempts, next_attempt_at, created_at)
                       VALUES (?, ?, 'pending', 0, ?, ?)""",
                    (event_row_id, outbox_payload, now, now),
                )
        conn.commit()

    print(
        f"[{datetime.now().strftime('%H:%M:%S')}] Accepted {accepted}, "
        f"deduplicated {deduplicated} event(s) for an authorized group"
    )
    return {
        "status": "ok",
        "received": len(events),
        "accepted": accepted,
        "deduplicated": deduplicated,
    }


@app.get("/events")
def get_events(
    groupCode: str = Query(..., min_length=1, max_length=64),
    limit: int = Query(50, ge=1, le=200),
    allowed_groups: set = Depends(authorized_groups),
):
    group_code = require_group_access(groupCode.strip(), allowed_groups)
    with sqlite3.connect(DB_PATH) as conn:
        rows = conn.execute(
            "SELECT id, group_code, rsn, event_type, source, total_value, payload_json, received_at, event_id FROM events WHERE group_code = ? ORDER BY id DESC LIMIT ?",
            (group_code, limit),
        ).fetchall()

    return {
        "groupCode": group_code,
        "count": len(rows),
        "events": [
            {
                "id": row[0],
                "groupCode": row[1],
                "rsn": row[2],
                "type": row[3],
                "source": row[4],
                "totalValue": row[5],
                "isEstimated": True,
                "data": json.loads(row[6]),
                "receivedAt": row[7],
                "eventId": row[8],
            }
            for row in rows
        ],
    }


@app.get("/feed", response_class=HTMLResponse)
def feed_page():
    return """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>SpoonWatch Feed</title>
  <style>
    body { font-family: system-ui, sans-serif; background: #141414; color: #eaeaea; max-width: 820px; margin: 2rem auto; padding: 0 1rem; }
    header { display: flex; flex-wrap: wrap; gap: .5rem; align-items: center; margin-bottom: 1.5rem; }
    h1 { width: 100%; margin: 0 0 .5rem; font-size: 1.4rem; color: #f0c040; }
    input, button { padding: .5rem .7rem; border-radius: 6px; border: 1px solid #444; background: #222; color: #eee; }
    button { background: #f0c040; color: #111; font-weight: 600; cursor: pointer; border: 0; }
    .card { background: #1e1e1e; border: 1px solid #2c2c2c; border-radius: 8px; padding: .85rem 1rem; margin-bottom: .75rem; }
    .top { display: flex; justify-content: space-between; gap: 1rem; font-weight: 600; }
    .meta { font-size: .82rem; color: #999; }
    .items { font-size: .9rem; margin-top: .4rem; color: #ccc; }
  </style>
</head>
<body>
  <header>
    <h1>SpoonWatch Feed</h1>
    <input id="group" autocomplete="off" placeholder="Group code" aria-label="Group code">
    <input id="token" type="password" autocomplete="off" placeholder="API token" aria-label="API token">
    <button id="refresh">Refresh</button>
  </header>
  <p id="status" class="meta">Enter your group code and API token to load the feed. The token is kept only in this page's memory.</p>
  <div id="list"></div>
  <script>
    const node = (tag, className, text) => {
      const el = document.createElement(tag);
      if (className) el.className = className;
      if (text !== undefined) el.textContent = text;
      return el;
    };
    async function load() {
      const group = document.getElementById("group").value.trim();
      const token = document.getElementById("token").value.trim();
      const status = document.getElementById("status");
      const list = document.getElementById("list");
      if (!group || !token) { status.textContent = "Enter both group code and API token."; return; }
      try {
        const url = "/events?groupCode=" + encodeURIComponent(group) + "&limit=50";
        const response = await fetch(url, { headers: { "Authorization": "Bearer " + token } });
        if (response.status === 401) throw new Error("Unauthorized: check your API token.");
        if (response.status === 403) throw new Error("Forbidden: this token is not authorized for that group.");
        if (!response.ok) throw new Error("HTTP " + response.status);
        const data = await response.json();
        list.replaceChildren();
        for (const event of (Array.isArray(data.events) ? data.events : [])) {
          const card = node("div", "card");
          const top = node("div", "top");
          top.append(node("span", "", (event.rsn || "Unknown") + " - " + (event.type || "EVENT")));
          top.append(node("span", "", event.totalValue ? Number(event.totalValue).toLocaleString() + " gp est." : ""));
          card.append(top);
          card.append(node("div", "meta", (event.source || "") + " | " + new Date(event.receivedAt).toLocaleString()));
          const items = Array.isArray(event.data && event.data.items) ? event.data.items : [];
          if (items.length) {
            const labels = items.map(item => (item.name || ("Item #" + item.id)) + " x" + (item.qty ?? item.quantity ?? 1));
            card.append(node("div", "items", labels.join(", ")));
          }
          list.append(card);
        }
        status.textContent = "Loaded " + (data.events || []).length + " event(s).";
      } catch (error) {
        list.replaceChildren();
        status.textContent = error.message;
      }
    }
    document.getElementById("refresh").addEventListener("click", load);
    document.getElementById("group").addEventListener("keydown", event => { if (event.key === "Enter") load(); });
    document.getElementById("token").addEventListener("keydown", event => { if (event.key === "Enter") load(); });
  </script>
</body>
</html>"""
