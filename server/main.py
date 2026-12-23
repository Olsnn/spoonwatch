from fastapi import FastAPI, Query, Request
from datetime import datetime, timezone
import json
import os, sqlite3, urllib.request
from pathlib import Path

app = FastAPI()
DB_PATH = Path(__file__).parent / "spoonwatch.db"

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

env_file = Path(__file__).parent.parent / ".env"
if env_file.exists():
    for line in env_file.read_text().splitlines():
        if "=" in line and not line.strip().startswith("#"):
            k, v = line.split("=", 1)
            os.environ.setdefault(k.strip(), v.strip())
init_db()

@app.post("/events")
async def receive_events(request: Request):
    body = await request.json()
    group_code = body.get("groupCode", "UNKNOWN")
    events = body.get("events", [])
    now = datetime.now(timezone.utc).isoformat()

    with sqlite3.connect(DB_PATH) as conn:
        for ev in events:
            conn.execute(
                "INSERT INTO events (group_code, rsn, event_type, source, total_value, payload_json, received_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (
                    group_code,
                    ev.get("rsn"),
                    ev.get("type"),
                    ev.get("source"),
                    ev.get("totalValue", 0),
                    json.dumps(ev),
                    now,
                ),
            )
        conn.commit()

        url = os.getenv("DISCORD_WEBHOOK_URL", "")
    if url:
        min_gp = int(os.getenv("DISCORD_MIN_GP", "1000000"))
        for ev in events:
            if ev.get("type") == "LOOT" and ev.get("totalValue", 0) < min_gp:
                continue
            msg = f"**{ev.get('rsn')} - {ev.get('type')}** | {ev.get('source')} ({ev.get('totalValue', 0):,} gp)"
            req = urllib.request.Request(url, data=json.dumps({"content": msg}).encode(), headers={"Content-Type": "application/json", "User-Agent": "SpoonWatch"}, method="POST")
            urllib.request.urlopen(req, timeout=5)
    print(f"[{datetime.now().strftime('%H:%M:%S')}] Saved {len(events)} event(s) for group: {group_code}")
    return {"status": "ok", "received": len(events)}

@app.get("/events")
def get_events(groupCode: str = Query(...), limit: int = Query(50, ge=1, le=200)):
    with sqlite3.connect(DB_PATH) as conn:
        rows = conn.execute(
            "SELECT id, group_code, rsn, event_type, source, total_value, payload_json, received_at FROM events WHERE group_code = ? ORDER BY id DESC LIMIT ?",
            (groupCode, limit),
        ).fetchall()

    return {
        "groupCode": groupCode,
        "count": len(rows),
        "events": [
            {
                "id": r[0],
                "groupCode": r[1],
                "rsn": r[2],
                "type": r[3],
                "source": r[4],
                "totalValue": r[5],
                "data": json.loads(r[6]),
                "receivedAt": r[7],
            }
            for r in rows
        ],
    }

from fastapi.responses import HTMLResponse

@app.get("/feed", response_class=HTMLResponse)
def feed_page():
    return """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="UTF-8">
  <title>SpoonWatch Feed</title>
  <style>
    body { font-family: system-ui, sans-serif; background: #141414; color: #eaeaea; max-width: 820px; margin: 2rem auto; padding: 0 1rem; }
    header { display: flex; gap: 0.5rem; align-items: center; margin-bottom: 1.5rem; }
    h1 { margin: 0 auto 0 0; font-size: 1.4rem; color: #f0c040; }
    input, button { padding: 0.45rem 0.7rem; border-radius: 6px; border: 1px solid #333; background: #222; color: #eee; }
    button { background: #f0c040; color: #111; font-weight: 600; cursor: pointer; border: none; }
    .card { background: #1e1e1e; border: 1px solid #2c2c2c; border-radius: 8px; padding: 0.85rem 1rem; margin-bottom: 0.75rem; }
    .top { display: flex; justify-content: space-between; font-weight: 600; margin-bottom: 0.25rem; }
    .meta { font-size: 0.82rem; color: #999; }
    .items { font-size: 0.9rem; margin-top: 0.4rem; color: #ccc; }
  </style>
</head>
<body>
  <header>
    <h1>SpoonWatch Feed</h1>
    <input id="group" value="test-gim" placeholder="Group code">
    <button onclick="load()">Refresh</button>
  </header>
  <div id="list">Loading...</div>
  <script>
    async function load() {
      const g = encodeURIComponent(document.getElementById("group").value.trim());
      if (!g) return;
      const res = await fetch(`/events?groupCode=${g}&limit=50`);
      const data = await res.json();
      const el = document.getElementById("list");
      if (!data.events.length) { el.innerHTML = '<p class="meta">No events yet for this group.</p>'; return; }
      el.innerHTML = data.events.map(ev => {
        const items = (ev.data.items || []).map(i => `${i.name || ("Item #" + i.id)} x${i.qty}`).join(", ");
        const val = ev.totalValue ? `${ev.totalValue.toLocaleString()} gp` : "";
        return `<div class="card">
          <div class="top"><span>${ev.rsn || "Unknown"} - ${ev.type || "EVENT"}</span><span>${val}</span></div>
          <div class="meta">${ev.source || ""} | ${new Date(ev.receivedAt).toLocaleString()}</div>
          ${items ? `<div class="items">${items}</div>` : ""}
        </div>`;
      }).join("");
    }
    load();
    setInterval(load, 10000);
  </script>
</body>
</html>"""



