# Manual and automated acceptance plan

Status: pending unless stated otherwise. Run only on an owned disposable server/world, with synthetic records.

1. Run `mvn -B clean package` and explicitly run `BookCodecTest`; standalone codec test was rerun and passed at handoff, full build pending. Confirm generated JAR and API compatibility. Make CI fail if tests fail.
2. Install JAR and restart Paper. Confirm plugin enabled without exceptions; `/mcdb help` works as OP; unauthorized non-OP command rejected.
3. Place an empty barrel, look at it, then run `/mcdb create customers`. Check config contains world UUID/coordinates only. Reject nonempty barrels, duplicate table name, and second registration of same barrel.
4. `/mcdb put customers demo_001 {"name":"Demo","city":"Berlin"}`; `/mcdb get customers demo_001`; `/mcdb list customers`; `/mcdb tables`. Verify author/title/pages physically on the item, return it to its original slot. Use no real customer data.
5. Update the same key, verify slot count stays constant; delete it, verify missing read and missing delete errors. Test multiple tables and case sensitivity.
6. Test empty value via internal codec/API when available; whitespace, multiline, non-ASCII, emoji across page boundary, max pages and over-limit rejection. Compare exact stored string and returned value on a real server; report command-channel normalization separately.
7. Fill 27 slots; verify next new insert fails cleanly and updating existing key still works. Verify no overwrite of unrelated items. Check duplicate keys, stacks and manipulated books. Current physical access protection is absent; the future fix must reject unsafe behavior.
8. Create synthetic record; `/save-all flush`; stop normally; restart; read record and inspect book. Verify plugin config persists and payload is not present in external plugin files. Record expected save semantics vs. abrupt crash (only on disposable test copy).
9. Back up world and plugin config together on stopped server, restore to a separate disposable instance and verify. Test missing world/barrel and document recovery limits; never use a real world for destructive tests.
10. Once REST exists: verify auth, invalid data, request size, capacity and overload behavior; verify access is local by default, correct server-thread scheduling, shutdown, retries/timeouts and no payload sidecar. Run concurrent CRUD and restart checks.

Record each outcome as PASS, FAIL, BLOCKED or NOT RUN, with environment, command/output and reproducible steps. Do not label v0.1 production-ready.
