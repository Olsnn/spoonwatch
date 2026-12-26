# SpoonWatch

RuneLite group event tracker for loot, collection log, pet, and death events.

## Backend setup

Python 3.9+ is required. Install the server dependencies:

```sh
python -m venv .venv
. .venv/bin/activate
pip install -r server/requirements.txt
```

Configure the backend environment before starting it. The server intentionally refuses to start without `SPOONWATCH_GROUP_TOKENS`.

```sh
export SPOONWATCH_GROUP_TOKENS='{"your-group-code":["replace-with-a-random-token-at-least-24-chars"]}'
export DISCORD_MIN_GP=1000000
uvicorn server.main:app --host 127.0.0.1 --port 8000
```

Generate a strong token with `python -c "import secrets; print(secrets.token_urlsafe(32))"`. Keep it private. The JSON value maps each group code to one or more valid tokens. To rotate without downtime, add the new token alongside the old token, update clients, then remove the old token. Do not put tokens in URLs, source control, or logs.

The API requires `Authorization: Bearer <token>` on both `POST /events` and `GET /events`. Tokens are group-scoped; a valid token used with another group's code receives HTTP 403, while missing/invalid credentials receive HTTP 401. Request bodies are limited to 1 MiB and batches to 100 events.

## RuneLite client setup

Set the Server URL, Group Code, and API Token in the SpoonWatch plugin configuration. The Group Code is an identifier, not a secret. The API Token is stored as a secret config item. Loot GP values originate from the client price lookup and are estimates, not verified sale values.

## Environment variables

- `SPOONWATCH_GROUP_TOKENS` — required JSON object mapping group codes to arrays of bearer tokens (each token 24–512 characters).
- `DISCORD_MIN_GP` — optional integer threshold; defaults to 1,000,000 and must be between 0 and 2,000,000,000,000.
- `DISCORD_WEBHOOK_URL` — optional Discord webhook URL.


## Durable event delivery

The backend applies additive SQLite migrations automatically using `PRAGMA user_version` (current schema version: 2). Existing event rows are retained; legacy rows keep a `NULL` event ID and remain readable. New RuneLite events include a stable UUID generated at event creation. Repeated submissions with the same event UUID and group are ignored, and the API reports `accepted` and `deduplicated` counts.

Discord notifications are queued transactionally in SQLite and delivered by a FastAPI lifespan worker. The worker retries network failures, HTTP 429 responses (using `Retry-After`), and server errors with bounded exponential backoff. After 10 attempts, or for non-retryable HTTP errors, an outbox row is marked `failed`. Delivery is at-least-once: a process crash after Discord accepts a webhook but before the sent status is committed can still cause a duplicate notification. Include the event UUID in support/reconciliation workflows. Run a single Uvicorn worker for this SQLite outbox worker; multi-process worker coordination is not implemented.

The RuneLite client's in-memory queue is capped at 2,000 waiting events and sends batches of up to 100. On overflow it logs the dropped event UUID and increments a dropped counter. Failed older batches are restored ahead of newer events; if restoring them requires space, newest queued events are evicted and counted rather than silently discarded. The queue is memory-only and will not survive a client process restart.


## API endpoints

- `POST /events` — authenticated event ingestion.
- `GET /events?groupCode=...&limit=...` — authenticated group feed.
- `GET /leaderboard?groupCode=...&range=7d|30d|all` — authenticated group leaderboard.
- `GET /health` — secret-free application, database, schema-version and outbox status.

Configure the client with either the backend base URL (for example `https://watch.example`) or that URL ending in `/events`. The client derives the event, leaderboard and feed paths from the same base. Remote hosts must use HTTPS; plain HTTP is accepted only for loopback development hosts. URLs containing credentials, query parameters or fragments are rejected.

## Data collection and client delivery states

When synchronization is enabled, SpoonWatch sends the local player's RuneScape name, event type/source, item IDs, names, quantities and client-estimated GP values to the configured server. Death and collection-log events are also sent. The configured group token is sent as a Bearer credential. Do not configure a server you do not trust.

The client queue is memory-only (2,000 events maximum; batches of 100). Network errors, HTTP 429 and server errors are retryable. Authentication failures pause delivery until configuration is corrected; a missing endpoint is reported as a configuration error; HTTP 422 payloads are rejected/quarantined rather than retried forever. Events still queued when RuneLite exits are not guaranteed to be delivered.

## Production operations

Run exactly one Uvicorn worker with the SQLite outbox worker. Multiple workers each start a lifespan worker and startup recovery can reclaim another worker's in-flight notification; duplicate Discord delivery is possible. Put the service behind a TLS-terminating reverse proxy, restrict inbound access with a firewall, and keep the SQLite database on persistent local storage.

Back up the database using SQLite's online backup API (or a consistent stopped-service copy), not an arbitrary copy of a live database/WAL pair. For example:

```sh
sqlite3 server/spoonwatch.db ".backup 'spoonwatch-backup.db'"
```

Restore by stopping the service, preserving the existing database, copying the verified backup to `server/spoonwatch.db`, then restarting and checking `/health`.
