package io.github.minecraftdb;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

public final class MinecraftDB extends JavaPlugin implements Listener {
    private static final String AUTHOR = "MinecraftDB";
    private static final int SLOTS = 27;
    private NamespacedKey versionKey, dataStartKey, dataCountKey;
    private static final String SCAN_NOTE = "Scan is not a world-save guarantee";
    private static final com.google.gson.Gson JSON = new com.google.gson.GsonBuilder().disableHtmlEscaping().create();
    private final Set<String> protectedBlocks = new HashSet<>();
    private RestApi rest;
    private VoidLibrary library;

    @Override public org.bukkit.generator.ChunkGenerator getDefaultWorldGenerator(String worldName, String id) {
        return VoidLibrary.WORLD.equals(worldName) ? VoidLibrary.generator() : null;
    }
    private volatile boolean stopping;

    private record Slot(Inventory inventory, int index) {}

    @Override public void onEnable() {
        versionKey = new NamespacedKey(this, "version");
        dataStartKey = new NamespacedKey(this, "data_start");
        dataCountKey = new NamespacedKey(this, "data_count");
        library = new VoidLibrary(this);
        getConfig().addDefault("library.enabled", false);
        getConfig().addDefault("tables", new LinkedHashMap<String, Object>());
        getConfig().addDefault("rest.enabled", false);
        getConfig().addDefault("rest.host", "127.0.0.1");
        getConfig().addDefault("rest.port", 8765);
        getConfig().addDefault("rest.api-key", "");
        getConfig().addDefault("storage.world", Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().get(0).getName());
        getConfig().addDefault("storage.next-slot", 0);
        getConfig().addDefault("storage.spacing", 2);
        getConfig().addDefault("storage.row-length", 16);
        getConfig().addDefault("storage.max-barrels-per-table", 64);
        getConfig().addDefault("import.batch-per-tick", 8);
        getConfig().addDefault("import.save-world-after-job", false);
        getConfig().options().copyDefaults(true);
        if (getConfig().getString("rest.api-key", "").isBlank()) {
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            getConfig().set("rest.api-key", Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        }
        migrateLegacyTables();
        saveConfig();
        try { java.nio.file.Files.setPosixFilePermissions(new java.io.File(getDataFolder(), "config.yml").toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (java.io.IOException | UnsupportedOperationException e) { getLogger().warning("Protect config.yml: it contains the REST API key."); }
        rebuildProtection();
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(library, this);
        Bukkit.getScheduler().runTask(this, () -> { if (library.enabled()) library.world(); });
        Bukkit.getScheduler().runTaskTimer(this, this::tickJobs, 1L, 1L);
        if (getConfig().getBoolean("rest.enabled")) {
            try {
                rest = new RestApi(getConfig().getString("rest.host"), getConfig().getInt("rest.port"),
                        getConfig().getString("rest.api-key"), database(), this::dispatch);
                rest.start();
                getLogger().info("REST API listening on " + getConfig().getString("rest.host") + ":" + rest.port());
            } catch (Exception e) {
                getLogger().severe("REST API could not start: " + e.getClass().getSimpleName());
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }
        getLogger().info("MinecraftDB enabled with " + protectedBlocks.size() + " protected barrel(s). Use /mcdb help.");
    }

    @Override public void onDisable() {
        stopping = true;
        if (rest != null) rest.close();
        for (ImportJob job : jobQueue) job.fail("Server stopped. Re-run the import: existing keys are skipped.");
    }

    // ---------- storage layout ----------

    /** 0.1/0.2 stored one barrel as x/y/z. Convert to a barrel list without moving anything. */
    private void migrateLegacyTables() {
        ConfigurationSection tables = getConfig().getConfigurationSection("tables");
        if (tables == null) return;
        for (String t : tables.getKeys(false)) {
            String base = "tables." + t;
            if (!getConfig().isList(base + ".barrels") && getConfig().contains(base + ".x")) {
                getConfig().set(base + ".barrels", new ArrayList<>(List.of(
                        getConfig().getInt(base + ".x") + "," + getConfig().getInt(base + ".y") + "," + getConfig().getInt(base + ".z"))));
                getConfig().set(base + ".x", null);
                getConfig().set(base + ".y", null);
                getConfig().set(base + ".z", null);
            }
        }
    }

    private static String id(Block b) { return b.getWorld().getUID() + ":" + b.getX() + ":" + b.getY() + ":" + b.getZ(); }

    private void rebuildProtection() {
        protectedBlocks.clear();
        protectedBlocks.addAll(getConfig().getStringList("library.retired-barrels"));
        ConfigurationSection tables = getConfig().getConfigurationSection("tables");
        if (tables == null) return;
        for (String t : tables.getKeys(false)) {
            String world = getConfig().getString("tables." + t + ".world");
            for (String pos : getConfig().getStringList("tables." + t + ".barrels")) protectedBlocks.add(world + ":" + pos.replace(',', ':'));
        }
    }

    private boolean isProtected(Block b) { return b != null && protectedBlocks.contains(id(b)); }
    private boolean isProtected(Inventory inv) {
        if (inv == null || inv.getType() != org.bukkit.event.inventory.InventoryType.BARREL) return false;
        Location l = inv.getLocation();
        return l != null && isProtected(l.getBlock());
    }

    private List<String> tableNames() {
        ConfigurationSection s = getConfig().getConfigurationSection("tables");
        return s == null ? List.of() : s.getKeys(false).stream().sorted().toList();
    }

    /** Places a new barrel in the configured sky storage grid. Only ever replaces air. */
    private Block allocateBarrel() {
        return allocateBarrel(Bukkit.getWorld(getConfig().getString("storage.world")));
    }

    private Block allocateBarrel(World w) {
        if (w == null) throw new RestApi.ApiException(409, "world_unavailable", "Storage world is not loaded.");
        if (!getConfig().contains("storage.origin.x")) {
            Location spawn = w.getSpawnLocation();
            getConfig().set("storage.origin.x", spawn.getBlockX() + 64);
            getConfig().set("storage.origin.y", w.getMaxHeight() - 8);
            getConfig().set("storage.origin.z", spawn.getBlockZ() + 64);
        }
        int ox = getConfig().getInt("storage.origin.x"), oy = getConfig().getInt("storage.origin.y"), oz = getConfig().getInt("storage.origin.z");
        int spacing = Math.max(1, getConfig().getInt("storage.spacing")), row = Math.max(1, getConfig().getInt("storage.row-length"));
        if (oy < w.getMinHeight() || oy >= w.getMaxHeight()) throw new RestApi.ApiException(409, "storage_invalid", "storage.origin.y is outside the world.");
        int slot = getConfig().getInt("storage.next-slot");
        for (int attempts = 0; attempts < 4096; attempts++, slot++) {
            Block b = w.getBlockAt(ox + (slot % row) * spacing, oy, oz + (slot / row) * spacing);
            if (!b.getType().isAir() || isProtected(b)) continue;
            b.setType(Material.BARREL);
            getConfig().set("storage.next-slot", slot + 1);
            return b;
        }
        throw new RestApi.ApiException(409, "storage_full", "No free air block found in the storage area.");
    }

    private void createTable(String table) {
        if (getConfig().contains("tables." + table)) throw new RestApi.ApiException(409, "table_exists", "Table already exists.");
        Block b = library.enabled() ? library.allocate(table, 0) : allocateBarrel();
        registerTable(table, b);
    }

    private void registerTable(String table, Block b) {
        getConfig().set("tables." + table + ".world", b.getWorld().getUID().toString());
        getConfig().set("tables." + table + ".barrels", new ArrayList<>(List.of(b.getX() + "," + b.getY() + "," + b.getZ())));
        protectedBlocks.add(id(b));
        saveConfig();
    }

    private void adopt(Player p, String table) {
        if (getConfig().contains("tables." + table)) throw new IllegalArgumentException("Table already exists.");
        Block b = p.getTargetBlockExact(6);
        if (b == null || !(b.getState() instanceof Barrel barrel)) throw new IllegalArgumentException("Look at an empty barrel within 6 blocks.");
        if (library.owns(b.getWorld())) throw new IllegalArgumentException("Use /mcdb create for stable library room allocation.");
        if (isProtected(b)) throw new IllegalArgumentException("Barrel already registered.");
        if (!barrel.getInventory().isEmpty()) throw new IllegalArgumentException("Barrel must be empty.");
        registerTable(table, b);
    }

    private List<Block> barrels(String table) {
        String base = "tables." + table;
        String wid = getConfig().getString(base + ".world");
        if (wid == null) throw new RestApi.ApiException(404, "table_not_found", "Unknown table: " + table);
        World world = Bukkit.getWorld(UUID.fromString(wid));
        if (world == null) throw new RestApi.ApiException(409, "world_unavailable", "Table world is not loaded.");
        List<Block> out = new ArrayList<>();
        for (String pos : getConfig().getStringList(base + ".barrels")) {
            String[] c = pos.split(",");
            out.add(world.getBlockAt(Integer.parseInt(c[0]), Integer.parseInt(c[1]), Integer.parseInt(c[2])));
        }
        return out;
    }

    private List<Inventory> inventories(String table) {
        List<Inventory> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Block b : barrels(table)) {
            if (!seen.add(id(b))) throw new RestApi.ApiException(409, "duplicate_barrel", "A barrel is registered more than once.");
            if (!(b.getState(false) instanceof Barrel barrel)) throw new RestApi.ApiException(409, "barrel_missing", "A table barrel is missing at " + b.getX() + " " + b.getY() + " " + b.getZ() + ".");
            out.add(barrel.getInventory());
        }
        return out;
    }

    private BookMeta record(ItemStack item) {
        if (item == null || item.getType() != Material.WRITTEN_BOOK) return null;
        if (!(item.getItemMeta() instanceof BookMeta meta)) return null;
        return AUTHOR.equals(meta.getAuthor()) && meta.hasTitle() ? meta : null;
    }

    private long version(BookMeta meta) {
        Long v = meta.getPersistentDataContainer().get(versionKey, PersistentDataType.LONG);
        return v == null ? 1 : v;
    }

    private Slot find(List<Inventory> invs, String key) {
        Slot found = null;
        for (Inventory inv : invs) for (int i = 0; i < inv.getSize(); i++) {
            BookMeta meta = record(inv.getItem(i));
            if (meta != null && key.equals(meta.getTitle())) {
                if (found != null) throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key; inspect barrels manually.");
                found = new Slot(inv, i);
            }
        }
        return found;
    }

    private RestApi.Record get(String table, String key) {
        Slot s = find(structuredInventories(table), key);
        if (s == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
        BookMeta meta = record(s.inventory().getItem(s.index()));
        return new RestApi.Record(key, value(meta), version(meta));
    }

    private List<String> keys(String table) {
        List<String> keys = new ArrayList<>();
        for (Inventory inv : structuredInventories(table)) for (ItemStack item : inv.getContents()) {
            BookMeta meta = record(item);
            if (meta != null) keys.add(meta.getTitle());
        }
        return keys.stream().sorted().toList();
    }

    /** ifMatch: null = unconditional, -1 = must exist, n = must be version n. */
    private RestApi.Record put(String table, String key, String value, Long ifMatch, boolean ifNoneMatch) {
        BookCodec.name(key);
        BookCodec.encode(value);
        List<Inventory> invs = structuredInventories(table);
        Slot s = find(invs, key);
        long current = s == null ? 0 : version(record(s.inventory().getItem(s.index())));
        if (ifNoneMatch && s != null) throw new RestApi.ApiException(412, "precondition_failed", "Record already exists.");
        if (ifMatch != null && (s == null || (ifMatch >= 0 && ifMatch != current)))
            throw new RestApi.ApiException(412, "precondition_failed", "Record version changed. Current version: " + current + ".");
        ItemStack book = buildBook(table, key, value, current + 1);
        if (s == null) {
            for (Inventory inv : invs) { int free = inv.firstEmpty(); if (free >= 0) { s = new Slot(inv, free); break; } }
        }
        if (s == null) {
            if (invs.size() >= getConfig().getInt("storage.max-barrels-per-table"))
                throw new RestApi.ApiException(409, "table_full", "Table reached storage.max-barrels-per-table.");
            s = new Slot(inventory(addTableBarrel(table, invs.size())), 0);
        }
        s.inventory().setItem(s.index(), book);
        return new RestApi.Record(key, value, current + 1);
    }

    private ItemStack buildBook(String table, String key, String value, long nextVersion) {
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (!meta.setTitle(key)) throw new IllegalArgumentException("Invalid book title.");
        meta.setAuthor(AUTHOR);
        BookLayout.Layout layout = BookLayout.build(table, key, nextVersion, value);
        meta.setPages(layout.pages());
        meta.getPersistentDataContainer().set(dataStartKey, PersistentDataType.INTEGER, layout.dataStart());
        meta.getPersistentDataContainer().set(dataCountKey, PersistentDataType.INTEGER, layout.dataCount());
        meta.getPersistentDataContainer().set(versionKey, PersistentDataType.LONG, nextVersion);
        if (!book.setItemMeta(meta)) throw new IllegalStateException("Could not set book metadata.");
        if (!value.equals(value((BookMeta) book.getItemMeta())))
            throw new IllegalArgumentException("Book metadata cannot preserve this value exactly.");
        return book;
    }

    private void delete(String table, String key, Long ifMatch) {
        Slot s = find(structuredInventories(table), key);
        if (s == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
        long current = version(record(s.inventory().getItem(s.index())));
        if (ifMatch != null && ifMatch >= 0 && ifMatch != current)
            throw new RestApi.ApiException(412, "precondition_failed", "Record version changed. Current version: " + current + ".");
        s.inventory().setItem(s.index(), null);
    }

    private String value(BookMeta meta) {
        var pdc = meta.getPersistentDataContainer();
        Integer start = pdc.get(dataStartKey, PersistentDataType.INTEGER);
        Integer count = pdc.get(dataCountKey, PersistentDataType.INTEGER);
        if (pdc.has(dataStartKey) != (start != null) || pdc.has(dataCountKey) != (count != null)
                || (start == null) != (count == null)) throw new IllegalStateException("Invalid layout metadata.");
        if (start != null && (start < 0 || count < 1 || start > meta.getPageCount() || count > meta.getPageCount() - start))
            throw new IllegalStateException("Invalid data page range.");
        return BookLayout.extract(meta.getPages(), start, count);
    }

    /** Cheap structural check: item kind, title, amount, version and page-range metadata. Never decodes the value. */
    private void validateStructure(ItemStack item, BookMeta meta) {
        if (meta == null) throw new RestApi.ApiException(409, "foreign_item", "Foreign item in table. Nothing was removed.");
        try {
            BookCodec.name(meta.getTitle());
            long version = version(meta);
            int pages = meta.getPageCount();
            if (item.getAmount() != 1 || version < 1 || version == Long.MAX_VALUE || pages < 1 || pages > BookLayout.MAX_BOOK_PAGES)
                throw new IllegalStateException("Invalid book metadata.");
            var pdc = meta.getPersistentDataContainer();
            Integer start = pdc.get(dataStartKey, PersistentDataType.INTEGER), count = pdc.get(dataCountKey, PersistentDataType.INTEGER);
            if (pdc.has(dataStartKey) != (start != null) || pdc.has(dataCountKey) != (count != null) || (start == null) != (count == null)
                    || start != null && (start < 0 || count < 1 || start > pages || count > pages - start))
                throw new IllegalStateException("Invalid layout metadata.");
        } catch (RuntimeException e) {
            throw new RestApi.ApiException(409, "invalid_book", "Invalid record book: " + meta.getTitle());
        }
    }

    /** Full check: structure plus decode and re-encode of the value. Used by /check, migration and index building only. */
    private String validateRecord(ItemStack item, BookMeta meta) {
        validateStructure(item, meta);
        try {
            String value = value(meta);
            BookCodec.encode(value);
            return value;
        } catch (RuntimeException e) {
            throw new RestApi.ApiException(409, "invalid_book", "Invalid record book: " + meta.getTitle());
        }
    }

    /** Fully validated inventories (decodes every value). Only for check, migration and other explicit maintenance. */
    private List<Inventory> validatedInventories(String table) { return scanInventories(table, true); }

    /** Structurally validated inventories. Values are not decoded. */
    private List<Inventory> structuredInventories(String table) { return scanInventories(table, false); }

    private List<Inventory> scanInventories(String table, boolean full) {
        List<Inventory> invs = inventories(table);
        if (invs.isEmpty()) throw new RestApi.ApiException(409, "barrel_missing", "Table has no registered barrels.");
        Set<String> seen = new HashSet<>();
        for (Inventory inv : invs) for (ItemStack item : inv.getContents()) {
            if (item == null || item.getType().isAir()) continue;
            BookMeta meta = record(item);
            if (full) validateRecord(item, meta); else validateStructure(item, meta);
            if (!seen.add(meta.getTitle())) throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key: " + meta.getTitle());
        }
        return invs;
    }

    /** One pass over the table: key to slot. Replaces repeated find() calls. */
    private Map<String, Slot> slotMap(List<Inventory> invs) {
        Map<String, Slot> out = new HashMap<>();
        for (Inventory inv : invs) for (int i = 0; i < inv.getSize(); i++) {
            BookMeta meta = record(inv.getItem(i));
            if (meta != null && out.put(meta.getTitle(), new Slot(inv, i)) != null)
                throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key: " + meta.getTitle());
        }
        return out;
    }

    private Map<String, Object> check() {
        List<Map<String, Object>> issues = new ArrayList<>();
        for (String table : tableNames()) {
            Set<String> seen = new HashSet<>();
            try {
                List<Block> blocks = barrels(table);
                if (blocks.isEmpty()) issues.add(Map.of("table", table, "code", "barrel_missing", "message", "No registered barrels."));
                Set<String> locations = new HashSet<>();
                for (Block block : blocks) {
                    if (!locations.add(id(block))) {
                        issues.add(Map.of("table", table, "code", "duplicate_barrel", "message", id(block)));
                        continue;
                    }
                    if (!(block.getState() instanceof Barrel barrel)) {
                        issues.add(Map.of("table", table, "code", "barrel_missing", "message", id(block)));
                        continue;
                    }
                    for (ItemStack item : barrel.getInventory().getContents()) {
                        if (item == null || item.getType().isAir()) continue;
                        BookMeta meta = record(item);
                        try { validateRecord(item, meta); }
                        catch (RestApi.ApiException e) { issues.add(Map.of("table", table, "code", e.code, "message", e.getMessage())); }
                        if (meta != null && !seen.add(meta.getTitle()))
                            issues.add(Map.of("table", table, "code", "duplicate_key", "message", meta.getTitle()));
                    }
                }
            } catch (RuntimeException e) {
                issues.add(Map.of("table", table, "code", e instanceof RestApi.ApiException a ? a.code : "invalid_table", "message", String.valueOf(e.getMessage())));
            }
        }
        List<Map<String, Object>> detailed = new ArrayList<>();
        for (Map<String, Object> issue : issues) {
            Map<String, Object> detail = new LinkedHashMap<>(issue);
            detail.put("severity", "error"); detailed.add(detail);
        }
        String now = java.time.Instant.now().toString();
        return Map.of("ok", issues.isEmpty(), "tables", tableNames().size(), "issues", detailed,
                "scanned_at", now, "checked_at", now, "note", SCAN_NOTE);
    }

    private Map<String, Object> stats(String table) {
        String scannedAt = java.time.Instant.now().toString();
        if (table == null) {
            List<Map<String, Object>> all = new ArrayList<>();
            Map<String, Object> totals = new LinkedHashMap<>();
            for (String field : List.of("barrels", "records", "slots", "free_slots", "max_records", "pages", "characters")) totals.put(field, 0L);
            for (String name : tableNames()) {
                Map<String, Object> one = stats(name);
                all.add(one);
                for (String field : totals.keySet()) totals.put(field, ((Number) totals.get(field)).longValue() + ((Number) one.get(field)).longValue());
            }
            totals.put("tables", all.size());
            return Map.of("tables", all, "totals", totals, "scanned_at", scannedAt, "note", SCAN_NOTE);
        }
        List<Inventory> invs = structuredInventories(table);
        long records = 0, pages = 0, characters = 0, slots = 0;
        for (Inventory inv : invs) {
            slots += inv.getSize();
            for (ItemStack item : inv.getContents()) {
                BookMeta meta = record(item);
                if (meta != null) { records++; pages += meta.getPageCount(); characters += value(meta).length(); }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table); out.put("barrels", invs.size()); out.put("records", records);
        out.put("slots", slots); out.put("free_slots", slots - records);
        out.put("max_records", (long) Math.max(invs.size(), libraryTable(table) ? Math.min(VoidLibrary.CAPACITY, getConfig().getInt("storage.max-barrels-per-table")) : getConfig().getInt("storage.max-barrels-per-table")) * SLOTS);
        out.put("pages", pages); out.put("characters", characters); out.put("scanned_at", scannedAt); out.put("note", SCAN_NOTE);
        return out;
    }

    /** Read-only allocation probe uses the same grid and per-barrel search window as allocateBarrel. */
    private void probeCapacity(World world, int needed) {
        if (needed == 0) return;
        Location spawn = world.getSpawnLocation();
        int ox = getConfig().getInt("storage.origin.x", spawn.getBlockX() + 64);
        int oy = getConfig().getInt("storage.origin.y", world.getMaxHeight() - 8);
        int oz = getConfig().getInt("storage.origin.z", spawn.getBlockZ() + 64);
        if (oy < world.getMinHeight() || oy >= world.getMaxHeight()) throw new RestApi.ApiException(409, "storage_invalid", "storage.origin.y is outside the table world.");
        int spacing = Math.max(1, getConfig().getInt("storage.spacing")), row = Math.max(1, getConfig().getInt("storage.row-length"));
        int slot = getConfig().getInt("storage.next-slot");
        for (int n = 0; n < needed; n++) {
            boolean found = false;
            for (int attempts = 0; attempts < 4096; attempts++, slot++) {
                Block block = world.getBlockAt(ox + (slot % row) * spacing, oy, oz + (slot / row) * spacing);
                if (block.getType().isAir() && !isProtected(block)) { slot++; found = true; break; }
            }
            if (!found) throw new RestApi.ApiException(409, "storage_full", "Insufficient free air blocks for import.");
        }
    }

    private Map<String, Object> importRecords(String table, LinkedHashMap<String, String> records, boolean apply, boolean overwrite) {
        BookCodec.name(table);
        if (records == null || records.size() > RestApi.MAX_IMPORT_RECORDS) throw new IllegalArgumentException("Invalid import record count.");
        LinkedHashMap<String, String> input = new LinkedHashMap<>(records);
        // Values were validated (encode) by RestApi.parseImport off the server thread. Only cheap key checks here.
        for (var entry : input.entrySet()) { BookCodec.name(entry.getKey()); if (entry.getValue() == null) throw new IllegalArgumentException("Missing value."); }
        List<Inventory> invs = structuredInventories(table);
        Map<String, Slot> existing = slotMap(invs);
        int free = 0;
        for (Inventory inv : invs) for (ItemStack item : inv.getContents()) if (item == null || item.getType().isAir()) free++;
        int inserted = 0, updated = 0, skipped = 0;
        for (String key : input.keySet()) {
            if (!existing.containsKey(key)) inserted++;
            else if (overwrite) updated++;
            else skipped++;
        }
        int newBarrels = Math.max(0, (inserted - free + SLOTS - 1) / SLOTS);
        RestApi.ApiException capacityError = null;
        try {
            if (newBarrels > Math.max(0, getConfig().getInt("storage.max-barrels-per-table") - invs.size()))
                throw new RestApi.ApiException(409, "table_full", "Import exceeds storage.max-barrels-per-table. Nothing was written.");
            probeTableCapacity(table, invs.size(), newBarrels);
        } catch (RestApi.ApiException e) { capacityError = e; }
        if (apply && capacityError != null) throw capacityError;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table); out.put("apply", apply); out.put("overwrite", overwrite);
        out.put("inserted", inserted); out.put("updated", updated); out.put("skipped", skipped);
        out.put("required_slots", inserted); out.put("free_slots", free); out.put("new_barrels", newBarrels); out.put("can_apply", capacityError == null);
        if (capacityError != null) out.put("capacity_error", capacityError.getMessage());
        if (apply) {
            // The job re-evaluates every key when it reaches it, so interleaved writes are never overwritten by stale plans.
            ImportJob job = new ImportJob(UUID.randomUUID().toString().replace("-", "").substring(0, 16), table, input, overwrite);
            jobs.put(job.id, job);
            jobQueue.add(job);
            pruneJobs();
            out.put("job_id", job.id); out.put("state", job.state().name()); out.put("status_url", "/api/v1/jobs/" + job.id);
        }
        out.put("note", "No transaction guarantee. " + SCAN_NOTE);
        return out;
    }

    // ---------- import jobs ----------

    private final Map<String, ImportJob> jobs = new LinkedHashMap<>();
    private final ArrayDeque<ImportJob> jobQueue = new ArrayDeque<>();
    private final Map<String, JobOps> jobOps = new HashMap<>();

    private void pruneJobs() {
        var it = jobs.values().iterator();
        while (jobs.size() > 100 && it.hasNext()) if (it.next().finished()) it.remove();
    }

    private Map<String, Object> job(String id) {
        ImportJob job = jobs.get(id);
        if (job == null) throw new RestApi.ApiException(404, "job_not_found", "Unknown or expired job.");
        return job.snapshot();
    }

    /** Runs every tick: a small batch of the oldest queued import. */
    private void tickJobs() {
        ImportJob job = jobQueue.peekFirst();
        if (job == null) return;
        JobOps ops = jobOps.computeIfAbsent(job.id, k -> new JobOps(job.table));
        job.step(Math.max(1, getConfig().getInt("import.batch-per-tick", 8)), ops);
        if (!job.finished()) return;
        jobQueue.pollFirst();
        jobOps.remove(job.id);
        if (getConfig().getBoolean("import.save-world-after-job", false) && !ops.blocks.isEmpty()) ops.blocks.get(0).getWorld().save();
        getLogger().info("Import job " + job.id + " " + job.state() + ": " + JSON.toJson(job.snapshot()));
    }

    /** Job-local slot map, built once per job and verified before every write. */
    private final class JobOps implements ImportJob.Ops {
        final String table;
        List<Block> blocks = new ArrayList<>();
        Map<String, int[]> slots;
        Deque<int[]> free;
        JobOps(String table) { this.table = table; }
        void load() {
            List<Inventory> invs = structuredInventories(table);
            blocks = barrels(table);
            slots = new HashMap<>(); free = new ArrayDeque<>();
            for (int b = 0; b < invs.size(); b++) for (int i = 0; i < invs.get(b).getSize(); i++) {
                BookMeta meta = record(invs.get(b).getItem(i));
                if (meta != null) slots.put(meta.getTitle(), new int[] {b, i});
                else free.add(new int[] {b, i});
            }
        }
        ItemStack item(int[] p) { return inventory(blocks.get(p[0])).getItem(p[1]); }
        public Long version(String key) {
            if (slots == null) load();
            int[] p = slots.get(key);
            BookMeta meta = p == null ? null : record(item(p));
            if (p != null && (meta == null || !key.equals(meta.getTitle()))) { load(); p = slots.get(key); meta = p == null ? null : record(item(p)); }
            return meta == null ? null : MinecraftDB.this.version(meta);
        }
        public boolean hasFreeSlot() {
            if (slots == null) load();
            while (!free.isEmpty()) {
                ItemStack item = item(free.peekFirst());
                if (item == null || item.getType().isAir()) return true;
                free.pollFirst();
            }
            return false;
        }
        public void allocateBarrel() {
            if (blocks.size() >= getConfig().getInt("storage.max-barrels-per-table"))
                throw new RestApi.ApiException(409, "table_full", "Table reached storage.max-barrels-per-table.");
            Block block = addTableBarrel(table, blocks.size());
            blocks.add(block);
            for (int i = 0; i < SLOTS; i++) free.add(new int[] {blocks.size() - 1, i});
        }
        public void write(String key, String value, long nextVersion) {
            ItemStack book = buildBook(table, key, value, nextVersion);
            int[] p = slots.get(key);
            if (p == null) p = free.pollFirst();
            if (p == null) throw new IllegalStateException("No free slot.");
            inventory(blocks.get(p[0])).setItem(p[1], book);
            slots.put(key, p);
        }
    }

    private Inventory inventory(Block block) {
        if (!(block.getState(false) instanceof Barrel barrel))
            throw new RestApi.ApiException(409, "barrel_missing", "A table barrel is missing at " + block.getX() + " " + block.getY() + " " + block.getZ() + ".");
        return barrel.getInventory();
    }

    /** Places and registers one more barrel for a table. */
    private Block addTableBarrel(String table, int index) {
        Block block = allocateTableBarrel(table, index);
        List<String> locations = new ArrayList<>(getConfig().getStringList("tables." + table + ".barrels"));
        locations.add(block.getX() + "," + block.getY() + "," + block.getZ());
        getConfig().set("tables." + table + ".barrels", locations);
        protectedBlocks.add(id(block));
        saveConfig();
        return block;
    }

    private boolean libraryTable(String table) {
        return library.owns(barrels(table).get(0).getWorld());
    }

    private Block allocateTableBarrel(String table, int index) {
        return libraryTable(table) ? library.allocate(table, index) : allocateBarrel(barrels(table).get(0).getWorld());
    }

    private void probeTableCapacity(String table, int first, int count) {
        if (libraryTable(table)) library.probe(table, first, count);
        else probeCapacity(barrels(table).get(0).getWorld(), count);
    }

    /** Runs entirely on the server thread, as do REST writes. Original inventories are never changed. */
    private String migrateLibrary(boolean apply) throws java.io.IOException {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Migration requires the server thread.");
        Map<String, List<ItemStack[]>> snapshots = new LinkedHashMap<>();
        Set<String> sources = new HashSet<>();
        int count = 0;
        for (String table : tableNames()) {
            List<Inventory> inventories = validatedInventories(table);
            for (Block block : barrels(table)) if (!sources.add(id(block)))
                throw new IllegalStateException("A barrel belongs to multiple tables. Migration refused.");
            if (libraryTable(table) && library.onLayout(table, barrels(table))) continue;
            if (inventories.size() > VoidLibrary.CAPACITY)
                throw new IllegalStateException("Table " + table + " exceeds the 64-barrel library limit.");
            List<ItemStack[]> copies = new ArrayList<>();
            for (Inventory inventory : inventories) {
                ItemStack[] copy = new ItemStack[inventory.getSize()];
                for (int i = 0; i < copy.length; i++) copy[i] = inventory.getItem(i) == null ? null : inventory.getItem(i).clone();
                copies.add(copy);
            }
            snapshots.put(table, copies);
            count += copies.size();
        }
        if (!apply) return "Preview: " + snapshots.size() + " tables, " + count + " barrels. All source books validated. Limit 64 barrels/table. No writes. Target availability rechecked by apply.";
        String before = getConfig().saveToString();
        java.nio.file.Path config = getDataFolder().toPath().resolve("config.yml");
        String stamp = java.time.Instant.now().toString().replace(':', '-').replace('.', '-') + "-" + UUID.randomUUID();
        java.nio.file.Path backup = config.resolveSibling("config.library-backup-" + stamp + ".yml");
        java.nio.file.Files.copy(config, backup, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
        List<Block> targets = new ArrayList<>();
        Map<String, List<String>> locations = new LinkedHashMap<>();
        library.beginBuild();
        try {
            for (String table : snapshots.keySet()) library.room(table, true);
            for (var entry : snapshots.entrySet()) library.probe(entry.getKey(), 0, entry.getValue().size());
            for (var entry : snapshots.entrySet()) {
                List<String> positions = new ArrayList<>();
                for (int i = 0; i < entry.getValue().size(); i++) {
                    Block target = library.allocate(entry.getKey(), i);
                    targets.add(target);
                    Inventory inventory = ((Barrel) target.getState()).getInventory();
                    ItemStack[] snapshot = entry.getValue().get(i);
                    for (int slot = 0; slot < snapshot.length; slot++) inventory.setItem(slot, snapshot[slot] == null ? null : snapshot[slot].clone());
                    for (int slot = 0; slot < snapshot.length; slot++) {
                        ItemStack actual = inventory.getItem(slot), expected = snapshot[slot];
                        if (!Objects.equals(expected, actual)) throw new IllegalStateException("Exact ItemStack verification failed.");
                        if (expected != null && !expected.getType().isAir()) {
                            BookMeta a = record(actual), b = record(expected);
                            validateRecord(actual, a);
                            if (version(a) != version(b) || !value(a).equals(value(b))) throw new IllegalStateException("Record verification failed.");
                        }
                    }
                    positions.add(target.getX() + "," + target.getY() + "," + target.getZ());
                }
                locations.put(entry.getKey(), positions);
            }
            // Persist copies before publishing their registry. This is not a crash-atomic filesystem transaction.
            library.world().save();
            List<String> retired = new ArrayList<>(getConfig().getStringList("library.retired-barrels"));
            for (String table : snapshots.keySet()) {
                for (Block block : barrels(table)) if (!retired.contains(id(block))) retired.add(id(block));
                String history = "library.migrations." + stamp + ".tables." + table;
                getConfig().set(history + ".world", getConfig().getString("tables." + table + ".world"));
                getConfig().set(history + ".barrels", getConfig().getStringList("tables." + table + ".barrels"));
                getConfig().set("tables." + table + ".world", library.world().getUID().toString());
                getConfig().set("tables." + table + ".barrels", locations.get(table));
            }
            getConfig().set("library.retired-barrels", retired);
            getConfig().set("library.enabled", true);
            saveConfigAtomically(config);
            library.finishBuild();
            rebuildProtection();
            return "Migrated " + snapshots.size() + " tables / " + count + " barrels. Exact items, values and versions verified. Library enabled. Original barrels retained read-only. Backup: " + backup.getFileName();
        } catch (Exception failure) {
            for (Block block : targets) { if (block.getState() instanceof Barrel barrel) barrel.getInventory().clear(); block.setType(Material.AIR, false); }
            library.rollbackBuild();
            try {
                getConfig().loadFromString(before);
                java.nio.file.Files.copy(backup, config, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception rollback) { failure.addSuppressed(rollback); getLogger().severe("Config rollback failed. Restore " + backup); }
            rebuildProtection();
            throw new IllegalStateException("Migration failed. Original barrels untouched. " + failure.getMessage(), failure);
        }
    }

    /** Removes the pre-0.6 row layout. Refuses while any active table still has a barrel there. */
    private String clearOldLibrary(boolean apply) throws java.io.IOException {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Cleanup requires the server thread.");
        World world = Bukkit.getWorld(VoidLibrary.WORLD);
        if (world == null) return "No library world loaded.";
        int maxRoom = 0;
        var rooms = getConfig().getConfigurationSection("library.table-rooms");
        if (rooms != null) for (String t : rooms.getKeys(false)) maxRoom = Math.max(maxRoom, rooms.getInt(t));
        int[] b = VoidLibrary.legacyBounds(maxRoom);
        for (String table : tableNames()) for (Block block : barrels(table))
            if (block.getWorld().equals(world) && block.getX() >= b[0] && block.getX() <= b[1] && block.getZ() >= b[2] && block.getZ() <= b[3] && block.getY() >= b[4] && block.getY() <= b[5])
                throw new IllegalStateException("Table " + table + " still uses the old layout. Run /mcdb migrate-library apply first.");
        Set<String> retired = new LinkedHashSet<>(getConfig().getStringList("library.retired-barrels"));
        List<Block> blocks = new ArrayList<>();
        Set<String> cleared = new HashSet<>();
        for (int x = b[0]; x <= b[1]; x++) for (int z = b[2]; z <= b[3]; z++) for (int y = b[4]; y <= b[5]; y++) {
            Block block = world.getBlockAt(x, y, z);
            if (block.getType().isAir()) continue;
            if (block.getState() instanceof org.bukkit.block.Container) {
                if (block.getType() != Material.BARREL || !retired.contains(id(block)))
                    throw new IllegalStateException("Unknown container at " + x + " " + y + " " + z + ". Nothing removed.");
                cleared.add(id(block));
            }
            blocks.add(block);
        }
        if (!apply) return "Preview: " + blocks.size() + " old library blocks, " + cleared.size() + " retired barrels (copies already verified in the new layout). No writes.";
        for (Block block : blocks) {
            if (block.getState() instanceof Barrel barrel) barrel.getInventory().clear();
            block.setType(Material.AIR, false);
        }
        retired.removeAll(cleared);
        getConfig().set("library.retired-barrels", new ArrayList<>(retired));
        saveConfig();
        rebuildProtection();
        return "Removed " + blocks.size() + " old library blocks including " + cleared.size() + " retired barrels.";
    }

    private void saveConfigAtomically(java.nio.file.Path config) throws java.io.IOException {
        java.nio.file.Path temporary = java.nio.file.Files.createTempFile(getDataFolder().toPath(), "library-config-", ".tmp");
        try {
            java.nio.file.Files.copy(config, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
            java.nio.file.Files.writeString(temporary, getConfig().saveToString(), java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.move(temporary, config, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally { java.nio.file.Files.deleteIfExists(temporary); }
    }

    // ---------- REST bridge ----------

    private Object dispatch(java.util.concurrent.Callable<Object> operation) throws Exception {
        if (stopping || !isEnabled()) throw new RestApi.ApiException(503, "unavailable", "Plugin is stopping.");
        java.util.concurrent.Future<Object> future = Bukkit.getScheduler().callSyncMethod(this, operation);
        try { return future.get(5, java.util.concurrent.TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        } catch (java.util.concurrent.TimeoutException | InterruptedException e) {
            future.cancel(false);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw e;
        }
    }

    private RestApi.Database database() {
        return new RestApi.Database() {
            public Map<String, Object> stats(String table) { return MinecraftDB.this.stats(table); }
            public Map<String, Object> check() { return MinecraftDB.this.check(); }
            public Map<String, Object> importRecords(String table, LinkedHashMap<String, String> records, boolean apply, boolean overwrite) {
                return MinecraftDB.this.importRecords(table, records, apply, overwrite);
            }
            public Map<String, Object> job(String id) { return MinecraftDB.this.job(id); }
            public List<String> tables() { return tableNames(); }
            public int createTable(String table) { MinecraftDB.this.createTable(table); return 1; }
            public List<String> keys(String table) { return MinecraftDB.this.keys(table); }
            public List<RestApi.Record> records(String table) {
                List<RestApi.Record> out = new ArrayList<>();
                for (Inventory inv : structuredInventories(table)) for (ItemStack item : inv.getContents()) {
                    BookMeta meta = record(item);
                    if (meta != null) out.add(new RestApi.Record(meta.getTitle(), value(meta), version(meta)));
                }
                out.sort(Comparator.comparing(RestApi.Record::key));
                return out;
            }
            public RestApi.Record get(String table, String key) { return MinecraftDB.this.get(table, key); }
            public RestApi.Record put(String table, String key, String value, Long ifMatch, boolean ifNoneMatch) { return MinecraftDB.this.put(table, key, value, ifMatch, ifNoneMatch); }
            public void delete(String table, String key, Long ifMatch) { MinecraftDB.this.delete(table, key, ifMatch); }
        };
    }

    // ---------- protection ----------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPiston(org.bukkit.event.block.BlockPistonExtendEvent e) { if (e.getBlocks().stream().anyMatch(this::isProtected)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPiston(org.bukkit.event.block.BlockPistonRetractEvent e) { if (e.getBlocks().stream().anyMatch(this::isProtected)) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityChange(org.bukkit.event.entity.EntityChangeBlockEvent e) { if (isProtected(e.getBlock())) e.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (isProtected(e.getBlock())) { e.setCancelled(true); e.getPlayer().sendMessage("MinecraftDB: this barrel is a database. Please do not DROP TABLE with a pickaxe."); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) { e.blockList().removeIf(this::isProtected); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) { e.blockList().removeIf(this::isProtected); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) { if (isProtected(e.getBlock())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) { if (isProtected(e.getSource()) || isProtected(e.getDestination())) e.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (isProtected(e.getInventory()) && !e.getPlayer().hasPermission("minecraftdb.admin")) {
            e.setCancelled(true); e.getPlayer().sendMessage("MinecraftDB: access denied.");
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!isProtected(top)) return;
        e.setCancelled(true);
        // Right-click a record book inside a database barrel: read it, never take it.
        if (e.isRightClick() && e.getClickedInventory() == top && e.getWhoClicked() instanceof Player p) {
            ItemStack item = top.getItem(e.getSlot());
            if (record(item) != null) {
                ItemStack copy = item.clone();
                Bukkit.getScheduler().runTask(this, () -> { p.closeInventory(); p.openBook(copy); });
            }
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent e) {
        if (isProtected(e.getView().getTopInventory())) e.setCancelled(true);
    }

    // ---------- commands ----------

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("minecraftdb.admin")) { sender.sendMessage("No permission."); return true; }
        if (args.length == 0) { help(sender); return true; }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "library" -> {
                    if (args.length >= 2 && args[1].equalsIgnoreCase("clear-old")) {
                        if (args.length > 3 || (args.length == 3 && !args[2].equalsIgnoreCase("apply"))) throw new IllegalArgumentException("Usage: /mcdb library clear-old [apply]");
                        sender.sendMessage(clearOldLibrary(args.length == 3));
                        return true;
                    }
                    if (args.length == 2 && args[1].equalsIgnoreCase("rebuild")) {
                        sender.sendMessage("Library decoration rebuilt for " + library.rebuild() + " room(s). Barrels untouched.");
                        return true;
                    }
                    exact(args, 1);
                    Location spawn = library.spawn();
                    if (sender instanceof Player p) p.teleport(spawn);
                    sender.sendMessage("Library ready: " + spawn.getWorld().getName() + " " + spawn.getBlockX() + " " + spawn.getBlockY() + " " + spawn.getBlockZ());
                }
                case "migrate-library" -> {
                    if (args.length > 2 || (args.length == 2 && !args[1].equalsIgnoreCase("preview") && !args[1].equalsIgnoreCase("apply")))
                        throw new IllegalArgumentException("Usage: /mcdb migrate-library [preview|apply]");
                    sender.sendMessage(migrateLibrary(args.length == 2 && args[1].equalsIgnoreCase("apply")));
                }
                case "check" -> { exact(args, 1); sender.sendMessage(JSON.toJson(check())); }
                case "stats" -> {
                    if (args.length > 2) throw new IllegalArgumentException("Usage: /mcdb stats [table]");
                    sender.sendMessage(JSON.toJson(stats(args.length == 2 ? BookCodec.name(args[1]) : null)));
                }
                case "export" -> {
                    exact(args, 3);
                    String table = BookCodec.name(args[1]);
                    List<RestApi.Record> records = database().records(table);
                    java.nio.file.Path file = exportPath(args[2]);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("format", "minecraftdb-export"); body.put("version", 1); body.put("table", table);
                    body.put("exported_at", java.time.Instant.now().toString()); body.put("count", records.size()); body.put("records", records);
                    java.nio.file.Files.writeString(file, JSON.toJson(body), java.nio.charset.StandardCharsets.UTF_8,
                            java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
                    sender.sendMessage("Exported " + records.size() + " records to exports/" + args[2] + ". " + SCAN_NOTE);
                }
                case "import" -> {
                    if (args.length < 3 || args.length > 5) throw new IllegalArgumentException("Usage: /mcdb import <table> <filename> [apply] [overwrite]");
                    String table = BookCodec.name(args[1]);
                    boolean apply = false, overwrite = false;
                    for (int i = 3; i < args.length; i++) {
                        if (args[i].equalsIgnoreCase("apply") && !apply) apply = true;
                        else if (args[i].equalsIgnoreCase("overwrite") && !overwrite) overwrite = true;
                        else throw new IllegalArgumentException("Only unique apply and overwrite flags are allowed.");
                    }
                    java.nio.file.Path file = exportPath(args[2]);
                    if (!java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        throw new IllegalArgumentException("Import must be a regular file in exports.");
                    byte[] bytes;
                    try (var stream = java.nio.file.Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        bytes = stream.readNBytes(RestApi.MAX_IMPORT_BODY + 1);
                    }
                    if (bytes.length > RestApi.MAX_IMPORT_BODY) throw new IllegalArgumentException("Import file exceeds 16 MiB.");
                    sender.sendMessage((apply ? "Apply: " : "Preview (no writes): ") + JSON.toJson(importRecords(table, RestApi.parseImport(bytes), apply, overwrite)));
                }
                case "create" -> {
                    exact(args, 2);
                    String t = BookCodec.name(args[1]);
                    createTable(t);
                    Block b = barrels(t).get(0);
                    sender.sendMessage("Created table " + t + ". Barrel placed at " + b.getX() + " " + b.getY() + " " + b.getZ() + ".");
                }
                case "adopt" -> {
                    exact(args, 2);
                    if (!(sender instanceof Player p)) throw new IllegalArgumentException("Run adopt in-game while looking at an empty barrel.");
                    adopt(p, BookCodec.name(args[1]));
                    sender.sendMessage("Adopted barrel as table " + args[1] + ".");
                }
                case "drop" -> {
                    exact(args, 2);
                    String t = BookCodec.name(args[1]);
                    for (Inventory inv : inventories(t)) if (!inv.isEmpty())
                        throw new IllegalArgumentException("Table inventory is not empty. No items were removed.");
                    for (Block b : barrels(t)) { protectedBlocks.remove(id(b)); b.setType(Material.AIR); }
                    getConfig().set("tables." + t, null);
                    saveConfig();
                    sender.sendMessage("Dropped empty table " + t + " and removed its barrels.");
                }
                case "job" -> { exact(args, 2); sender.sendMessage(JSON.toJson(job(args[1]))); }
                case "tables" -> { exact(args, 1); sender.sendMessage("Tables: " + tableNames()); }
                case "where" -> {
                    exact(args, 2);
                    StringBuilder sb = new StringBuilder("Barrels of " + args[1] + ":");
                    for (Block b : barrels(BookCodec.name(args[1]))) sb.append("\n ").append(b.getWorld().getName()).append(" ").append(b.getX()).append(" ").append(b.getY()).append(" ").append(b.getZ());
                    sender.sendMessage(sb.toString());
                }
                case "put" -> {
                    if (args.length < 4) throw new IllegalArgumentException("Usage: /mcdb put <table> <key> <text>");
                    RestApi.Record r = put(BookCodec.name(args[1]), BookCodec.name(args[2]), String.join(" ", Arrays.copyOfRange(args, 3, args.length)), null, false);
                    sender.sendMessage("Saved " + args[1] + "/" + r.key() + " (version " + r.version() + ")");
                }
                case "get" -> { exact(args, 3); sender.sendMessage(get(BookCodec.name(args[1]), BookCodec.name(args[2])).value()); }
                case "list" -> {
                    exact(args, 2);
                    String t = BookCodec.name(args[1]);
                    List<String> k = keys(t);
                    sender.sendMessage("Records (" + k.size() + "/" + barrels(t).size() * SLOTS + "): " + k);
                }
                case "delete" -> { exact(args, 3); delete(BookCodec.name(args[1]), BookCodec.name(args[2]), null); sender.sendMessage("Deleted " + args[1] + "/" + args[2]); }
                default -> help(sender);
            }
        } catch (java.io.IOException e) {
            sender.sendMessage("MinecraftDB: File operation failed (existing exports are never overwritten): " + e.getMessage());
        } catch (IllegalArgumentException | IllegalStateException | RestApi.ApiException e) {
            sender.sendMessage("MinecraftDB: " + e.getMessage());
        }
        return true;
    }

    private java.nio.file.Path exportPath(String filename) throws java.io.IOException {
        if (filename == null || !filename.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,119}") || filename.contains("..")
                || filename.endsWith(".") || filename.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?"))
            throw new IllegalArgumentException("Use a plain filename only, without paths or traversal.");
        java.nio.file.Path root = getDataFolder().toPath().toAbsolutePath().normalize();
        java.nio.file.Path directory = root.resolve("exports");
        if (java.nio.file.Files.isSymbolicLink(directory)) throw new IllegalArgumentException("Exports directory cannot be a symbolic link.");
        java.nio.file.Files.createDirectories(directory);
        if (!directory.toRealPath().getParent().equals(root.toRealPath()))
            throw new IllegalArgumentException("Exports directory must remain inside the plugin directory.");
        java.nio.file.Path file = directory.resolve(filename);
        if (java.nio.file.Files.isSymbolicLink(file)) throw new IllegalArgumentException("Symbolic links are not allowed.");
        return file;
    }

    private static void exact(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("Wrong argument count. See /mcdb help.");
    }

    private static void help(CommandSender sender) {
        sender.sendMessage("MinecraftDB\n/mcdb library\n/mcdb library rebuild (refresh decoration, barrels untouched)\n/mcdb library clear-old [apply] (remove the retired row layout after migration)\n/mcdb migrate-library [preview|apply]\n/mcdb create <table> (barrel is placed automatically)\n/mcdb adopt <table> (use the empty barrel you look at)\n/mcdb tables\n/mcdb where <table>\n/mcdb put <table> <key> <text>\n/mcdb get <table> <key>\n/mcdb list <table>\n/mcdb delete <table> <key>\n/mcdb drop <table> (empty tables only)\n/mcdb check\n/mcdb stats [table]\n/mcdb export <table> <filename>\n/mcdb import <table> <filename> [apply] [overwrite] (preview by default, apply runs as a background job)\n/mcdb job <id>");
    }
}
