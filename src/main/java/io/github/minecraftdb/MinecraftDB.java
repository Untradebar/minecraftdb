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
    private NamespacedKey versionKey;
    private final Set<String> protectedBlocks = new HashSet<>();
    private RestApi rest;
    private volatile boolean stopping;

    private record Slot(Inventory inventory, int index) {}

    @Override public void onEnable() {
        versionKey = new NamespacedKey(this, "version");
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
        World w = Bukkit.getWorld(getConfig().getString("storage.world"));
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
            if (!b.getType().isAir()) continue;
            b.setType(Material.BARREL);
            getConfig().set("storage.next-slot", slot + 1);
            return b;
        }
        throw new RestApi.ApiException(409, "storage_full", "No free air block found in the storage area.");
    }

    private void createTable(String table) {
        if (getConfig().contains("tables." + table)) throw new RestApi.ApiException(409, "table_exists", "Table already exists.");
        Block b = allocateBarrel();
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
        for (Block b : barrels(table)) {
            if (!(b.getState() instanceof Barrel barrel)) throw new RestApi.ApiException(409, "barrel_missing", "A table barrel is missing at " + b.getX() + " " + b.getY() + " " + b.getZ() + ".");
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
        Slot s = find(inventories(table), key);
        if (s == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
        BookMeta meta = record(s.inventory().getItem(s.index()));
        return new RestApi.Record(key, BookCodec.decode(meta.getPages()), version(meta));
    }

    private List<String> keys(String table) {
        List<String> keys = new ArrayList<>();
        for (Inventory inv : inventories(table)) for (ItemStack item : inv.getContents()) {
            BookMeta meta = record(item);
            if (meta != null) keys.add(meta.getTitle());
        }
        return keys.stream().sorted().toList();
    }

    /** ifMatch: null = unconditional, -1 = must exist, n = must be version n. */
    private RestApi.Record put(String table, String key, String value, Long ifMatch, boolean ifNoneMatch) {
        List<String> pages = BookCodec.encode(value);
        List<Inventory> invs = inventories(table);
        Slot s = find(invs, key);
        long current = s == null ? 0 : version(record(s.inventory().getItem(s.index())));
        if (ifNoneMatch && s != null) throw new RestApi.ApiException(412, "precondition_failed", "Record already exists.");
        if (ifMatch != null && (s == null || (ifMatch >= 0 && ifMatch != current)))
            throw new RestApi.ApiException(412, "precondition_failed", "Record version changed. Current version: " + current + ".");
        if (s == null) {
            for (Inventory inv : invs) { int free = inv.firstEmpty(); if (free >= 0) { s = new Slot(inv, free); break; } }
        }
        if (s == null) {
            if (invs.size() >= getConfig().getInt("storage.max-barrels-per-table"))
                throw new RestApi.ApiException(409, "table_full", "Table reached storage.max-barrels-per-table.");
            Block b = allocateBarrel();
            List<String> list = new ArrayList<>(getConfig().getStringList("tables." + table + ".barrels"));
            list.add(b.getX() + "," + b.getY() + "," + b.getZ());
            getConfig().set("tables." + table + ".barrels", list);
            protectedBlocks.add(id(b));
            saveConfig();
            s = new Slot(((Barrel) b.getState()).getInventory(), 0);
        }
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (!meta.setTitle(key)) throw new IllegalArgumentException("Invalid book title.");
        meta.setAuthor(AUTHOR);
        meta.setPages(pages);
        meta.getPersistentDataContainer().set(versionKey, PersistentDataType.LONG, current + 1);
        if (!book.setItemMeta(meta)) throw new IllegalStateException("Could not set book metadata.");
        s.inventory().setItem(s.index(), book);
        return new RestApi.Record(key, value, current + 1);
    }

    private void delete(String table, String key, Long ifMatch) {
        Slot s = find(inventories(table), key);
        if (s == null) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
        long current = version(record(s.inventory().getItem(s.index())));
        if (ifMatch != null && ifMatch >= 0 && ifMatch != current)
            throw new RestApi.ApiException(412, "precondition_failed", "Record version changed. Current version: " + current + ".");
        s.inventory().setItem(s.index(), null);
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
            public List<String> tables() { return tableNames(); }
            public int createTable(String table) { MinecraftDB.this.createTable(table); return 1; }
            public List<String> keys(String table) { return MinecraftDB.this.keys(table); }
            public List<RestApi.Record> records(String table) {
                List<RestApi.Record> out = new ArrayList<>();
                for (Inventory inv : inventories(table)) for (ItemStack item : inv.getContents()) {
                    BookMeta meta = record(item);
                    if (meta != null) out.add(new RestApi.Record(meta.getTitle(), BookCodec.decode(meta.getPages()), version(meta)));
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
                    if (!keys(t).isEmpty()) throw new IllegalArgumentException("Table is not empty. Delete its records first.");
                    for (Block b : barrels(t)) { protectedBlocks.remove(id(b)); b.setType(Material.AIR); }
                    getConfig().set("tables." + t, null);
                    saveConfig();
                    sender.sendMessage("Dropped empty table " + t + " and removed its barrels.");
                }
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
        } catch (IllegalArgumentException | IllegalStateException | RestApi.ApiException e) {
            sender.sendMessage("MinecraftDB: " + e.getMessage());
        }
        return true;
    }

    private static void exact(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("Wrong argument count. See /mcdb help.");
    }

    private static void help(CommandSender sender) {
        sender.sendMessage("MinecraftDB 0.3.2\n/mcdb create <table> (barrel is placed automatically)\n/mcdb adopt <table> (use the empty barrel you look at)\n/mcdb tables\n/mcdb where <table>\n/mcdb put <table> <key> <text>\n/mcdb get <table> <key>\n/mcdb list <table>\n/mcdb delete <table> <key>\n/mcdb drop <table> (empty tables only)");
    }
}
