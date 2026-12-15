# MinecraftDB 0.3.0

**NoSQL? No. Just books. Now with HTTP.**

An experimental key-value store made from actual Minecraft written books. A table is a registered barrel. A record is a book. Your database administrator may be a creeper, so please keep backups.

MinecraftDB stores string values in book pages, not in an external database or a hidden payload file. Table registrations and REST settings live in `plugins/MinecraftDB/config.yml`. The optional REST API lets ordinary HTTP clients read and write those books. It does **not** turn Minecraft into a SQL engine, a production database, or a MySQL substitute.

## Requirements

- Java 21 minimum for the plugin. Build against Paper 1.21.11. Live-tested on Paper 26.3 with Java 25. Other combinations are unverified, and newer Paper versions may require newer Java.
- Maven 3.9+ to build.
- Operator permissions for commands by default.
- A private test world and synthetic data. Books are physical items, not protected storage.

## Build and install

```sh
mvn clean package
```

Install the resulting plugin JAR from `target/` into the server's `plugins/` directory and restart. Version 0.2.0 is the release described here, so use the JAR built for that version. The standalone codec checks can also be run after compilation:

```sh
java -cp target/classes:target/test-classes io.github.minecraftdb.BookCodecTest
```

A public GitHub repository has **not yet been created**. There is no public clone URL or release download to advertise. The included GitHub Actions workflow can build artifacts once the project is published.

## Your first barrel-shaped database

No barrel placing needed. In chat or console:

```text
/mcdb create customers        # a barrel appears in the sky storage grid
/mcdb where customers         # coordinates, go visit your data
/mcdb put customers customer_001 {"name":"Ada","city":"Berlin"}
/mcdb get customers customer_001
/mcdb list customers
/mcdb drop customers          # only when empty, removes the barrels
```

When a table's barrels are full, the next barrel is placed automatically (default limit 64 barrels = 1728 records per table). Barrels are only placed into air in the configured `storage` grid (default: 8 blocks below build limit, 64 blocks from spawn). Prefer your own barrel? `/mcdb adopt <table>` while looking at an empty one.

Database barrels are protected: no breaking, no explosions, no fire, no hoppers, and the inventory is read-only (only `minecraftdb.admin` may look). Other plugins writing blocks directly can still bypass this.

## Concurrency

Every record has a version stored in the book's persistent data. Reads return it as `version` and `ETag`. Send `If-Match: "3"` on PUT/DELETE to reject stale writes with **412**, or `If-None-Match: *` for create-only.

## Legacy notes

Tables from 0.1/0.2 (one manually placed barrel) are migrated automatically on startup and keep working. `/mcdb put` replaces an existing record with the same key. `/mcdb delete customers customer_001` removes it. Database barrels are read-only in the inventory UI, so inspect books there without moving them.

**Tables can be created in-game, from the console, or via `POST /api/v1/tables/{table}`.**

## Optional REST API

REST is disabled by default. In `plugins/MinecraftDB/config.yml`:

```yaml
rest:
  enabled: false
  host: 127.0.0.1
  port: 8765
  api-key: ""
```

Set `rest.enabled: true` and restart to enable it. If `rest.api-key` is empty, the plugin automatically generates a URL-safe token from **32 random bytes**. Treat the generated token as a secret. Every endpoint, including health, requires `Authorization: Bearer <token>`.

The following examples use a POSIX-compatible shell, `curl`, and an environment variable `MCDB_API_KEY` populated locally with your token. Never paste the real token into documentation or source control. On Windows, use WSL/Git Bash for this syntax or translate it to your shell.

```sh
# MCDB_API_KEY must already be set in this shell.
curl --fail-with-body -H "Authorization: Bearer ${MCDB_API_KEY}" \
  http://127.0.0.1:8765/api/v1/health

curl --fail-with-body -H "Authorization: Bearer ${MCDB_API_KEY}" \
  http://127.0.0.1:8765/api/v1/tables
# {"tables":["customers"]}

curl --fail-with-body -X PUT \
  -H "Authorization: Bearer ${MCDB_API_KEY}" \
  -H 'Content-Type: application/json' \
  --data '{"value":"{\"name\":\"Ada\",\"city\":\"Berlin\"}"}' \
  http://127.0.0.1:8765/api/v1/tables/customers/records/customer_001
# {"key":"customer_001","value":"{\"name\":\"Ada\",\"city\":\"Berlin\"}"}

curl --fail-with-body -H "Authorization: Bearer ${MCDB_API_KEY}" \
  http://127.0.0.1:8765/api/v1/tables/customers/records/customer_001
```

Values are **strings**. JSON may be stored *inside* a string, but `{"value":{"name":"Ada"}}` is not a valid write request. See [the complete REST API reference](docs/REST_API.md) for all endpoints, errors, security guidance, and Python examples.

### Security and execution model

- Keep the default loopback binding. Do not expose port 8765 directly to the public internet.
- For remote access, put a restricted reverse proxy with TLS in front of localhost. Bearer authentication alone does not encrypt traffic. Never expose a plain HTTP listener publicly.
- All endpoints require the same bearer token. This is not a per-user authorization system.
- Bukkit world access runs on the server's main thread with a five-second scheduler wait limit. HTTP workers and their queue are bounded. Apply HTTP read timeouts and rate limits at your reverse proxy, this embedded listener is not internet-hardened.
- REST authentication does not protect the physical barrel from players, hoppers, explosions, or other plugins.

## Honest limits, before you fire your DBA

- **27 records per barrel**, tables grow into more barrels automatically. Lookups scan slots, there is no index.
- Table names and keys are case-sensitive and use 1–24 ASCII letters, digits, underscores, or hyphens.
- Each value fits at most **100 pages of 160 UTF-16 code units each**. Supplementary characters such as many emoji use two code units. Page splitting can reduce usable capacity. This is not a 16,000-byte guarantee.
- Values are opaque strings, not validated JSON. Chat commands may normalize spaces and have Minecraft's command-length limit. REST avoids chat input limits, not book capacity limits.
- Book rendering may clip text visually. Stored page text is the source of truth.
- No SQL engine, joins, transactions, fsync guarantees, or transactional crash recovery. A successful write means the in-memory operation completed, not that data was durably flushed to disk.
- Persistence follows Minecraft world saves. `/save-all flush` followed by a controlled restart is a useful manual check, **not** a transactional durability promise.
- Back up the world and plugin configuration together. Do not move or copy registered barrels. No automated migration or recovery is promised.
- Use a private test world and synthetic data only. This is an experiment, not a production or MySQL replacement.

## Verification

Both standalone suites run automatically during `mvn test` / `mvn package`. The REST suite performs real HTTP requests against a mock storage backend, so it does not replace live Paper checks.

Observed on Paper 26.3 / Java 25: plugin enabled, unauthenticated HTTP rejected, REST PUT/GET round-tripped Unicode through a real barrel book and `/mcdb get`, data survived `/save-all flush` plus a controlled restart, and DELETE removed the temporary test record. The listener bound only to loopback. These checks are not a blanket compatibility or crash-durability guarantee.

Licensed under [MIT](LICENSE).
