# REST API v1 · MinecraftDB 0.9

Default base URL: `http://127.0.0.1:8765/api/v1`. Every route requires `Authorization: Bearer <key>`. Use TLS and access restrictions for remote deployments. Never publish your real key.

## Routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | HTTP listener health, not world durability |
| GET | `/tables` | `{ "tables": ["customers"] }` |
| POST | `/tables/{table}` | Create table and automatically place its first barrel, 201 or 409 |
| DELETE | `/tables/{table}` | Delete table, 204. 409 `table_not_empty` unless `?force=true` |
| GET | `/tables/{table}/records` | `{ "keys": [...] }` |
| GET | `/tables/{table}/records/{key}` | `{ "key", "value", "version" }` with `ETag` |
| PUT | `/tables/{table}/records/{key}` | Upsert using body `{ "value": "text" }` |
| DELETE | `/tables/{table}/records/{key}` | Delete, 204 |
| GET | `/tables/{table}/search` | Filters and cursor pagination |
| GET | `/stats` | All-table statistics and totals |
| GET | `/tables/{table}/stats` | One-table statistics |
| GET | `/check` | Read-only integrity scan |
| GET | `/tables/{table}/export` | Download a JSON table export |
| POST | `/tables/{table}/import` | Preview an import (200), or start an import job with `?apply=true` (202) |
| GET | `/jobs/{id}` | Import job progress |
| POST | `/sql` | SQL: `SELECT`, `INSERT`, `UPDATE`, `DELETE`, `SHOW TABLES`. Body `{ "sql": "…" }` |

Names use `[a-zA-Z0-9_-]{1,24}`. Values are strings, including serialized JSON. A value can occupy up to 100 data pages of 160 UTF-16 code units, with surrogate pairs kept together. Tables automatically expand until `storage.max-barrels-per-table` (64 by default).

## Basic example

```sh
API=http://127.0.0.1:8765/api/v1
# Set MCDB_API_KEY privately in your shell first.
curl --fail-with-body -X POST -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables/customers"
curl --fail-with-body -X PUT -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data '{"value":"{\"name\":\"Ada\",\"city\":\"Berlin\"}"}' \
  "$API/tables/customers/records/ada"
curl --fail-with-body -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables/customers/records/ada"
```

## Conditional updates

Reads and writes return a numeric `version` and an opaque quoted `ETag`, for example `"e3f9a0c1d2b4e5f6"`. Treat the ETag as a token: copy it, never compute it.

- PUT/DELETE with `If-Match: "<etag>"` succeeds only if the record is unchanged since that response.
- PUT with `If-Match: *` requires an existing record.
- PUT with `If-None-Match: *` requires a missing record.
- Without preconditions, PUT overwrites unconditionally.
- A mismatch returns 412. Read again before retrying. A malformed `If-Match` returns 400.

Every write stores a fresh random ETag in the book, so deleting and re-creating a key never revives an old ETag (no ABA), even though `version` restarts at 1. Books written before 0.7 keep their old numeric ETag (`"3"`) until their next write.

## Search and pagination

```text
GET /tables/customers/search?prefix=cust_&q=berlin&limit=50
GET /tables/customers/search?field=address.city&equals=Berlin&limit=50
```

| Parameter | Meaning |
|---|---|
| `prefix` | Case-sensitive key prefix |
| `q` | Case-insensitive substring in the stored value |
| `field` + `equals` | Case-insensitive exact primitive JSON field comparison, dot notation for nested objects |
| `limit` | 1–500, default 50 |
| `cursor` | Opaque `next_cursor` from the preceding response |

All supplied filters must match. Invalid JSON values simply do not match a field filter. Object/array comparisons and JSON arrays in paths are not supported.

```json
{
  "results": [{"key":"ada","value":"hello","version":1}],
  "count": 1,
  "total": 804,
  "next_cursor": "YWRh"
}
```

Results sort by key using Java string ordering. Continue with the returned cursor and **the same filters** until `next_cursor` is `null`. `total` counts all matches before the cursor filter. It is not a snapshot across requests: writes between requests can change results, and new keys before the cursor are not revisited.

Keys come from an in-memory index per table (see Performance). A `prefix`-only search never decodes values. With `q` or `field`, values are loaded in batches of 128 per main-thread task, so a large scan is spread across ticks instead of blocking one.

## SQL queries

`POST /sql` runs one SQL statement. Body: `{"sql": "..."}`.

```sh
curl -H "Authorization: Bearer $MCDB_API_KEY" -H 'Content-Type: application/json' \
  --data '{"sql":"SELECT name, level FROM players WHERE biome = '"'"'desert'"'"' ORDER BY level DESC LIMIT 5"}' \
  "$API/sql"
# -> {"columns":["name","level"],"rows":[["Cy",40],["Ada",12]],"row_count":2,"truncated":false,"elapsed_ms":9}
```

Every table has three columns: `key`, `value` and `version`. **Any other name is a field inside the JSON value**, so the books behave like a document store with a SQL face:

