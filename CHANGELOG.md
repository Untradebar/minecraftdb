# Changelog

## 0.12.0

One Paper JAR, with optional remote MySQL connections. The MySQL interface remains experimental.

- Create a TLS profile per application with separate credentials, a dedicated port and one allowed client IPv4 address. Remote access is off by default.
- Map logical table names up to 64 characters to short room names. Rows and schemas remain books in barrels.
- Buffer row changes with `START TRANSACTION` or `BEGIN`, then `COMMIT` or `ROLLBACK`. DDL implicitly commits. A failed commit can partially apply. Full isolation and crash recovery are not provided.

Back up the world and private plugin configuration before upgrading. [Remote setup](https://github.com/Untradebar/minecraftdb/blob/v0.12.0/README.md#remote-mysql-profiles-experimental)

## 0.11.0

One Paper plugin JAR serves both REST and the experimental MySQL text protocol. No companion process or separate SQL database required.

- WordPress smoke test on Paper: the homepage loaded, the admin login succeeded and the session update was verified in a book.
- MySQL is off by default. Use loopback only, review `mysql.tables` and keep the world private. WordPress books contain sensitive data.
- Includes SQL writes over REST from 0.10.0.
- Back up your world and config first. No transactions, TLS, prepared statements or full MySQL compatibility.

## 0.10.0

- SQL writes: `INSERT` (JSON fields or raw value, `ON CONFLICT DO NOTHING`), `UPDATE … SET field = …` (keeps other fields), `DELETE`. `UPDATE`/`DELETE` require `WHERE`. Statements are planned and validated before writing, each write is guarded by the record's ETag, at most 1000 changes per statement.

## 0.9.0

- New `POST /api/v1/sql`: read-only SQL (`SELECT`, `WHERE`, `GROUP BY`, `HAVING`, aggregates, `ORDER BY`, `LIMIT`/`OFFSET`, `DISTINCT`, `SHOW TABLES`). JSON fields of a value are columns, nested with dots. Results are capped at 1000 rows. No external dependencies.
- Viewer and live demo are now in English. The GitHub Pages demo uses English sample data.
- README: fixed the PUT example path (`/records/` was missing).

## 0.8.0

- Compact daylight rotunda with twelve quartz columns, a compass mosaic and a copper dome above the highest gallery. Room carpets and stained glass share a color. The automatic style upgrade preserves the 81 × 81 footprint and existing barrel locations.
- The viewer includes a clickable floor plan. Library table stats expose `library.room` (zero-based) and `library.floor` (one-based).

## 0.7.0

Performance and robustness. Stored values and book data pages are unchanged.

- Per-table in-memory key index plus an LRU value cache (`index.value-cache-chars`). Single-record reads, writes, stats and key listings no longer scan or decode the whole table. Changes made behind the plugin's back are detected per slot and trigger one rebuild (409 `index_conflict` if it persists). `/mcdb reload-index [table]`.
- Normal requests only do a cheap structural book check. Full decode/re-encode validation is reserved for `/check`, migration and index building.
- Import apply runs as a background job: 202 + `job_id` + `Location`, progress at `GET /api/v1/jobs/{id}` and `/mcdb job <id>`. `import.batch-per-tick` (default 8), optional `import.save-world-after-job`.
- Search and export load values in batches of 128 per main-thread task. Prefix-only searches never decode values.
- `DELETE /api/v1/tables/{table}`: 204, 409 `table_not_empty`, `?force=true` archives records to `exports/` and removes barrels and, in the void library, the room including door and signs. `/mcdb drop <table> [force]` no longer blocks on externally destroyed barrels.
- `/mcdb forget <table>` (unregister without touching blocks) and `/mcdb rebind <table>` (re-place destroyed barrels).
- Opaque random ETags stored per book: delete and re-create no longer revives an old ETag (ABA). Old numeric ETags keep working until the next write. Unknown but well-formed `If-Match` values now return 412 instead of 400.
- `GET /stats` survives broken tables (per-table `error`, `totals.failed_tables`).
- `/check` reports barrels registered by more than one table (`cross_table_barrel`).
- `rest.timeout-seconds` (default 20, was fixed 5).
- Formatted JSON presentation pages only for values up to 4,000 characters.

## 0.6.0

- New hub layout: a central entrance hall per floor with twelve table rooms around it (three per side). Every door has a glowing label. Floors stack with a ladder when more than twelve tables exist (max 240).
- Barrels sit in wall shelves inside each room. Free slots show a bookshelf until a barrel is needed.
- `/mcdb migrate-library apply` now also moves tables from the old row layout, with exact item, value and version verification.
- `/mcdb library clear-old [apply]` removes the retired row layout once nothing active is left there.

## 0.5.1

- Redesigned void library: dark oak bookshelf rows around the barrels, glowing signs per shelf, lanterns and shroomlights, red carpets, reading corners and a closed lobby corridor without fence gates.
- Existing rooms are restyled once on startup. `/mcdb library rebuild` reapplies the style. Barrels and free barrel slots are never touched.
- Library stays at night for a nicer view, spawn now faces down the corridor.

## 0.5.0

- Dedicated void-world library with numbered table rooms, readable signs, walkways, lighting and ordered barrel positions.
- Preview-first migration copies and verifies exact book items, values and versions before changing registrations. Source world and barrels remain recoverable.
- Library teleport, safe login/respawn, fall recovery and structure protection.
- Custom STARTUP world generator supports using the library as the main world.

## 0.4.0

- Read-only integrity scan (`/mcdb check`, `GET /check`), reporting missing barrels, invalid books and duplicate keys without repairing data.
- Table/global statistics including physical pages and capacity. Every report states that a scan is not evidence of a saved world.
- JSON export and preview-first import. Existing keys are skipped unless overwrite is explicitly requested. Input and capacity are checked before apply.
- Stable-key cursor pagination for search, without a persistent index.
- Book covers and optional pretty JSON presentation, separated from unchanged data pages. Legacy books remain readable.
- Local read-only browser demo: tables, search, book reader, export and integrity reports. API credentials stay in the local Python proxy.
- Redesigned README, updated API reference and archived prototype handoff documents.

## 0.3.2

- Search by key prefix, text substring or nested JSON field, with result limits.

## 0.3.1

- Right-click a book in a database barrel to read a copy without removing the stored item.

## 0.3.0

- Automatic barrel placement, multi-barrel tables, barrel protection and numeric ETags.
- Added `where`, `adopt` and empty-table `drop` commands. Migrated legacy single-barrel registrations.

## 0.2.0

- Optional authenticated REST API, main-thread world operations and HTTP integration tests.

## 0.1.0

- Initial command-based book database and codec tests.
