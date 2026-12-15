# Void Library

MinecraftDB's optional library world is a walkable building in an otherwise empty world. Tables get numbered rooms with signs, paths, lighting and ordered barrel positions. Each room supports up to 64 barrels. There is no terrain generation, mob spawning or changing weather in the library.

## Migration

Back up the complete server first. With the new plugin installed:

```text
/mcdb migrate-library
/mcdb migrate-library apply
/mcdb library
```

The first command previews. Apply copies and verifies books, preserving item metadata and record versions before changing the table registrations. Original barrels are retained for recovery, not removed automatically. Do not edit the recovery copies and assume they are still active records.

`/mcdb library` teleports the player to the library. Existing API routes do not change. After migration, new tables and growing tables allocate neatly arranged barrels in the library.

## Optional dedicated main world

For a dedicated database server, stop the server before changing its world configuration. **Paper 26 uses a dimension-based layout:** custom library chunks may be under `<old-main>/dimensions/minecraft/mcdb_library/`, whereas the new main world loads `<new-main>/dimensions/minecraft/overworld/`. Simply changing `level-name` does not move those chunks or their world UUID. With Minecraft fully stopped, transfer the complete dimension directory including its Paper metadata, preserve player data, and verify table UUIDs and all exported records after restart. Never copy live region files.

```properties
# server.properties
level-name=mcdb_library
generate-structures=false
view-distance=6
simulation-distance=4
```

```yaml
# bukkit.yml, merge into existing settings
worlds:
  mcdb_library:
    generator: MinecraftDB
```

The plugin loads at STARTUP so the void generator is available before world creation. Migrate and verify the data before switching the main world. Archive the old world outside the active instance instead of deleting it. Keep matching plugin configuration and world backups for rollback.

The library protects its structure against normal player edits and explosions and returns falling visitors to the spawn area. Administrator commands and other plugins can still bypass event protection. It is not a storage security boundary.

## Resource expectations

An empty world avoids normal terrain/structure generation and reduces region-file storage. Existing Java heap allocation is not automatically reduced. Only visited/needed chunks are loaded, but scans still load the relevant barrel chunks. No CPU/RAM savings are guaranteed without measurement.
