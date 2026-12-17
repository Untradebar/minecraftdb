<div align="center">

**Store key-value data in a Minecraft world you can walk through, and read it back over a normal REST API.**

<img src="docs/images/icon.svg" alt="MinecraftDB icon: a pixel barrel with a red book" width="96">

# MinecraftDB
### Your database administrator is a creeper.

**Real books. Real barrels. A surprisingly usable HTTP API.**

[![Build](https://github.com/Untradebar/minecraftdb/actions/workflows/build.yml/badge.svg)](https://github.com/Untradebar/minecraftdb/actions)
![Java 21+](https://img.shields.io/badge/Java-21%2B-b07219)
![Paper](https://img.shields.io/badge/Server-Paper-6c9b57)
[![MIT](https://img.shields.io/badge/License-MIT-d7a954)](LICENSE)

[**▶ Live demo**](https://untradebar.github.io/minecraftdb/demo/) · [Quick start](#quick-start) · [API reference](docs/REST_API.md) · [Demo client](demo/README.md) · [Changelog](CHANGELOG.md)

</div>

<p align="center"><img src="docs/images/demo.gif" alt="A curl PUT request, the resulting book in a barrel in the void library, and the web viewer" width="720"></p>

---

> NoSQL? No. Just books.
>
> A table is a collection of Minecraft barrels. A row is a written book.
> The title is the key, the data pages contain the value. Yes, you can visit your data in-game.

## What you can do

| 🛢️ Store | 🔎 Explore | 🛡️ Inspect |
| --- | --- | --- |
| Automatically place and expand barrels | Search text, key prefixes and JSON fields | Read-only integrity checks |
| Read/write/delete over authenticated HTTP or SQL | Cursor pagination with stable key sorting | Barrel, record and page statistics |
| Conditional writes with ETags | Right-click books to read them in-game | JSON export and preview-first import |
| Keep payloads in real books | A local browser demo with a book reader | Backups remain your responsibility |

**Limited SQL over HTTP. No ACID guarantees. Not a replacement for production MySQL.** It's a small experimental key-value database with an unusually walkable storage engine.

## Quick start

### 1. Build and install

Requires Maven 3.9+ and Java 21 for building against Paper 1.21.11. The live test environment uses Paper 26.3 / Java 25. Your Paper version may require newer Java. Not Folia-compatible.

```sh
git clone https://github.com/Untradebar/minecraftdb.git
cd minecraftdb
mvn clean package
```

Download the JAR from the [latest release](https://github.com/Untradebar/minecraftdb/releases/latest) (or build it with `mvn clean package`, output in `target/`) and copy it into your Paper server's `plugins/` directory, then restart. Use a disposable test world first.

### 2. Create your first table

```text
/mcdb create customers
/mcdb put customers ada {"name":"Ada","city":"Berlin"}
/mcdb get customers ada
/mcdb where customers
```

No manual barrel placement. The plugin places barrels into **air only** in a configurable storage grid near spawn, eight blocks below the world's build limit. A full table expands automatically up to the configured barrel limit, default 64 barrels / 1,728 slots.

Visit the coordinates, open a barrel and **right-click a book** to read it without taking it. Admin access is required. `/mcdb adopt customers` registers an existing empty barrel instead.

### 3. Enable HTTP

The API is **off by default**. Edit `plugins/MinecraftDB/config.yml`, then restart:

```yaml
rest:
  enabled: true
  host: 127.0.0.1
  port: 8765
  api-key: "" # blank generates a random key; keep the resulting config private
```

Set your private key in `MCDB_API_KEY` locally, then:

```sh
API=http://127.0.0.1:8765/api/v1
curl -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables"
curl -X POST -H "Authorization: Bearer $MCDB_API_KEY" "$API/tables/orders"
curl -X PUT -H "Authorization: Bearer $MCDB_API_KEY" \
  -H 'Content-Type: application/json' --data '{"value":"One enchanted book, please."}' \
  "$API/tables/orders/records/order_001"
curl -G -H "Authorization: Bearer $MCDB_API_KEY" \
  --data-urlencode 'q=enchanted' "$API/tables/orders/search"
```

### 4. Ask it in SQL

```sh
curl -H "Authorization: Bearer $MCDB_API_KEY" -H 'Content-Type: application/json' \
  --data '{"sql":"SELECT status, COUNT(*) AS n FROM orders GROUP BY status ORDER BY n DESC"}' \
  "$API/sql"
```

SQL over your books (`SELECT` since 0.9.0, writes since 0.10.0): `SELECT` with `WHERE`, `GROUP BY`, aggregates and `ORDER BY`, plus `INSERT`, `UPDATE` and `DELETE`. Every row is still one written book, JSON fields are columns (`address.city`). [SQL reference](docs/REST_API.md#sql-queries).

### Remote MySQL profiles (experimental)

MinecraftDB 0.12.0 can give each application its own MySQL login, port and set of library rooms. No remote listener starts by default. Use a full JDK with `keytool` and a trusted client that supports MySQL TLS.

1. In the Paper console, replace `db.example.org` with the reachable server name and `<client-public-IPv4>` with the application's outbound IPv4 address:

   ```text
   mcdb remote create myapp db.example.org 13317 <client-public-IPv4>
   ```

2. Allow TCP traffic to that port only from the client address. The plugin does not configure DNS, NAT or your firewall.
3. Wait for the listener confirmation. Read `plugins/MinecraftDB/remote/myapp/connection.properties` privately for the host, port, user, password and database. Give the client `server.pem` and enable hostname verification. The self-signed certificate lasts 365 days. Never share the private key or the whole profile directory.
4. Check the connection with `SELECT DATABASE()` and `SHOW TABLES`. New profiles start empty. SQL table names up to 64 letters, digits, underscores or hyphens map to shorter room names. Back up `rooms.properties` and the rest of the private profile alongside the world.

Use `mcdb remote disable myapp` to stop access across restarts and `mcdb remote enable myapp` to restore it. REST and server administrators retain full access. HTTPS on a website does not encrypt its database connection.

### Local MySQL listener (experimental)

Install **one** `minecraftdb-0.12.0-rc2.jar` in Paper's `plugins/` directory. No separate bridge, SQL server or REST listener is required. Start once to generate `plugins/MinecraftDB/config.yml`. With Paper stopped, set `mysql.enabled: true` in the generated mapping and review `mysql.tables` (the twelve default WordPress tables). Only listed rooms are accessible. Restart Paper and connect via TCP loopback on port `13316`, database and user `minecraft`, using the generated `mysql.password`. Never share the config. REST remains independently configurable.

Migrating from a test bridge? Back up the world, config and exports, pause WordPress, stop the bridge and reuse its connection settings before restarting Paper. Keep only one plugin version installed. Check the listener log, existing posts and a draft before resuming traffic. Do not run two writers against the same rooms.

### MySQL storage and transaction limits

On both listeners, `START TRANSACTION` or `BEGIN` buffers row changes until `COMMIT` or `ROLLBACK`. DDL implicitly commits. No crash-atomic commits, savepoints or full transaction isolation. Local listener: no TLS. No prepared statements or DROP TABLE. A statement can partially apply. Each relational room stores a `-mcdb-schema` book and oversized rows use continuation books. Avoid editing those books via REST. Keep WordPress rooms private: they contain account and session data.

For remote REST access use a TLS reverse proxy with access controls and limits. Do not expose the plain HTTP listener to the internet or embed the bearer key in a public frontend.

## A walkable void library

<p align="center"><img src="docs/images/library-exterior.jpg" alt="The library rotunda with its copper dome, seen from above" width="49%"> <img src="docs/images/library-dome.jpg" alt="Inside the rotunda under the dome" width="49%"></p>
<p align="center"><img src="docs/images/library-hall.jpg" alt="Quartz colonnade in the entrance hall" width="32%"> <img src="docs/images/library-room-door.jpg" alt="Labeled doorway into a table room" width="32%"> <img src="docs/images/library-room.jpg" alt="A table room with barrel shelves and a lectern" width="32%"></p>
<p align="center"><img src="docs/images/barrel-books.jpg" alt="A table barrel full of record books" width="32%"> <img src="docs/images/book-cover.jpg" alt="Cover page of a record book" width="32%"> <img src="docs/images/book-formatted.jpg" alt="Formatted JSON page inside a record book" width="32%"></p>

Turn your database into a building: a domed rotunda with twelve table rooms per floor, labeled doorways and barrels neatly shelved along the walls, in an empty world. `/mcdb migrate-library` previews the move, `/mcdb migrate-library apply` copies and verifies the books, and `/mcdb library` takes you there. [Migration and dedicated-server setup](docs/VOID_LIBRARY.md).

## The demo: a window into your barrels

<p align="center"><img src="docs/images/dashboard-overview.jpg" alt="Dashboard with statistics and a clickable floor plan of the library" width="62%"> <img src="docs/images/dashboard-mobile.jpg" alt="Dashboard on a phone" width="22%"></p>
<p align="center"><img src="docs/images/dashboard-book.jpg" alt="Reading a record as a book in the dashboard" width="85%"></p>

The [official demo](demo/README.md) is a small **read-only local web client**. Browse tables on a clickable floor plan of the library, search records, turn book pages, inspect statistics and download JSON exports. It works on phones too.

```sh
# MCDB_API_KEY must already be set, or use MCDB_API_KEY_FILE.
# MCDB_URL defaults to http://127.0.0.1:8765/api/v1
python demo/server.py
```

Open **http://127.0.0.1:8080**. The Python proxy keeps the upstream API key on the server side, not in the HTML or browser storage. No npm installation, CDN or third-party Python packages.

## A database you can inspect

```text
/mcdb check
/mcdb stats
/mcdb stats customers
```

The check reports missing barrels, malformed records and duplicate keys. **It never repairs anything.** Statistics describe the scan: record counts, occupied pages and remaining capacity. A successful scan is **not evidence of a saved world**.

Export/import are portable JSON, not replacements for backups. Import defaults to a preview and skips existing keys. Explicit apply and overwrite options are documented in the [API reference](docs/REST_API.md).

## How it works

```mermaid
flowchart LR
    Client[HTTP client / local demo] --> Auth[Bearer authentication]
    Auth --> HTTP[Bounded HTTP workers]
    HTTP --> Main[Paper main-thread operations]
    Main --> Barrels[Registered barrels]
    Barrels --> Books[Written books: keys + data pages]
    Books --> Save[Minecraft world saves]
```

Table locations, allocator settings and the REST credential are configuration. Payloads live in books, not a hidden database. Each table gets an in-memory key index (rebuilt from the books after every restart) plus a bounded value cache, so single-record reads touch one slot instead of scanning the table. Presentation pages may include a cover and, for values up to 4,000 characters, formatted JSON; metadata identifies the original data-page range so display formatting does not rewrite the stored value. Legacy books remain readable.

## Honest limits

- Names: 1–24 ASCII letters, digits, `_` or `-`, case-sensitive.
- Values: strings, up to 100 data pages of 160 UTF-16 code units each. Supplementary characters consume two units. No promise of 16,000 arbitrary Unicode characters.
- One book per slot, 27 slots per barrel. Key index only (no value index), no joins over HTTP or transactional crash recovery.
- World access runs on the main thread. Imports run as tick-batched background jobs and value searches load in batches of 128, but `/check` and the first access of a table after a restart still decode every book once.
- Cursor pages are not a cross-request snapshot. Concurrent inserts/deletes can change the results.
- A successful write means live inventory was updated, **not fsynced**. Minecraft controls saves. Back up the world and plugin configuration together.
- ETags provide optional conditional updates, not transactions. They are random per write, so deleting and re-creating a key does not revive an old ETag.
- Protection uses Bukkit events. Other plugins or administrator commands that directly edit blocks can bypass it. Never treat a barrel as a security vault.
- Import validates input and capacity but is not a crash-safe transaction. Preview does not reserve capacity. Apply checks again.
- Four HTTP workers, bounded queue. Overload can disconnect requests. Configure proxy timeouts and rate limits.

## Development

```sh
mvn clean package
```

The Maven test phase runs codec, book-layout, real-HTTP, import-job, index and stats tests. HTTP tests use a mock storage backend, so they complement rather than replace live Paper acceptance checks. See [verification notes](docs/TEST_PLAN.md).

[MIT licensed](LICENSE).

**NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.** MinecraftDB is an independent community project with no partnership or business relationship with Mojang or Microsoft. It ships no Mojang assets; the icon is original pixel art. See [TRADEMARKS.md](TRADEMARKS.md).

<div align="center">

**Please don't DROP TABLE with a pickaxe.**

</div>
