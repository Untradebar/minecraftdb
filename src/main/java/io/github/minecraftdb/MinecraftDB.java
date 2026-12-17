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
    private NamespacedKey versionKey, dataStartKey, dataCountKey, etagKey;
    private static final String SCAN_NOTE = "Scan is not a world-save guarantee";
    private static final com.google.gson.Gson JSON = new com.google.gson.GsonBuilder().disableHtmlEscaping().create();
    private final Set<String> protectedBlocks = new HashSet<>();
    private RestApi rest;
    private MySqlServer mysql;
    private final Map<String, MySqlServer> remote = new HashMap<>();
    private java.nio.file.Path profiles() { return getDataFolder().toPath().resolve("remote"); }

    private void startProfile(java.nio.file.Path dir) {
        String app = dir.getFileName().toString();
        if (stopping || remote.containsKey(app) || !java.nio.file.Files.isRegularFile(dir.resolve("enabled"))) return;
        try {
            RemoteAccess.directory(profiles(), app);
            MySqlServer listener = new RemoteAccess(dir, mysqlStore()).open(getLogger());
            listener.start(); remote.put(app, listener);
            getLogger().info("MySQL TLS: " + app + " on port " + listener.port() + ". Private settings: remote/" + app + "/connection.properties");
        } catch (Exception ex) { getLogger().severe("Cannot start MySQL profile " + app + ": " + ex.getClass().getSimpleName()); }
    }

    private void remoteCommand(CommandSender sender, String[] args) throws java.io.IOException {
        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) throw new IllegalArgumentException("Server console only");
        if (args.length < 3) throw new IllegalArgumentException("mcdb remote create <app> <public-host> <port> <client-ip> | enable/disable <app>");
        var dir = RemoteAccess.directory(profiles(), args[2]);
        var marker = dir.resolve("enabled");
        switch (args[1]) {
            case "create" -> {
                exact(args, 6);
                int port = Integer.parseInt(args[4]);
                if (java.nio.file.Files.exists(dir)) throw new IllegalArgumentException("Profile already exists");
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    try {
                        RemoteAccess.setup(dir, args[3], port, args[5]);
                        Bukkit.getScheduler().runTask(this, () -> startProfile(dir));
                    } catch (Exception e) { getLogger().severe("Remote setup failed: " + e.getClass().getSimpleName()); }
                });
                sender.sendMessage("Generating private connection settings. Wait for the TLS listener confirmation.");
            }
            case "enable" -> {
                if (!java.nio.file.Files.exists(marker)) java.nio.file.Files.createFile(marker);
                startProfile(dir);
            }
            case "disable" -> {
                java.nio.file.Files.deleteIfExists(marker);
                MySqlServer listener = remote.remove(args[2]);
                if (listener != null) listener.close();
                sender.sendMessage("Remote profile disabled");
            }
            default -> throw new IllegalArgumentException("Use create, enable or disable");
        }
    }
    private VoidLibrary library;

    @Override public org.bukkit.generator.ChunkGenerator getDefaultWorldGenerator(String worldName, String id) {
        return VoidLibrary.WORLD.equals(worldName) ? VoidLibrary.generator() : null;
    }
    private volatile boolean stopping;
    /** Read once on enable: the HTTP threads must not touch the Bukkit config. */
    private volatile int timeoutSeconds = 20;

    @Override public void onEnable() {
        versionKey = new NamespacedKey(this, "version");
        dataStartKey = new NamespacedKey(this, "data_start");
        dataCountKey = new NamespacedKey(this, "data_count");
        etagKey = new NamespacedKey(this, "etag");
        library = new VoidLibrary(this);
        getConfig().addDefault("library.enabled", false);
        getConfig().addDefault("tables", new LinkedHashMap<String, Object>());
        getConfig().addDefault("rest.enabled", false);
        getConfig().addDefault("rest.host", "127.0.0.1");
        getConfig().addDefault("rest.port", 8765);
        getConfig().addDefault("rest.api-key", "");
        getConfig().addDefault("rest.timeout-seconds", 20);
        getConfig().addDefault("mysql.enabled", false);
        getConfig().addDefault("mysql.host", "127.0.0.1");
        getConfig().addDefault("mysql.port", 13316);
        getConfig().addDefault("mysql.tables", List.of("wp_posts", "wp_postmeta", "wp_users", "wp_usermeta",
                "wp_options", "wp_comments", "wp_commentmeta", "wp_links", "wp_terms", "wp_termmeta",
                "wp_term_taxonomy", "wp_term_relationships"));
        getConfig().addDefault("mysql.database", "minecraft");
        getConfig().addDefault("mysql.user", "minecraft");
        getConfig().addDefault("mysql.password", "");
        getConfig().addDefault("mysql.log-queries", false);
        getConfig().addDefault("storage.world", Bukkit.getWorlds().isEmpty() ? "world" : Bukkit.getWorlds().get(0).getName());
        getConfig().addDefault("storage.next-slot", 0);
        getConfig().addDefault("storage.spacing", 2);
        getConfig().addDefault("storage.row-length", 16);
        getConfig().addDefault("storage.max-barrels-per-table", 64);
        getConfig().addDefault("import.batch-per-tick", 8);
        getConfig().addDefault("import.save-world-after-job", false);
        getConfig().addDefault("index.value-cache-chars", 16_000_000);
        getConfig().options().copyDefaults(true);
        if (getConfig().getString("rest.api-key", "").isBlank()) {
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            getConfig().set("rest.api-key", Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        }
        if (getConfig().getString("mysql.password", "").isBlank()) {
            byte[] secret = new byte[18];
            new java.security.SecureRandom().nextBytes(secret);
            getConfig().set("mysql.password", Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        }
        migrateLegacyTables();
        cache = new ValueCache(getConfig().getLong("index.value-cache-chars"));
        timeoutSeconds = Math.max(1, Math.min(300, getConfig().getInt("rest.timeout-seconds", 20)));
        saveConfig();
        try { java.nio.file.Files.setPosixFilePermissions(new java.io.File(getDataFolder(), "config.yml").toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (java.io.IOException | UnsupportedOperationException e) { getLogger().warning("Protect config.yml: it contains REST and MySQL credentials."); }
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
        if (getConfig().getBoolean("mysql.enabled")) {
            try {
                MyEngine engine = new MyEngine(MyEngine.scoped(mysqlStore(), getConfig().getStringList("mysql.tables")), BookCodec.name(getConfig().getString("mysql.database")));
                mysql = new MySqlServer(getConfig().getString("mysql.host"), getConfig().getInt("mysql.port"), getConfig().getString("mysql.user"),
                        getConfig().getString("mysql.password"), engine, getLogger(), getConfig().getBoolean("mysql.log-queries"));
                mysql.start();
                getLogger().info("MySQL protocol listening on " + getConfig().getString("mysql.host") + ":" + mysql.port() + " (database '" + engine.database + "')");
            } catch (Exception e) {
                getLogger().severe("MySQL protocol could not start: " + e.getClass().getSimpleName());
            }
        }
        if (java.nio.file.Files.isDirectory(profiles())) {
            try (var dirs = java.nio.file.Files.list(profiles())) { dirs.forEach(this::startProfile); }
            catch (java.io.IOException e) { getLogger().warning("Could not list remote profiles"); }
        }
        getLogger().info("MinecraftDB enabled with " + protectedBlocks.size() + " protected barrel(s). Use /mcdb help.");
    }

    @Override public void onDisable() {
        stopping = true;
        if (rest != null) rest.close();
        if (mysql != null) mysql.close();
        remote.values().forEach(MySqlServer::close); remote.clear();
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
        invalidateAll(); // barrel registry changed: every index refers to the old layout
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
        epoch.incrementAndGet();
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

    // ---------- per-table index (P0-4) ----------

    /** Index plus the barrel blocks it refers to. Server thread only. */
    private record Loaded(TableIndex idx, List<Block> blocks) {}
    private record Failure(RuntimeException error, long at) {}
    /** Thrown when a slot no longer matches the index. The operation is retried once on a fresh index. */
    private static final class StaleIndex extends RuntimeException { StaleIndex() { super("stale index", null, false, false); } }
    private final Map<String, Loaded> indexes = new HashMap<>();
    private final Map<String, Failure> indexFailures = new HashMap<>();
    private ValueCache cache = new ValueCache(16_000_000);

    private Loaded loaded(String table) {
        Loaded l = indexes.get(table);
        if (l != null) return l;
        Failure f = indexFailures.get(table);
        // A broken table is not rescanned on every request. Writes, events and /mcdb reload-index clear this.
        if (f != null && System.currentTimeMillis() - f.at() < 10_000) throw f.error();
        try {
            l = buildIndex(table);
        } catch (RuntimeException e) {
            if (!(e instanceof RestApi.ApiException a && a.status == 404)) indexFailures.put(table, new Failure(e, System.currentTimeMillis()));
            throw e;
        }
        indexes.put(table, l);
        indexFailures.remove(table);
        return l;
    }

    /** Full validation happens here, once per index build: every value is decoded and re-encoded. */
    private Loaded buildIndex(String table) {
        List<Block> blocks = barrels(table);
        List<Inventory> invs = inventories(table);
        if (invs.isEmpty()) throw new RestApi.ApiException(409, "barrel_missing", "Table has no registered barrels.");
        TableIndex idx = new TableIndex(SLOTS);
        cache.dropTable(table);
        for (int b = 0; b < invs.size(); b++) {
            idx.addBarrel();
            Inventory inv = invs.get(b);
            for (int i = 0; i < inv.getSize(); i++) {
                ItemStack item = inv.getItem(i);
                if (item == null || item.getType().isAir()) continue;
                BookMeta meta = record(item);
                String value = validateRecord(item, meta);
                if (idx.get(meta.getTitle()) != null) throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key: " + meta.getTitle());
                idx.put(meta.getTitle(), new TableIndex.Entry(b, i, version(meta), etag(meta), meta.getPageCount(), value.length()));
                cache.put(table, meta.getTitle(), value);
            }
        }
        return new Loaded(idx, new ArrayList<>(blocks));
    }

    private void invalidate(String table) { indexes.remove(table); indexFailures.remove(table); cache.dropTable(table); touch(table); }
    private void invalidateAll() { indexes.clear(); indexFailures.clear(); cache.clear(); epoch.incrementAndGet(); }

    // ---------- change stamps for the MySQL snapshot cache ----------
    /** Bumped on every change of a table; lets the MySQL layer reuse a row snapshot without a world-thread round trip. */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> stamps = new java.util.concurrent.ConcurrentHashMap<>();
    /** Bumped when the table set or the barrel layout changes. */
    private final java.util.concurrent.atomic.AtomicLong epoch = new java.util.concurrent.atomic.AtomicLong();
    private void touch(String table) { stamps.merge(table, 1L, Long::sum); }

    /** Runs op on the index; a stale slot invalidates the index and retries once. */
    private <T> T indexed(String table, java.util.function.Function<Loaded, T> op) {
        try { return op.apply(loaded(table)); }
        catch (StaleIndex stale) { invalidate(table); }
        try { return op.apply(loaded(table)); }
        catch (StaleIndex stale) { invalidate(table); throw new RestApi.ApiException(409, "index_conflict", "Table changed during the request. Retry."); }
    }

    /** The book at the indexed slot, or null when the world no longer matches the index. */
    private BookMeta readSlot(Loaded l, TableIndex.Entry e, String key) {
        BookMeta meta = record(inventory(l.blocks().get(e.barrel())).getItem(e.slot()));
        return meta != null && key.equals(meta.getTitle()) && version(meta) == e.version() ? meta : null;
    }

    private String cachedValue(String table, Loaded l, TableIndex.Entry e, String key) {
        String value = cache.get(table, key);
        if (value != null) return value;
        BookMeta meta = readSlot(l, e, key);
        if (meta == null) throw new StaleIndex();
        value = value(meta);
        cache.put(table, key, value);
        return value;
    }

    private String etag(BookMeta meta) {
        String stored = meta.getPersistentDataContainer().get(etagKey, PersistentDataType.STRING);
        return stored != null ? stored : String.valueOf(version(meta)); // books written before 0.7
    }

    /** Random per write, so delete and re-create never reuses an ETag (no ABA). */
    private static String newEtag() {
        long n;
        do n = SECURE.nextLong(); while (n == 0);
        return "e" + Long.toHexString(n);
    }
    private static final java.security.SecureRandom SECURE = new java.security.SecureRandom();

    private static void requireEtag(String ifMatch, TableIndex.Entry e) {
        if (ifMatch != null && (e == null || (!ifMatch.equals("*") && !ifMatch.equals(e.etag()))))
            throw new RestApi.ApiException(412, "precondition_failed", e == null ? "Record does not exist." : "Record changed. Current ETag: \"" + e.etag() + "\".");
    }

    private RestApi.Record get(String table, String key) {
        return indexed(table, l -> {
            TableIndex.Entry e = l.idx().get(key);
            if (e == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
            if (readSlot(l, e, key) == null) throw new StaleIndex();
            return new RestApi.Record(key, cachedValue(table, l, e, key), e.version(), e.etag());
        });
    }

    private List<String> keys(String table) { return indexed(table, l -> l.idx().keys()); }

    /** Values for the given keys in request order; keys deleted meanwhile are skipped. */
    private List<RestApi.Record> records(String table, List<String> keys) {
        return indexed(table, l -> {
            List<RestApi.Record> out = new ArrayList<>(keys.size());
            for (String key : keys) {
                TableIndex.Entry e = l.idx().get(key);
                if (e != null) out.add(new RestApi.Record(key, cachedValue(table, l, e, key), e.version(), e.etag()));
            }
            return out;
        });
    }

    /** A verified free slot, placing a new barrel when the table is full. */
    private int[] freeSlot(String table, Loaded l) {
        int[] target = l.idx().firstFree();
        if (target != null) {
            ItemStack there = inventory(l.blocks().get(target[0])).getItem(target[1]);
            if (there != null && !there.getType().isAir()) throw new StaleIndex();
            return target;
        }
        if (l.idx().barrels() >= getConfig().getInt("storage.max-barrels-per-table"))
            throw new RestApi.ApiException(409, "table_full", "Table reached storage.max-barrels-per-table.");
        l.blocks().add(addTableBarrel(table, l.idx().barrels()));
        l.idx().addBarrel();
        return new int[] {l.idx().barrels() - 1, 0};
    }

    /** Writes one book and updates index and cache. existing must already be verified against the world. */
    private RestApi.Record writeRecord(String table, Loaded l, String key, String value, TableIndex.Entry existing, long nextVersion) {
        Built built = buildBook(table, key, value, nextVersion);
        int[] target = existing != null ? new int[] {existing.barrel(), existing.slot()} : freeSlot(table, l);
        inventory(l.blocks().get(target[0])).setItem(target[1], built.item());
        touch(table);
        l.idx().put(key, new TableIndex.Entry(target[0], target[1], nextVersion, built.etag(), built.pages(), value.length()));
        cache.put(table, key, value);
        return new RestApi.Record(key, value, nextVersion, built.etag());
    }

    /** ifMatch: null = unconditional, "*" = must exist, otherwise the current opaque ETag. */
    private RestApi.Record put(String table, String key, String value, String ifMatch, boolean ifNoneMatch) {
        BookCodec.name(key);
        BookCodec.encode(value);
        return indexed(table, l -> {
            TableIndex.Entry e = l.idx().get(key);
            if (e != null && readSlot(l, e, key) == null) throw new StaleIndex();
            if (ifNoneMatch && e != null) throw new RestApi.ApiException(412, "precondition_failed", "Record already exists.");
            requireEtag(ifMatch, e);
            return writeRecord(table, l, key, value, e, (e == null ? 0 : e.version()) + 1);
        });
    }

    private record Built(ItemStack item, int pages, String etag) {}

    private Built buildBook(String table, String key, String value, long nextVersion) {
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (!meta.setTitle(key)) throw new IllegalArgumentException("Invalid book title.");
        meta.setAuthor(AUTHOR);
        BookLayout.Layout layout = BookLayout.build(table, key, nextVersion, value);
        meta.setPages(layout.pages());
        meta.getPersistentDataContainer().set(dataStartKey, PersistentDataType.INTEGER, layout.dataStart());
        meta.getPersistentDataContainer().set(dataCountKey, PersistentDataType.INTEGER, layout.dataCount());
        meta.getPersistentDataContainer().set(versionKey, PersistentDataType.LONG, nextVersion);
        meta.getPersistentDataContainer().set(etagKey, PersistentDataType.STRING, newEtag());
        if (!book.setItemMeta(meta)) throw new IllegalStateException("Could not set book metadata.");
        BookMeta written = (BookMeta) book.getItemMeta();
        if (!value.equals(value(written)))
            throw new IllegalArgumentException("Book metadata cannot preserve this value exactly.");
        return new Built(book, layout.pages().size(), etag(written));
    }

    private void delete(String table, String key, String ifMatch) {
        indexed(table, l -> {
            TableIndex.Entry e = l.idx().get(key);
            if (e == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
            if (readSlot(l, e, key) == null) throw new StaleIndex();
            requireEtag(ifMatch, e);
            inventory(l.blocks().get(e.barrel())).setItem(e.slot(), null);
            touch(table);
            l.idx().remove(key);
            cache.remove(table, key);
            return null;
        });
    }

    private boolean activeJob(String table) {
        for (ImportJob job : jobs.values()) if (job.table.equals(table) && !job.finished()) return true;
        return false;
    }

    private static Map<String, Object> exportBody(String table, List<Map<String, Object>> rows) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("format", "minecraftdb-export"); body.put("version", 1); body.put("table", table);
        body.put("exported_at", java.time.Instant.now().toString()); body.put("count", rows.size()); body.put("records", rows);
        return body;
    }
    private static Map<String, Object> row(String key, String value, long version) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", key); row.put("value", value); row.put("version", version);
        return row;
    }
    private static void writeNew(java.nio.file.Path file, Object body) throws java.io.IOException {
        java.nio.file.Files.writeString(file, JSON.toJson(body), java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
    }

    private int writeExport(String table, java.nio.file.Path file) throws java.io.IOException {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (RestApi.Record r : records(table, keys(table))) rows.add(row(r.key(), r.value(), r.version()));
        writeNew(file, exportBody(table, rows));
        return rows.size();
    }

    /**
     * Deletes a table. Barrels that were destroyed externally do not block. A non-empty table needs force;
     * its readable records are archived to exports/ first (returned filename). Removes the barrels, the
     * config entry, protection, the index and, for library tables, the room with door and signs.
     */
    private String deleteTable(String table, boolean force) {
        List<Block> blocks = barrels(table); // 404 table_not_found
        if (activeJob(table)) throw new RestApi.ApiException(409, "job_running", "An import job is running for this table.");
        List<Block> present = new ArrayList<>();
        boolean empty = true;
        for (Block b : blocks) {
            if (!(b.getState(false) instanceof Barrel barrel)) continue; // externally destroyed: nothing to remove
            present.add(b);
            if (!barrel.getInventory().isEmpty()) empty = false;
        }
        if (!empty && !force) throw new RestApi.ApiException(409, "table_not_empty", "Table still contains items. Use force=true to delete it anyway.");
        String archived = null;
        if (!empty) {
            // Archive straight from the barrels, so a destroyed barrel or a broken book never blocks the delete.
            archived = "deleted-" + table + "-" + java.time.Instant.now().toString().replace(':', '-') + ".json";
            List<Map<String, Object>> rows = new ArrayList<>();
            int skipped = 0;
            for (Block b : present) for (ItemStack item : inventory(b).getContents()) {
                if (item == null || item.getType().isAir()) continue;
                BookMeta meta = record(item);
                try {
                    if (meta == null) throw new IllegalStateException();
                    rows.add(row(meta.getTitle(), validateRecord(item, meta), version(meta)));
                } catch (RuntimeException e) { skipped++; }
            }
            Map<String, Object> body = exportBody(table, rows);
            body.put("skipped_items", skipped);
            try { writeNew(exportPath(archived), body); }
            catch (java.io.IOException e) { throw new RestApi.ApiException(500, "archive_failed", "Could not archive records before delete: " + e.getMessage()); }
        }
        boolean libraryRoom = !blocks.isEmpty() && library.owns(blocks.get(0).getWorld());
        for (Block b : present) {
            inventory(b).clear();
            b.setType(Material.AIR, false);
        }
        if (libraryRoom) library.removeRoom(table);
        getConfig().set("tables." + table, null);
        saveConfig();
        epoch.incrementAndGet(); touch(table);
        rebuildProtection();
        return archived;
    }

    /** Restores registered barrels that were destroyed externally as empty barrels at the same position. Lost books stay lost. */
    private String rebind(String table) {
        int restored = 0;
        List<String> blocked = new ArrayList<>();
        for (Block b : barrels(table)) {
            if (b.getType() == Material.BARREL) continue;
            if (!b.getType().isAir() && b.getType() != VoidLibrary.PLACEHOLDER) { blocked.add(b.getX() + " " + b.getY() + " " + b.getZ() + " (" + b.getType() + ")"); continue; }
            b.setType(Material.BARREL, false);
            restored++;
        }
        rebuildProtection();
        return "Rebind " + table + ": restored " + restored + " missing barrels as empty barrels" + (blocked.isEmpty() ? "." : ". Occupied by other blocks, left alone: " + blocked);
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
    private List<Inventory> validatedInventories(String table) {
        List<Inventory> invs = inventories(table);
        if (invs.isEmpty()) throw new RestApi.ApiException(409, "barrel_missing", "Table has no registered barrels.");
        Set<String> seen = new HashSet<>();
        for (Inventory inv : invs) for (ItemStack item : inv.getContents()) {
            if (item == null || item.getType().isAir()) continue;
            BookMeta meta = record(item);
            validateRecord(item, meta);
            if (!seen.add(meta.getTitle())) throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key: " + meta.getTitle());
        }
        return invs;
    }

    private Map<String, Object> check() {
        List<Map<String, Object>> issues = new ArrayList<>();
        // Read-only: a barrel registered by two tables would let one table overwrite the other's books.
        Map<String, String> owner = new HashMap<>();
        for (String table : tableNames()) {
            List<Block> blocks;
            try { blocks = barrels(table); } catch (RuntimeException e) { continue; }
            for (Block block : blocks) {
                String other = owner.putIfAbsent(id(block), table);
                if (other != null && !other.equals(table))
                    issues.add(Map.of("table", table, "code", "cross_table_barrel", "message", "Barrel " + block.getX() + " " + block.getY() + " " + block.getZ() + " is also registered by table " + other + "."));
            }
        }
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
                    if (!(block.getState(false) instanceof Barrel barrel)) {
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
        if (table == null) return Stats.aggregate(tableNames(), this::stats, scannedAt, SCAN_NOTE);
        TableIndex idx = loaded(table).idx();
        long records = idx.records(), pages = idx.pages(), characters = idx.characters(), slots = idx.slots();
        int barrelCount = idx.barrels();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table); out.put("barrels", barrelCount); out.put("records", records);
        out.put("slots", slots); out.put("free_slots", slots - records);
        out.put("max_records", (long) Math.max(barrelCount, libraryTable(table) ? Math.min(VoidLibrary.CAPACITY, getConfig().getInt("storage.max-barrels-per-table")) : getConfig().getInt("storage.max-barrels-per-table")) * SLOTS);
        out.put("pages", pages); out.put("characters", characters); out.put("scanned_at", scannedAt); out.put("note", SCAN_NOTE);
        Integer room = libraryTable(table) ? library.assignedRoom(table) : null;
        if (room != null) out.put("library", Map.of("room", room, "floor", room / VoidLibrary.PER_LEVEL + 1));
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
        TableIndex idx = loaded(table).idx();
        int free = idx.freeSlots(), barrelCount = idx.barrels();
        int inserted = 0, updated = 0, skipped = 0;
        for (String key : input.keySet()) {
            if (idx.get(key) == null) inserted++;
            else if (overwrite) updated++;
            else skipped++;
        }
        int newBarrels = Math.max(0, (inserted - free + SLOTS - 1) / SLOTS);
        RestApi.ApiException capacityError = null;
        try {
            if (newBarrels > Math.max(0, getConfig().getInt("storage.max-barrels-per-table") - barrelCount))
                throw new RestApi.ApiException(409, "table_full", "Import exceeds storage.max-barrels-per-table. Nothing was written.");
            probeTableCapacity(table, barrelCount, newBarrels);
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
        if (getConfig().getBoolean("import.save-world-after-job", false)) {
            try { barrels(job.table).get(0).getWorld().save(); } catch (RuntimeException ignored) {}
        }
        getLogger().info("Import job " + job.id + " " + job.state() + ": " + JSON.toJson(job.snapshot()));
    }

    /** Job operations on the shared table index. Every slot is verified against the world before use. */
    private final class JobOps implements ImportJob.Ops {
        final String table;
        JobOps(String table) { this.table = table; }
        public Long version(String key) {
            return indexed(table, l -> {
                TableIndex.Entry e = l.idx().get(key);
                if (e != null && readSlot(l, e, key) == null) throw new StaleIndex();
                return e == null ? null : e.version();
            });
        }
        public boolean hasFreeSlot() {
            return indexed(table, l -> {
                int[] p = l.idx().firstFree();
                if (p == null) return false;
                ItemStack there = inventory(l.blocks().get(p[0])).getItem(p[1]);
                if (there != null && !there.getType().isAir()) throw new StaleIndex();
                return true;
            });
        }
        public void allocateBarrel() {
            indexed(table, l -> {
                if (l.idx().barrels() >= getConfig().getInt("storage.max-barrels-per-table"))
                    throw new RestApi.ApiException(409, "table_full", "Table reached storage.max-barrels-per-table.");
                l.blocks().add(addTableBarrel(table, l.idx().barrels()));
                l.idx().addBarrel();
                return null;
            });
        }
        public void write(String key, String value, long nextVersion) {
            indexed(table, l -> {
                TableIndex.Entry e = l.idx().get(key);
                if (e != null && readSlot(l, e, key) == null) throw new StaleIndex();
                return writeRecord(table, l, key, value, e, nextVersion);
            });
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
        try { return future.get(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS); }
        catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        } catch (java.util.concurrent.TimeoutException | InterruptedException e) {
            future.cancel(false);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw e;
        }
    }

    // ---------- MySQL bridge ----------

    private record Snapshot(long epoch, long stamp, List<RestApi.Record> rows) {}
    private final Map<String, Snapshot> snapshots = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Object[] tableList = {-1L, List.of()};

    private <T> T call(java.util.concurrent.Callable<Object> op) {
        try { @SuppressWarnings("unchecked") T t = (T) dispatch(op); return t; }
        catch (RuntimeException e) { throw e; }
        catch (java.util.concurrent.TimeoutException e) { throw new java.util.concurrent.CompletionException(e); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Storage for the MySQL engine. Reads reuse a snapshot as long as no write touched the table; writes run 256 per tick. */
    private MyEngine.Store mysqlStore() {
        return new MyEngine.Store() {
            public List<String> tables() {
                Object[] cached = tableList;
                long ep = epoch.get();
                if ((Long) cached[0] == ep) { @SuppressWarnings("unchecked") List<String> l = (List<String>) cached[1]; return l; }
                List<String> names = List.copyOf(MinecraftDB.this.<List<String>>call(MinecraftDB.this::tableNames));
                tableList = new Object[] {ep, names};
                return names;
            }
            public void createTable(String table) { call(() -> { MinecraftDB.this.createTable(table); return null; }); }
            public void dropTable(String table) {
                String archived = call(() -> MinecraftDB.this.deleteTable(table, true));
                if (archived != null) getLogger().info("DROP TABLE " + table + ": records archived to exports/" + archived);
            }
            public List<RestApi.Record> rows(String table) {
                long ep = epoch.get(), st = stamps.getOrDefault(table, 0L);
                Snapshot s = snapshots.get(table);
                if (s != null && s.epoch() == ep && s.stamp() == st) return s.rows();
                List<String> keys = call(() -> new ArrayList<>(keys(table)));
                List<RestApi.Record> out = new ArrayList<>(keys.size());
                for (int i = 0; i < keys.size(); i += 512) {
                    List<String> batch = List.copyOf(keys.subList(i, Math.min(keys.size(), i + 512)));
                    out.addAll(MinecraftDB.this.<List<RestApi.Record>>call(() -> records(table, batch)));
                }
                List<RestApi.Record> rows = Collections.unmodifiableList(out);
                if (epoch.get() != ep || stamps.getOrDefault(table, 0L) != st)
                    throw new MyAst.MyError(1213, "40001", "Table changed during read. Retry.");
                snapshots.put(table, new Snapshot(ep, st, rows));
                return rows;
            }
            public void apply(String table, List<Sql.Write> writes) {
                for (int i = 0; i < writes.size(); i += RestApi.WRITE_BATCH) {
                    List<Sql.Write> batch = writes.subList(i, Math.min(writes.size(), i + RestApi.WRITE_BATCH));
                    call(() -> {
                        for (Sql.Write w : batch) {
                            try {
                                if (w.value() == null) delete(table, w.key(), w.ifMatch());
                                else put(table, w.key(), w.value(), w.ifMatch(), w.ifNoneMatch());
                            } catch (RestApi.ApiException e) {
                                if (w.value() == null && e.status == 404 && MyEngine.isPart(w.key())) continue; // part book already gone
                                throw e;
                            }
                        }
                        return null;
                    });
                }
            }
        };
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
            public List<RestApi.Record> records(String table, List<String> keys) { return MinecraftDB.this.records(table, keys); }
            public RestApi.Record get(String table, String key) { return MinecraftDB.this.get(table, key); }
            public RestApi.Record put(String table, String key, String value, String ifMatch, boolean ifNoneMatch) { return MinecraftDB.this.put(table, key, value, ifMatch, ifNoneMatch); }
            public void delete(String table, String key, String ifMatch) { MinecraftDB.this.delete(table, key, ifMatch); }
            public void deleteTable(String table, boolean force) { MinecraftDB.this.deleteTable(table, force); }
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
    /** Anything that may have touched a database barrel outside the plugin invalidates the indexes. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onCloseDatabase(org.bukkit.event.inventory.InventoryCloseEvent e) { if (isProtected(e.getInventory())) invalidateAll(); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreakDatabase(BlockBreakEvent e) { if (isProtected(e.getBlock())) invalidateAll(); }

    // ---------- commands ----------

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("minecraftdb.admin")) { sender.sendMessage("No permission."); return true; }
        if (args.length == 0) { help(sender); return true; }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "remote" -> remoteCommand(sender, args);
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
                    java.nio.file.Path file = exportPath(args[2]);
                    int count = writeExport(table, file);
                    sender.sendMessage("Exported " + count + " records to exports/" + args[2] + ". " + SCAN_NOTE);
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
                    if (args.length < 2 || args.length > 3 || (args.length == 3 && !args[2].equalsIgnoreCase("force")))
                        throw new IllegalArgumentException("Usage: /mcdb drop <table> [force]");
                    String t = BookCodec.name(args[1]);
                    String archived = deleteTable(t, args.length == 3);
                    sender.sendMessage("Dropped table " + t + " and removed its barrels" + (archived == null ? "." : ". Records archived to exports/" + archived + "."));
                }
                case "forget" -> {
                    exact(args, 2);
                    String t = BookCodec.name(args[1]);
                    if (!getConfig().contains("tables." + t)) throw new RestApi.ApiException(404, "table_not_found", "Unknown table: " + t);
                    if (activeJob(t)) throw new RestApi.ApiException(409, "job_running", "An import job is running for this table.");
                    getConfig().createSection("library.forgotten." + t, getConfig().getConfigurationSection("tables." + t).getValues(true));
                    getConfig().set("tables." + t, null);
                    saveConfig();
                    rebuildProtection();
                    sender.sendMessage("Forgot table " + t + ". No blocks were touched. Registration archived under library.forgotten." + t + ".");
                }
                case "rebind" -> {
                    exact(args, 2);
                    sender.sendMessage(rebind(BookCodec.name(args[1])));
                }
                case "reload-index" -> {
                    if (args.length > 2) throw new IllegalArgumentException("Usage: /mcdb reload-index [table]");
                    if (args.length == 2) { String t = BookCodec.name(args[1]); invalidate(t); sender.sendMessage("Rebuilt index of " + t + ": " + loaded(t).idx().records() + " records."); }
                    else { invalidateAll(); sender.sendMessage("All indexes dropped. They are rebuilt lazily on next access."); }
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
        sender.sendMessage("MinecraftDB\n/mcdb remote create <app> <host> <port> <client-ip> (console only)\n/mcdb library\n/mcdb library rebuild (refresh decoration, barrels untouched)\n/mcdb library clear-old [apply] (remove the retired row layout after migration)\n/mcdb migrate-library [preview|apply]\n/mcdb create <table> (barrel is placed automatically)\n/mcdb adopt <table> (use the empty barrel you look at)\n/mcdb tables\n/mcdb where <table>\n/mcdb put <table> <key> <text>\n/mcdb get <table> <key>\n/mcdb list <table>\n/mcdb delete <table> <key>\n/mcdb drop <table> [force] (force archives records to exports/ first)\n/mcdb forget <table> (unregister only, blocks untouched)\n/mcdb rebind <table> (re-place destroyed barrels empty)\n/mcdb check\n/mcdb stats [table]\n/mcdb export <table> <filename>\n/mcdb import <table> <filename> [apply] [overwrite] (preview by default, apply runs as a background job)\n/mcdb job <id>\n/mcdb reload-index [table]");
    }
}