| Write | Means |
|---|---|
| `name`, `home.x` | JSON field, nested with dots. Missing fields and non-JSON values are `NULL` |
| `"odd-name"`, `value.key` | Quoted or `value.`-prefixed names always mean JSON fields, even `key` |
| `key`, `value`, `version` | The record itself |

Supported:

- `SELECT [DISTINCT] … FROM table [WHERE …] [GROUP BY …] [HAVING …] [ORDER BY … [ASC|DESC]] [LIMIT n] [OFFSET n]`, `SELECT *`, `SELECT` without `FROM` (e.g. `SELECT 1 + 1`), `SHOW TABLES`
- `=`, `<>`/`!=`, `<`, `<=`, `>`, `>=`, `AND`, `OR`, `NOT`, `LIKE`, `ILIKE`, `IN (…)`, `BETWEEN`, `IS [NOT] NULL`, `+ - * / %`, `||`
- `COUNT(*)`, `COUNT([DISTINCT] x)`, `SUM`, `AVG`, `MIN`, `MAX`, `LOWER`, `UPPER`, `LENGTH`, `TRIM`, `SUBSTR`, `ROUND`, `ABS`, `COALESCE`
- `ORDER BY` a column alias or position (`ORDER BY 2 DESC`). `NULL` sorts last ascending and first descending, like PostgreSQL
- Numbers stored as JSON strings (`"7"`) compare numerically against numbers. Text comparison is case-sensitive, use `ILIKE` or `LOWER()` otherwise

Not supported (yet): joins, subqueries, `CREATE`/`DROP` (use the table routes), more than one statement. Without `ORDER BY` rows come back sorted by key. Results stop at 1000 rows with `"truncated": true`, a `LIMIT` of your own does not count as truncation.

### Writing with SQL

```sql
INSERT INTO players (key, name, level, home.x) VALUES ('ada', 'Ada', 12, 5), ('bob', 'Bob', 3, NULL);
INSERT INTO notes VALUES ('todo', 'plain text works too');          -- columns default to (key, value)
INSERT INTO players (key, name) VALUES ('ada', 'Ada') ON CONFLICT DO NOTHING;
UPDATE players SET level = level + 1, home.y = 64 WHERE name = 'Ada';
UPDATE notes SET value = 'replaced' WHERE key = 'todo';
DELETE FROM players WHERE level < 5;
```

Every inserted or updated row is one written book, exactly like `PUT`. Rules that keep the books safe:

- `INSERT` builds a JSON object from the listed fields (dots nest), or stores `value` as is. An existing key fails the whole statement with 409 `duplicate_key` before anything is written, unless `ON CONFLICT DO NOTHING` skips it.
- `UPDATE … SET field = …` changes only the named fields and keeps the rest of the object. `SET value = …` replaces the whole value. Keys and `version` cannot be set.
- `UPDATE` and `DELETE` require `WHERE`. Write `WHERE true` if you really mean every record.
- The statement is planned completely first (all values validated, at most 1000 changes). Each write carries the ETag that was read while planning, so a record changed meanwhile is never overwritten: the statement stops with 409 `conflict`.
- Up to 256 changes are applied in one server tick, so no other request interleaves. Bigger statements are applied in batches; if one fails (e.g. `table_full`), the error says how many changes were already applied.
- Response: `{"statement":"UPDATE","affected":1,"keys":["ada"],...}`. An update that leaves a record unchanged counts as affected but does not rewrite the book.

A query reads the whole table, in the same small world-thread batches as search and export, and evaluates on the HTTP worker. Errors return 400 `invalid_sql` with the position of the problem, unknown tables 404 `table_not_found`.

## Integrity and statistics

`GET /check` reports `ok`, an `issues` list (`table`, `code`, `severity`, `message`) and `checked_at`. Missing barrels, invalid books, foreign items, duplicate keys and barrels registered by more than one table (`cross_table_barrel`) are reported, not repaired. It is the only endpoint that fully decodes every book. `/mcdb check` provides the in-game equivalent.

`GET /stats` reports tables, aggregate totals, `scanned_at`, and a `note` explicitly warning that a scan is not a successful world save. Per-table counts include barrels, records, allocated slots, free slots, maximum record capacity, occupied book pages and characters. Presentation pages may count toward physical page usage. A broken table does not fail the whole response: it appears as `{"table":"x","error":{"code","message"}}`, is left out of the totals and counted in `totals.failed_tables`.

## Deleting a table

```sh
curl -X DELETE -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables/old_stuff"             # empty tables only
curl -X DELETE -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables/old_stuff?force=true"  # also non-empty
```

A non-empty table returns 409 `table_not_empty` unless `force=true`. With force, every readable record is first archived to `plugins/MinecraftDB/exports/deleted-<table>-<time>.json` (same format as export, plus `skipped_items`). Then the barrels, the table registration and its protection are removed. In the void library the room is removed and the doorway, door signs and placeholders disappear. Barrels destroyed outside the plugin do not block the delete. A running import job for the table returns 409 `job_running`.

