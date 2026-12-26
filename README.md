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
