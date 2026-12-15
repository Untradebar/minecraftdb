# Proposed roadmap

## v0.1.1 — prove the prototype
Verify the declared Paper target and dependencies, make tests execute automatically under Maven (e.g. JUnit), build and load the plugin in a disposable local world. Add real server acceptance tests as outlined in TEST_PLAN.md. Preserve format/commands and document compatibility. Create a reproducible local demo with a pinned compatible server version; server distribution/EULA acceptance is the owner's responsibility. No claim of working server integration until tested.

## v0.2 — storage engine and capacity
Refactor command handling away from an explicit storage interface (e.g. TableRegistry, BookStore, RecordCodec). Introduce stable record identity, bounded multi-barrel allocation, duplicate detection, optional rebuildable key-to-location index, format version and checksums. Treat absent barrels/foreign items as errors, not opportunities to overwrite arbitrary inventory. Allocate only inside a dedicated owner-approved test region. Protect storage from non-authorized edits and inventory transfer, with an explicit read-only in-game inspection path and documented limits. Define safe chunk lifecycle, overflow, quotas and recovery. Implement backup and restore checks before adding bulk operations. Preserve v0.1 compatibility or supply a tested migration with backup. Do not promise ACID guarantees without evidence.

## v0.3 — local REST API
Proposed HTTP interface (not implemented):
| Method | Route | Meaning |
|---|---|---|
| GET | `/health` | Basic service state; no sensitive details |
| GET | `/v1/tables` | List tables |
| GET | `/v1/tables/{table}/records` | List keys, bounded pagination |
| PUT | `/v1/tables/{table}/records/{key}` | Insert or replace JSON value |
| GET | `/v1/tables/{table}/records/{key}` | Read stored value |
| DELETE | `/v1/tables/{table}/records/{key}` | Delete record |

Suggested responses: 200/201/204 success, 400 invalid input, 401/403 authorization, 404 missing, 409 integrity conflict, 413 oversized, 429/503 bounded queue/timeout or capacity as documented. Set exact request and record size limits. Use strict JSON validation for API input; preserve JSON text or document canonicalization, and prove Unicode round-trip. Keep raw existing v0.1 values readable. Use local loopback binding by default, API disabled until configured, least-privilege authenticated access, request bounds, no secret/payload logging, safe error responses, and no public port exposure. Route inventory operations onto the Paper server thread. Distinguish timeout before execution from uncertain outcome after execution; document retry semantics and acknowledgment vs. durable save. No blocking on network on tick thread. Unit-test request parsing and exercise integration with a real server.

Illustrative target (will not work in v0.1): `PUT /v1/tables/customers/records/demo_001` with body `{"name":"Demo","city":"Berlin"}`. The response is derived from the book, not a conventional database. Use synthetic data.

## v0.4 — Python SDK and walkable library
Provide a small Python client with get/put/list/delete, auth, timeouts and typed errors. Build a visual library, where players can view table layout and inspect record books without altering authoritative storage. Consider chiseled bookshelves as a display layer; verify actual Paper storage behavior before switching. Add an optional local dashboard for inventory, health and synthetic records. Do not expose contents without authorization.

## v0.5 — benchmarks and GitHub release
Measure correctness first; report actual results with reproducible commands, hardware, JVM/Paper versions, workload, storage usage, p50/p95/p99 latency, throughput, tick impact, and restart/recovery behavior. Compare against conventional storage only with fair configurations and clear durability distinctions. Never invent benchmark numbers. Add release notes, screenshot/demo, architecture diagram and a license only after owner chooses it. Publish or deploy only with owner approval.
