# MinecraftDB

**NoSQL? No. Just books.**

An experimental key-value database made from real Minecraft written books. Each table is a registered barrel, and each record is one book. Its title is the key, its pages are the actual plain-text value. No external database, payload sidecar or network service is used. Table coordinates alone are saved in `plugins/MinecraftDB/config.yml`.

## Requirements

- Minecraft Java Edition server running Paper 1.21.11 (other versions untested)
- JDK 21 and Maven 3.9+ to build
- Operator status for commands by default
- A private, disposable test world

## Build and install

```sh
mvn clean package
java -cp target/classes:target/test-classes io.github.minecraftdb.BookCodecTest
```

Copy `target/minecraftdb-0.1.0.jar` to the server's `plugins/` directory and restart it. Alternatively, push the project to a GitHub repository; the included Actions workflow builds the JAR and uploads it as an artifact. No repository has been created for you.

## Try it

Place an empty barrel and look at it within six blocks. In the Minecraft chat:

```text
/mcdb create customers
/mcdb put customers customer_001 {"name":"Ada","city":"Berlin"}
/mcdb get customers customer_001
/mcdb list customers
/mcdb tables
```

Open the barrel to inspect the written book (put it back in the same barrel afterwards). `put` with the same key replaces the old book. `/mcdb delete customers customer_001` deletes it. After adding a test record, use the normal server save (`/save-all flush`) and restart to manually check persistence. The server console can run all database commands except `create`.

## Limitations

- 27 records per table, one barrel per table; no indexing beyond a scan of 27 slots.
- Keys/table names are case-sensitive, 1–24 ASCII letters, digits, underscores or hyphens.
- Values are opaque plain text, not validated JSON. Command input joins space-separated arguments and may normalize spaces. The Minecraft chat itself limits command length. The internal codec supports 100 pages of 160 UTF-16 code units (less when split boundaries require it). Page rendering may truncate text that exceeds the visual book area; stored pages are the source of truth.
- There is no REST API, authentication beyond in-game command permission, SQL, encryption, or transaction/crash recovery. The world saves according to Minecraft's normal save behavior.
- Physical barrel access is NOT protected by this plugin. Players, hoppers, explosions and other plugins can alter or destroy records. The author/title marker is identification, not authentication. Use only a private disposable test world and synthetic data.
- Back up both the Minecraft world and the plugin config together. Do not copy/move registered barrels. No automated migration or recovery is implemented.
- The standalone codec tests were run using JDK 21; the full Paper build and live integration must be verified on a real server.

## Roadmap

Multiple barrels per table, an optional chiseled-bookshelf view, better payload input, local API, integrity checks, and integration tests.
