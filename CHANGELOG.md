# Changelog

## 0.3.0

- Tables place their own barrels in a sky storage grid (`/mcdb create`, `POST /api/v1/tables/{t}`), only into air.
- Tables grow across multiple barrels automatically (default max 64 barrels = 1728 records).
- Database barrels protected against breaking, explosions, fire, hoppers and inventory edits.
- Record versions with ETag, If-Match and If-None-Match (412 on conflict).
- `/mcdb where`, `/mcdb adopt`, `/mcdb drop` (empty tables only). Old single-barrel configs migrate automatically.

## 0.2.0

- Optional loopback REST API with generated bearer key, JSON errors and bounded HTTP workers.
- GET tables/keys/records, PUT string values, DELETE records, authenticated listener health.
- All world operations dispatched to the Minecraft main thread with bounded wait.
- Explicit input/body/book capacity limits, owner-only configuration permissions where supported.
- Real HTTP integration tests for CRUD, authentication, Unicode, capacity, errors and thread confinement.

## 0.1.0

- Initial barrel tables, book records, command CRUD and codec tests.
