# REST API v1

The API is optional and disabled by default. See the [README](../README.md) for configuration. Default URL: `http://127.0.0.1:8765/api/v1`. Every request requires `Authorization: Bearer <api-key>`, including health checks. The generated key lives in the server's `plugins/MinecraftDB/config.yml`, never in this repository.

## Routes

| Method | Path after `/api/v1` | Response |
| --- | --- | --- |
| GET | `/health` | `{"status":"ok"}` (HTTP listener health only) |
| GET | `/tables` | `{"tables":["customers"]}` |
| POST | `/tables/{table}` | Creates table, places barrel automatically. 201 `{"table":"customers"}`, 409 if it exists |
| GET | `/tables/{table}/records` | `{"keys":["ada"]}` |
| GET | `/tables/{table}/records/{key}` | `{"key":"ada","value":"hello","version":3}` plus `ETag: "3"` |
| PUT | `/tables/{table}/records/{key}` | Body `{"value":"hello"}`, returns saved record with new version/ETag. Optional `If-Match: "3"` or `*`, or `If-None-Match: *` |
| DELETE | `/tables/{table}/records/{key}` | 204. Optional `If-Match: "3"` |

Tables are created with POST or `/mcdb create`. When all barrels of a table are full, another barrel is placed automatically up to `storage.max-barrels-per-table`. Names and keys use `[a-zA-Z0-9_-]{1,24}` and are case sensitive. PUT is an upsert unless you send a precondition.

Values are strings, including when you store serialized JSON. Nested JSON values are not accepted. The JSON body must contain exactly one `value` string field. Maximum body size: 128 KiB. Book capacity: 100 pages, 160 UTF-16 code units per page, with surrogate pairs kept together.

## curl

POSIX shell syntax. Populate `MCDB_API_KEY` from your private configuration without committing it or pasting it into chat.

```sh
export MCDB_URL=http://127.0.0.1:8765/api/v1
curl --fail-with-body -H "Authorization: Bearer $MCDB_API_KEY" "$MCDB_URL/tables"
curl --fail-with-body -X PUT -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data '{"value":"Hello from HTTP!"}' \
  "$MCDB_URL/tables/customers/records/ada"
curl --fail-with-body -H "Authorization: Bearer $MCDB_API_KEY" \
  "$MCDB_URL/tables/customers/records/ada"
curl --fail-with-body -X DELETE -H "Authorization: Bearer $MCDB_API_KEY" \
  "$MCDB_URL/tables/customers/records/ada"
```

## Python (standard library)

```python
import json
import os
import urllib.request

base = os.environ.get("MCDB_URL", "http://127.0.0.1:8765/api/v1")
headers = {"Authorization": "Bearer " + os.environ["MCDB_API_KEY"],
           "Content-Type": "application/json"}
url = base + "/tables/customers/records/ada"
body = json.dumps({"value": json.dumps({"name": "Ada"})}).encode()
request = urllib.request.Request(url, data=body, headers=headers, method="PUT")
with urllib.request.urlopen(request, timeout=10) as response:
    print(json.load(response))
with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=10) as response:
    record = json.load(response)
    print(json.loads(record["value"]))
```

## Errors

Errors use `{"error":{"code":"record_not_found","message":"Record not found."}}`.

| Status | Meaning |
| --- | --- |
| 400 | Invalid name, JSON, content type or value capacity |
| 401 | Missing or incorrect bearer key |
| 404 | Unknown route, table or record |
| 405 | Unsupported method, see `Allow` header |
| 409 | Table exists, max barrels reached, duplicate key, missing barrel, unloaded world, storage area full |
| 412 | `If-Match` / `If-None-Match` failed, someone else changed the record |
| 413 | Request exceeds the 128 KiB HTTP body limit |
| 503 | Server stopping, scheduler timeout or unexpected storage failure |

## Execution, durability and security

- Four HTTP workers with a bounded 32-request queue. On overload clients may see a disconnected request rather than a JSON response. Apply connection, request-body timeouts and rate limits at your reverse proxy. This embedded HTTP listener is not an internet-hardened server.
- World operations are dispatched to the Minecraft main thread with a five-second wait limit. No Bukkit world access runs on HTTP threads. This is not Folia support.
- On timeout a write may already have completed. Read the record before retrying. PUT is idempotent for a fixed value, DELETE returns 404 for an already missing record.
- A successful write changes the live barrel, not a transactional disk log. Minecraft saves control persistence. No transactions, fsync, durability guarantees or concurrent edit isolation from players/hoppers/plugins.
- Keep the listener bound to loopback. For remote development prefer an SSH tunnel, or use a TLS reverse proxy with access controls and rate limits. Never publish unencrypted bearer tokens over HTTP.
- All routes share one key with read/write access to all tables. No per-user authorization and no CORS support. Do not embed the key in browser frontend code.
- Protect `config.yml` and world backups. The plugin attempts owner-only configuration permissions on POSIX systems.
- To rotate the key: stop the server, replace `rest.api-key` with a freshly generated secret of at least 32 characters (or leave it blank for generation), then start the server. Existing connections stop with the plugin.
- A creeper is not a backup strategy. Back up the entire world and table configuration together.