Console equivalents: `/mcdb drop <table> [force]`. Recovery tools: `/mcdb forget <table>` unregisters a table without touching any block (the registration is kept under `library.forgotten`), `/mcdb rebind <table>` re-places externally destroyed barrels as empty barrels at their registered positions.

## JSON export / import

Export is a point-in-time scan of a table, **not a world backup**:

```sh
curl --fail-with-body -H "Authorization: Bearer $MCDB_API_KEY" \
  "$API/tables/customers/export" -o customers.json
```

Format:

```json
{
  "format": "minecraftdb-export",
  "version": 1,
  "table": "customers",
  "exported_at": "2026-12-15T00:00:00Z",
  "count": 1,
  "records": [{"key":"ada","value":"hello","version":3}]
}
```

Import accepts the export or `{ "records": [{ "key": "ada", "value": "hello" }] }`. The target table must exist. Exported versions are informational, destination writes receive destination versions. Input limit: 16 MiB and 5,000 records. Split larger exports into batches below both limits. Invalid names, non-string values, duplicate input keys and oversized book values are rejected.

```sh
# Preview ONLY: checks records and capacity, no writes.
curl --fail-with-body -X POST -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data-binary @customers.json "$API/tables/customers/import"

# Apply; existing keys are skipped by default. Returns 202 with a job.
curl --fail-with-body -X POST -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data-binary @customers.json "$API/tables/customers/import?apply=true"
# -> 202 {"job_id":"3fa2…","state":"queued",...}, Location: /api/v1/jobs/3fa2…

curl --fail-with-body -H "Authorization: Bearer $MCDB_API_KEY" "$API/jobs/3fa2…"
# -> {"state":"running","processed":120,"total":1728,"inserted":...,"updated":...,"skipped":...}

# Only if intentionally replacing existing records:
# ... /import?apply=true&overwrite=true
```

Apply validates the whole file and capacity up front, then writes `import.batch-per-tick` records per server tick (default 8), so a large import no longer freezes the server. Poll `/jobs/{id}` until `state` is `done` or `failed`. A job is idempotent per key: re-running the same file after a failure skips what already landed. Jobs live in memory and are marked failed when the plugin stops. `import.save-world-after-job: true` saves the world when a job finishes.

Preview does not reserve anything. Apply rechecks the current state and capacity. No background repairs occur. Imports are **not crash-atomic transactions** and do not imply a flushed world save. Back up the world and plugin configuration before bulk operations.

Console commands use files inside `plugins/MinecraftDB/exports/`, not arbitrary paths:

```text
/mcdb export customers customers.json
/mcdb import customers customers.json
/mcdb import customers customers.json apply
/mcdb import customers customers.json apply overwrite
```

Export refuses to overwrite an existing export file. Import without `apply` previews only.

## Errors

JSON shape: `{"error":{"code":"record_not_found","message":"Record not found."}}`.

| Status | Meaning |
|---|---|
| 400 | Invalid input, filter, cursor, content type or import |
| 401 | Missing/incorrect bearer key |
| 404 | Unknown route, table or record |
| 405 | Wrong method, see `Allow` |
| 409 | Existing table, `table_not_empty`, `job_running`, `index_conflict`, storage/capacity/integrity conflict |
| 412 | Conditional write conflict |
| 413 | Body or import record-count limit |
| 503 | Stopping, scheduler timeout or unexpected storage failure |

A reverse proxy may return its own error body/status, for example an IP restriction returning 403 or an upstream failure returning 502.

## Performance

Each table keeps an in-memory index (key → barrel, slot, version, ETag, page and character counts). It is built once per table on first use, with full book validation, and then kept up to date by every plugin write. Reads touch exactly one slot and verify key and version there. If a book was changed behind the plugin's back the index is rebuilt once and the request retried; a second mismatch returns 409 `index_conflict`. Opening or breaking a table barrel invalidates the index. `/mcdb reload-index [table]` forces a rebuild.

Decoded values are kept in an LRU cache limited by `index.value-cache-chars` (default 16,000,000 characters, roughly 32 MB). Records, stats and key listings are served from the index, so `GET /tables/{t}/records/{k}` on a full 1,728-record table costs one slot read instead of a table scan.

Relevant `config.yml` keys:

| Key | Default | Meaning |
|---|---|---|
| `rest.timeout-seconds` | 20 | Max wait of an HTTP request for its main-thread task |
| `import.batch-per-tick` | 8 | Records written per tick by an import job |
| `import.save-world-after-job` | false | Save the world when an import job ends |
| `index.value-cache-chars` | 16000000 | Value cache budget in characters |

Formatted JSON presentation pages are only added for values up to 4,000 characters. Larger values contain cover + data pages only. The stored value is identical either way.

## Operational safety

All world access is dispatched to the Paper main thread. The wait limit is `rest.timeout-seconds` (default 20, range 1–300), but a running operation cannot always be interrupted: a timed-out write may have completed. Four HTTP workers and a bounded queue limit concurrency, not total work per scan. Apply reverse-proxy connection/read timeouts and rate limits. Keep the listener on loopback. The single bearer key has access to every table. The demo proxy exposes only read operations and keeps the key server-side.
