from datetime import datetime, timezone
from pathlib import Path
from typing import Dict, List, Literal, Optional
import hmac
import json
import os
import sqlite3
import urllib.request

from fastapi import Depends, FastAPI, Header, HTTPException, Query
from fastapi.responses import HTMLResponse, JSONResponse
from pydantic import BaseModel, Field, StrictInt, StrictStr, validator

app = FastAPI()
DB_PATH = Path(__file__).parent / "spoonwatch.db"
MAX_BODY_BYTES = 1_048_576
MAX_BATCH_EVENTS = 100
MAX_ITEMS_PER_EVENT = 100
MAX_GP = 2_000_000_000_000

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
    with sqlite3.connect(DB_PATH) as conn:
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
        conn.commit()


init_db()


@app.post("/events")
async def receive_events(batch: EventBatch, allowed_groups: set = Depends(authorized_groups)):
    group_code = require_group_access(batch.groupCode, allowed_groups)
    now = datetime.now(timezone.utc).isoformat()
    events = [event.dict(exclude_none=True) for event in batch.events]

    with sqlite3.connect(DB_PATH) as conn:
        for ev in events:
            conn.execute(
                "INSERT INTO events (group_code, rsn, event_type, source, total_value, payload_json, received_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (
                    group_code,
                    ev["rsn"],
                    ev["type"],
                    ev["source"],
                    ev.get("totalValue", 0),
                    json.dumps(ev, allow_nan=False),
                    now,
                ),
            )
        conn.commit()
        webhook_url = os.getenv("DISCORD_WEBHOOK_URL", "")

    if webhook_url:
        for ev in events:
            if ev["type"] == "LOOT" and ev.get("totalValue", 0) < DISCORD_MIN_GP:
                continue
            msg = f"**{ev['rsn']} - {ev['type']}** | {ev['source']} ({ev.get('totalValue', 0):,} gp)"
            req = urllib.request.Request(
                webhook_url,
                data=json.dumps({"content": msg}).encode(),
                headers={"Content-Type": "application/json", "User-Agent": "SpoonWatch"},
                method="POST",
            )
            urllib.request.urlopen(req, timeout=5)

    print(f"[{datetime.now().strftime('%H:%M:%S')}] Saved {len(events)} event(s) for an authorized group")
    return {"status": "ok", "received": len(events)}


@app.get("/events")
def get_events(
    groupCode: str = Query(..., min_length=1, max_length=64),
    limit: int = Query(50, ge=1, le=200),
    allowed_groups: set = Depends(authorized_groups),
):
    group_code = require_group_access(groupCode.strip(), allowed_groups)
    with sqlite3.connect(DB_PATH) as conn:
        rows = conn.execute(
            "SELECT id, group_code, rsn, event_type, source, total_value, payload_json, received_at FROM events WHERE group_code = ? ORDER BY id DESC LIMIT ?",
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
