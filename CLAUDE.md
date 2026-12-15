# MinecraftDB — instructions for Claude Code

## Product vision
MinecraftDB is an experimental, walkable database inside Minecraft Java Edition. Slogan: **NoSQL? No. Just books.** The idea came from a joke about encoding customer records as chess moves. We want a real, reproducible open-source-style engineering project, not a practical replacement for PostgreSQL. Build it for an owned/private Minecraft server, using synthetic data only. English code and public project documentation; communicate with the owner in German unless asked otherwise.

## Non-negotiable architecture
- Real Minecraft written books (`WRITTEN_BOOK`) hold the authoritative record payload. A book must be inspectable in-game.
- The Minecraft world is the persistent backing store. No external SQL/NoSQL engine, payload sidecar files or remote service that stores authoritative values. Coordinates, configuration, integrity metadata and rebuildable indexes are acceptable; document where each lives.
- Do not silently use a conventional database as a fallback. Do not rely on obscurity for security, use another provider as unauthorized storage, or use real customer data in demos.
- Keep the server private; no automatic public deployment, repository publication, account creation or exposure of API ports. No secrets in code or Git. Ask before irreversible world changes, publishing or spending money.
- All Bukkit/Paper world and inventory reads and writes must occur on the supported server thread (ordinary Paper, not Folia). Network threads must submit work safely, with bounded queues and timeouts. Never block the server thread waiting for HTTP or network I/O.

## Existing baseline
Version 0.1.0, Maven project, Java 21, intended Paper 1.21.11. The existing source is retained unchanged. See `README.md`, `docs/HANDOFF.md`, `docs/ROADMAP.md` and `docs/TEST_PLAN.md`. Standalone codec tests passed on JDK 21; full Paper build and server integration are unverified. Do not describe the plugin as production-ready. Verify target version, API signatures and build first. Do not silently upgrade major versions or change storage format. The owner has not chosen an API library, license, final hardware or repository URL.

## How to work
1. Inspect the repository; run the build/test commands in the handoff. If dependencies or server are unavailable, record the exact blocker rather than claiming success.
2. Use small changes and tests; preserve existing commands and existing v0.1 worlds or explicitly provide a safe migration path.
3. Prioritize a verified local end-to-end demo before scaling, REST, dashboard or benchmarks. Use the ordered milestones in `docs/ROADMAP.md` as proposals, not already implemented features.
4. Keep README and changelog current. Record commands actually run, test results, assumptions and unresolved issues. Report what is still untested.
5. Never include a real personal record, token, private domain or secret in examples. Example records may be `demo_001` with synthetic fields.

## Definition of done for the next milestone
Build a JAR, verify installation on the chosen Paper server, demonstrate create/put/get/list/delete, exact payload round-trip including Unicode, save/restart persistence, and report any failure. Confirm that book pages contain the payload, not just a pointer. If a runtime test cannot be performed, give exact manual verification steps and mark it pending.
