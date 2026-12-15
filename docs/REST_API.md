# REST API v1 · MinecraftDB 0.4

Default base URL: `http://127.0.0.1:8765/api/v1`. Every route requires `Authorization: Bearer <key>`. Use TLS and access restrictions for remote deployments. Never publish your real key.

## Routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | HTTP listener health, not world durability |
| GET | `/tables` | `{ "tables": ["customers"] }` |
| POST | `/tables/{table}` | Create table and automatically place its first barrel, 201 or 409 |
| GET | `/tables/{table}/records` | `{ "keys": [...] }` |
| GET | `/tables/{table}/records/{key}` | `{ "key", "value", "version" }` with `ETag` |
| PUT | `/tables/{table}/records/{key}` | Upsert using body `{ "value": "text" }` |
| DELETE | `/tables/{table}/records/{key}` | Delete, 204 |
| GET | `/tables/{table}/search` | Filters and cursor pagination |
| GET | `/stats` | All-table statistics and totals |
| GET | `/tables/{table}/stats` | One-table statistics |
| GET | `/check` | Read-only integrity scan |
| GET | `/tables/{table}/export` | Download a JSON table export |
| POST | `/tables/{table}/import` | Preview an import, or apply with explicit flag |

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

Reads and writes return a numeric `version` and quoted `ETag`, for example `"3"`.

- PUT/DELETE with `If-Match: "3"` succeeds only at that version.
- PUT with `If-Match: *` requires an existing record.
- PUT with `If-None-Match: *` requires a missing record.
- Without preconditions, PUT overwrites unconditionally.
- A mismatch returns 412. Read again before retrying.

Versions currently reset after deletion/recreation of a key. This is not a transaction system or protection against that ABA case.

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

Results sort by key using Java string ordering. Continue with the returned cursor and **the same filters** until `next_cursor` is `null`. `total` counts all matches before the cursor filter. Pagination rescans current books, without a persistent index. It is not a snapshot across requests: writes between requests can change results, and new keys before the cursor are not revisited.

## Integrity and statistics

`GET /check` reports `ok`, an `issues` list (`table`, `severity`, `message`) and `checked_at`. Missing barrels, invalid books, foreign items and duplicate keys are reported, not repaired. `/mcdb check` provides the in-game equivalent.

`GET /stats` reports tables, aggregate totals, `scanned_at`, and a `note` explicitly warning that a scan is not a successful world save. Per-table counts include barrels, records, allocated slots, free slots, maximum record capacity, occupied book pages and characters. Presentation pages may count toward physical page usage.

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

# Apply; existing keys are skipped by default.
curl --fail-with-body -X POST -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data-binary @customers.json "$API/tables/customers/import?apply=true"

# Only if intentionally replacing existing records:
# ... /import?apply=true&overwrite=true
```

Preview does not reserve anything. Apply rechecks the current state and capacity. No background repairs occur. Imports are **not crash-atomic transactions** and do not imply a flushed world save. Back up the world and plugin configuration before bulk operations. If a timeout occurs, inspect the destination before retrying.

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
| 409 | Existing table, storage/capacity/integrity conflict |
| 412 | Conditional write conflict |
| 413 | Body or import record-count limit |
| 503 | Stopping, scheduler timeout or unexpected storage failure |

A reverse proxy may return its own error body/status, for example an IP restriction returning 403 or an upstream failure returning 502.

## Operational safety

All world access is dispatched to the Paper main thread. The wait limit is five seconds, but a running operation cannot always be interrupted: a timed-out write may have completed. Four HTTP workers and a bounded queue limit concurrency, not total work per scan. Apply reverse-proxy connection/read timeouts and rate limits. Keep the listener on loopback. The single bearer key has access to every table. The demo proxy exposes only read operations and keeps the key server-side.
