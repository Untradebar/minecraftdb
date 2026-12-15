package io.github.minecraftdb;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.plugin.java.JavaPlugin;

public final class MinecraftDB extends JavaPlugin {
    private static final String AUTHOR = "MinecraftDB";
    private RestApi rest;
    private volatile boolean stopping;


    @Override public void onEnable() {
        // Only table locations are stored in the plugin configuration.
        getConfig().addDefault("tables", new java.util.LinkedHashMap<String,Object>());
        getConfig().options().copyDefaults(true);
        saveConfig();
        getConfig().addDefault("rest.enabled", false);
        getConfig().addDefault("rest.host", "127.0.0.1");
        getConfig().addDefault("rest.port", 8765);
        getConfig().addDefault("rest.api-key", "");
        if (getConfig().getString("rest.api-key", "").isBlank()) {
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            getConfig().set("rest.api-key", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
        }
        saveConfig();
        // The configuration contains a credential. Restrict its file permissions where supported.
        try { java.nio.file.Files.setPosixFilePermissions(new java.io.File(getDataFolder(), "config.yml").toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        catch (java.io.IOException | UnsupportedOperationException e) { getLogger().warning("Protect config.yml: it contains the REST API key."); }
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
        getLogger().info("MinecraftDB enabled. Use /mcdb help.");
    }

    @Override public void onDisable() {
        stopping = true;
        if (rest != null) rest.close();
    }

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
            public List<String> tables() {
                ConfigurationSection section = getConfig().getConfigurationSection("tables");
                return section == null ? List.of() : section.getKeys(false).stream().sorted().toList();
            }
            public List<String> keys(String table) {
                Inventory inv = inventory(table);
                List<String> keys = new ArrayList<>();
                for (ItemStack item : inv.getContents()) {
                    BookMeta meta = record(item);
                    if (meta != null) keys.add(meta.getTitle());
                }
                return keys.stream().sorted().toList();
            }
            public String get(String table, String key) {
                Inventory inv = inventory(table);
                int slot = find(inv, key);
                if (slot < 0) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
                return BookCodec.decode(record(inv.getItem(slot)).getPages());
            }
            public void put(String table, String key, String value) { MinecraftDB.put(inventory(table), key, value); }
            public void delete(String table, String key) {
                Inventory inv = inventory(table);
                int slot = find(inv, key);
                if (slot < 0) throw new RestApi.ApiException(404, "record_not_found", "Record not found.");
                inv.setItem(slot, null);
            }
        };
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("minecraftdb.admin")) { sender.sendMessage("No permission."); return true; }
        if (args.length == 0) { help(sender); return true; }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "help" -> help(sender);
                case "create" -> {
                    exact(args, 2);
                    if (!(sender instanceof Player p)) throw new IllegalArgumentException("Run create in-game while looking at an empty barrel.");
                    create(p, BookCodec.name(args[1]));
                }
                case "tables" -> {
                    exact(args, 1);
                    ConfigurationSection tables = getConfig().getConfigurationSection("tables");
                    sender.sendMessage("Tables: " + (tables == null ? "[]" : tables.getKeys(false)));
                }
                case "put" -> {
                    if (args.length < 4) throw new IllegalArgumentException("Usage: /mcdb put <table> <key> <text>");
                    Inventory inv = inventory(BookCodec.name(args[1]));
                    String key = BookCodec.name(args[2]);
                    put(inv, key, String.join(" ", Arrays.copyOfRange(args, 3, args.length)));
                    sender.sendMessage("Saved " + args[1] + "/" + key);
                }
                case "get" -> {
                    exact(args, 3);
                    Inventory inv = inventory(BookCodec.name(args[1]));
                    int slot = find(inv, BookCodec.name(args[2]));
                    if (slot < 0) throw new IllegalArgumentException("Record not found.");
                    BookMeta meta = record(inv.getItem(slot));
                    sender.sendMessage(BookCodec.decode(meta.getPages()));
                }
                case "list" -> {
                    exact(args, 2);
                    Inventory inv = inventory(BookCodec.name(args[1]));
                    List<String> keys = new ArrayList<>();
                    for (ItemStack item : inv.getContents()) {
                        BookMeta meta = record(item);
                        if (meta != null) keys.add(meta.getTitle());
                    }
                    sender.sendMessage("Records (" + keys.size() + "/27): " + keys);
                }
                case "delete" -> {
                    exact(args, 3);
                    Inventory inv = inventory(BookCodec.name(args[1]));
                    int slot = find(inv, BookCodec.name(args[2]));
                    if (slot < 0) throw new IllegalArgumentException("Record not found.");
                    inv.setItem(slot, null);
                    sender.sendMessage("Deleted " + args[1] + "/" + args[2]);
                }
                default -> help(sender);
            }
        } catch (IllegalArgumentException | IllegalStateException | RestApi.ApiException e) {
            sender.sendMessage("MinecraftDB: " + e.getMessage());
        }
        return true;
    }

    private void create(Player p, String table) {
        String path = "tables." + table;
        if (getConfig().contains(path)) throw new IllegalArgumentException("Table already exists.");
        Block b = p.getTargetBlockExact(6);
        if (b == null || !(b.getState() instanceof Barrel barrel)) throw new IllegalArgumentException("Look at an empty barrel within 6 blocks.");
        ConfigurationSection tables = getConfig().getConfigurationSection("tables");
        if (tables != null) for (String existing : tables.getKeys(false)) {
            String base = "tables." + existing;
            if (b.getWorld().getUID().toString().equals(getConfig().getString(base + ".world"))
                    && b.getX() == getConfig().getInt(base + ".x")
                    && b.getY() == getConfig().getInt(base + ".y")
                    && b.getZ() == getConfig().getInt(base + ".z")) throw new IllegalArgumentException("Barrel already registered.");
        }
        if (!barrel.getInventory().isEmpty()) throw new IllegalArgumentException("Barrel must be empty.");
        getConfig().set(path + ".world", b.getWorld().getUID().toString());
        getConfig().set(path + ".x", b.getX());
        getConfig().set(path + ".y", b.getY());
        getConfig().set(path + ".z", b.getZ());
        saveConfig();
        p.sendMessage("Created table " + table + " (27 record slots).");
    }

    private Inventory inventory(String table) {
        String path = "tables." + table;
        String id = getConfig().getString(path + ".world");
        if (id == null) throw new RestApi.ApiException(404, "table_not_found", "Unknown table: " + table);
        World world = Bukkit.getWorld(UUID.fromString(id));
        if (world == null) throw new RestApi.ApiException(409, "world_unavailable", "Table world is not loaded.");
        Block block = world.getBlockAt(getConfig().getInt(path + ".x"), getConfig().getInt(path + ".y"), getConfig().getInt(path + ".z"));
        if (!(block.getState() instanceof Barrel barrel)) throw new RestApi.ApiException(409, "barrel_missing", "Table barrel is missing.");
        return barrel.getInventory();
    }

    private static BookMeta record(ItemStack item) {
        if (item == null || item.getType() != Material.WRITTEN_BOOK) return null;
        if (!(item.getItemMeta() instanceof BookMeta meta)) return null;
        return AUTHOR.equals(meta.getAuthor()) && meta.hasTitle() ? meta : null;
    }

    private static int find(Inventory inv, String key) {
        int found = -1;
        for (int i = 0; i < inv.getSize(); i++) {
            BookMeta meta = record(inv.getItem(i));
            if (meta != null && key.equals(meta.getTitle())) {
                if (found >= 0) throw new RestApi.ApiException(409, "duplicate_key", "Duplicate record key; inspect barrel manually.");
                found = i;
            }
        }
        return found;
    }

    private static void put(Inventory inv, String key, String value) {
        int slot = find(inv, key);
        if (slot < 0) slot = inv.firstEmpty();
        if (slot < 0) throw new RestApi.ApiException(409, "table_full", "Table full (27 slots).");
        ItemStack book = new ItemStack(Material.WRITTEN_BOOK);
        BookMeta meta = (BookMeta) book.getItemMeta();
        if (!meta.setTitle(key)) throw new IllegalArgumentException("Invalid book title.");
        meta.setAuthor(AUTHOR);
        meta.setPages(BookCodec.encode(value));
        if (!book.setItemMeta(meta)) throw new IllegalStateException("Could not set book metadata.");
        inv.setItem(slot, book);
    }

    private static void exact(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("Wrong argument count. See /mcdb help.");
    }

    private static void help(CommandSender sender) {
        sender.sendMessage("MinecraftDB 0.2.0\n/mcdb create <table> (look at empty barrel)\n/mcdb tables\n/mcdb put <table> <key> <text>\n/mcdb get <table> <key>\n/mcdb list <table>\n/mcdb delete <table> <key>");
    }
}
