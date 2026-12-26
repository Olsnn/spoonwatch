# SpoonWatch Security & Reliability Roadmap

Baseline: `master` at `be6702f77f457f492db1c753715ff8355406b2fc` (pre-release baseline; update to the final merged release SHA after all four PRs merge).

This roadmap is ordered by risk. Keep changes on a feature branch and merge only after the acceptance checks pass.

## P0 — Security, authorization & input/GP boundaries

- [x] Replace stored-XSS-prone `innerHTML` rendering in `/feed` with DOM construction and `textContent`.
- [x] Add group-scoped authentication and authorization to both event ingestion and retrieval. A credential must map to permitted group(s); a group code alone must not be treated as authorization. Keep credentials out of URLs, logs, and error messages; document rotation.
- [x] Validate request schemas, event types, RSNs, item IDs, quantities, GP values, batch count, and request size. Reject malformed, negative, or implausible values with consistent 4xx responses.
- [x] Validate environment configuration at startup, including `DISCORD_MIN_GP`.
- [x] Explicitly distinguish client-estimated item prices from server-verified prices; do not present client values as authoritative.

## P1 — Data integrity & durable delivery

- [x] Generate one stable event UUID at event creation and enforce uniqueness in storage; retries must reuse it.
- [x] Add a transactional outbox: persist events and pending notifications atomically, then deliver asynchronously with bounded exponential backoff and Discord 429 handling.
- [x] Make in-memory queue overflow explicit and measurable; restore failed batches ahead of new events and count/log any overflow drops.
- [ ] Add durable local client buffering or pause/backpressure so queued events survive client restarts.
- [x] Add versioned SQLite migrations using `PRAGMA user_version` (schema version 2).

## P2 — Release artifact, runtime safety & rollout

- [ ] Separate the clean plugin/release artifact from the developer launcher; pin RuneLite dependencies and set explicit project coordinates/version.
- [ ] Verify root and packaged icon resources after Plugin Hub readiness PR merges.
- [ ] Keep Swing component access and mutations on the EDT; keep network and parsing work off the EDT.
- [ ] Add locked Python dependencies, `.env.example`, and ignore Python bytecode/cache and SQLite WAL/SHM files.
- [ ] Document private binding, firewalling, HTTPS/reverse-proxy deployment, backups, and restore.

## P3 — Accuracy, payload normalization & UI

- [ ] Compute board aggregates from an all-time/group summary rather than the latest 100-event window; make group membership independent of recent event visibility.
- [ ] Distinguish the largest individual item stack from the largest complete loot event.
- [ ] Normalize item ID and quantity aliases and nested `data.items` payloads at ingestion.
- [ ] Verify RuneLite's `LinkBrowser` integration after Plugin Hub readiness PR merges.
- [ ] Improve narrow-sidebar title wrapping, component widths, and item-grid responsiveness.

## P4 — Observability, recovery & tests

- [ ] Add structured logs/counters for accepted, rejected, and deduplicated events; auth failures; queue depth/overflow; outbox states; and retries.
- [ ] Extend the health endpoint with ingestion and queue metrics (basic DB/schema/outbox health is implemented in the server-hardening PR).
- [ ] Define a WAL-safe SQLite backup procedure, retention policy, and tested restore procedure.
- [ ] Add backend and Java tests for authz, XSS-safe rendering, validation, idempotency, outbox retries, migrations, parsing, GP formatting, and board calculations.

## Acceptance gates

1. A credential for one group cannot read or write another group.
2. Malformed or manipulated payloads cannot corrupt stored totals or trigger unsafe rendering.
3. Retries, disconnects, and process restarts do not silently lose events; duplicate submissions do not create duplicate events.
4. The release artifact contains the expected plugin resources and excludes the development launcher.
5. Tests cover the security-critical and persistence-critical paths before merge.

The outbox provides at-least-once delivery, not mathematically exactly-once delivery: a process can fail after Discord accepts a message but before the local delivery status is committed. Include the stable event UUID in notifications so any rare duplicate is identifiable.
