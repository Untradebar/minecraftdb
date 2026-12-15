# Verification

## Automated

Run `mvn clean package`: standalone codec, BookLayout and HTTP integration suites execute via exec-maven-plugin in the test phase. The initial Surefire discovery can report zero JUnit tests; the subsequent exec suite summaries are the actual assertions.

0.4.0 observed: codec checks passed, 24 layout checks and 1,279 HTTP assertions passed. The HTTP backend is a mock with 1,007-record pagination, so this does not prove Bukkit persistence on its own.

Run `python -m unittest discover -s demo -p 'test_*.py'`: six real-HTTP proxy tests cover static UI, token injection, forbidden writes/paths, Host restrictions, redirect refusal and unavailable upstream handling.

## Live Paper verification, 0.4.0

On Paper 26.3 / Java 25 with a world backup before update:

- Existing eight tables passed the integrity scan without repair.
- Previewing a 505-record import did not create records.
- Apply allocated 19 barrels and stored 505 records.
- JSON, Unicode, emoji and literal section-sign text round-tripped exactly.
- Search pagination returned 500 then 5 distinct records, ending with null cursor.
- Export matched original values. Default reimport skipped existing keys. Explicit overwrite changed the selected record.
- Stats and check REST endpoints and console commands responded correctly.
- Console JSON export and default import preview succeeded.
- Only the verification table and its records were removed afterwards.
- Local demo browser test loaded live tables/results, opened the book reader, showed no JavaScript errors and fit a 390-pixel viewport.

## Still manual / limitations

- Inspect the new in-game cover and pretty JSON view visually. Unit and live data-roundtrip tests do not establish that every font/glyph fits the Minecraft book UI.
- Test explosion/hopper protection in a disposable world. User previously confirmed that breaking protected barrels was prevented.
- No crash-recovery, ACID, performance or fsync guarantee. A clean integrity report is not evidence that the world was saved.
- For a corruption drill, use a separate test table and backup. Verify missing barrels, malformed books and duplicate keys are reported without repair.
- Test cursors with concurrent edits knowing that pagination is not a snapshot.
