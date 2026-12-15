# Changelog

## 0.2.0

- Optional loopback REST API with generated bearer key, JSON errors and bounded HTTP workers.
- GET tables/keys/records, PUT string values, DELETE records, authenticated listener health.
- All world operations dispatched to the Minecraft main thread with bounded wait.
- Explicit input/body/book capacity limits, owner-only configuration permissions where supported.
- Real HTTP integration tests for CRUD, authentication, Unicode, capacity, errors and thread confinement.
- API reference with curl/Python examples and honest durability/security limitations.

## 0.1.0

- Initial barrel tables, book records, command CRUD and codec tests.
