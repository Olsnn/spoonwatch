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
