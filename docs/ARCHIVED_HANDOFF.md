# Project handoff — 14 December 2026

## Owner's request and scope
The owner wants to continue the Minecraft book database with Claude. The conversation established: a Minecraft world as a database, storage in actual written books, a walkable library, eventual API/SDK/dashboard and a possible public GitHub project. Only the v0.1 command-based prototype exists today. The original conversation joked about hidden data; this is a novelty storage system, not concealment, encryption or a security control. All future technical choices listed here are suggested defaults, not user-approved commitments.

## Source map
| Path | Purpose |
|---|---|
| `pom.xml` | Java 21, Paper API 1.21.11-R0.1-SNAPSHOT (provided), Maven compiler plugin |
| `src/main/java/io/github/minecraftdb/MinecraftDB.java` | JavaPlugin, command dispatch, table registration, inventory CRUD |
| `src/main/java/io/github/minecraftdb/BookCodec.java` | Key validation, split and join plain-text pages |
| `src/main/resources/plugin.yml` | Plugin metadata and mcdb command, minecraftdb.admin permission default op |
| `src/test/java/io/github/minecraftdb/BookCodecTest.java` | Standalone test main, not a JUnit test suite |
| `.github/workflows/build.yml` | Build and explicitly run codec tests, upload JAR artifact |
| `README.md` | Original instructions and known limits |
| `CLAUDE.md` | Project rules for Claude Code |

## v0.1 storage format (actual implementation)
- Table: one registered barrel with 27 inventory slots. Config stores `tables.<name>.world` (UUID), `.x`, `.y`, `.z`. Each barrel is registered at most once; `create` requires an empty barrel targeted by the player within six blocks.
- Record: one `WRITTEN_BOOK` item with author `MinecraftDB`, title = key, pages = plain text split by `BookCodec`. Keys/table names case sensitive and restricted to `[a-zA-Z0-9_-]{1,24}`. No schema or JSON validation. Duplicate key lookup fails if duplicates are detected. Updates replace an existing item; deletes clear its slot.
- Page codec: up to 100 pages of 160 UTF-16 code units each, preserving valid surrogate pairs across boundaries. At most 16,000 code units, potentially fewer. This is not a byte limit and not necessarily fully visible on-screen. The actual command channel has a much smaller limit and may normalize whitespace. `decode` joins the stored strings.
- `config.yml` is metadata, not record storage. Normal Minecraft world persistence saves book item contents. The system does not currently guarantee fsync, atomic commits or crash recovery.
- Commands: `/mcdb help`, `/mcdb create <table>`, `/mcdb tables`, `/mcdb put <table> <key> <text>`, `/mcdb get <table> <key>`, `/mcdb list <table>`, `/mcdb delete <table> <key>`. Console can run all except create. Command permission defaults to OP.

## Build and verification
From the project directory with JDK 21 and Maven installed:
```sh
mvn -B clean package
java -cp target/classes:target/test-classes io.github.minecraftdb.BookCodecTest
```
Windows classpath separator is `;` instead of `:`. Maven's test phase alone should not be assumed to run the standalone test main. Expected artifact: `target/minecraftdb-0.1.0.jar` (only after successful build). Copy it to a private Paper test server's `plugins/` directory, restart and follow `docs/TEST_PLAN.md`. GitHub Actions is an alternative build route, not a deployed workflow or existing repository.

### Verified status at handoff
The original Java sources were inspected and preserved. `javac` and the standalone codec test main were rerun successfully in the handoff environment; see `codec-test-result.txt` in this directory. JDK was OpenJDK 21.0.12.1. Maven was not installed there; the full dependency build, plugin load, real book serialization and restart persistence were not checked. No compiled plugin JAR is included. No live server was accessed, no GitHub repository was created, no license was selected.

## Known issues / audit backlog
- One barrel/table, 27 records; linear scans. No table deletion, rename, multi-barrel allocation or drop semantics.
- Anyone with physical world access can manipulate registered barrels via GUI, hoppers, destruction, other plugins, etc. Author/title identification is not authentication. Stacked, copied or forged books, unexpected inventory contents and duplicate keys need an explicit integrity policy.
- No exact binary/large payload input; command joins arguments. Empty text is supported in codec but cannot reliably be entered via the command. Test Paper page round-trip for whitespace, Unicode, formatting and edge cases; do not assume the codec alone proves persistence.
- `inventory()` resolves world by UUID, then accesses a block. Missing world/barrel is handled, but corrupted config, chunk loading, main-thread latency and world replacement need a policy. Current config/world backup must be coordinated; a mismatched restore can leave orphan records.
- `saveConfig()` and normal world save are not a transactional pair. Acknowledgment means the inventory was changed in memory, not guaranteed crash-durable.
- No REST, SDK, encryption, authorization beyond admin command, integrity checksum, benchmark, Docker setup or integration suite exists yet.
