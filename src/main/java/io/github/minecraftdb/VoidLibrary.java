package io.github.minecraftdb;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.weather.*;
import org.bukkit.generator.ChunkGenerator;

/** Lazily constructed, bounded rooms. No record payload is stored in configuration. */
public final class VoidLibrary implements Listener {
    public static final String WORLD = "mcdb_library";
    public static final int CAPACITY = 64;
    /** Bump when the decorative layout changes. Rebuilds never touch barrels or reserved barrel slots. */
    public static final int STYLE = 2;
    private final MinecraftDB plugin;
    private final Set<Integer> built = new HashSet<>();
    private boolean lobbyBuilt;
    private List<org.bukkit.block.BlockState> changes;
    public void beginBuild() { changes = new ArrayList<>(); }
    public void finishBuild() { changes = null; }
    public void rollbackBuild() {
        if (changes != null) for (int i = changes.size() - 1; i >= 0; i--) changes.get(i).update(true, false);
        changes = null; built.clear(); lobbyBuilt = false;
    }

    public VoidLibrary(MinecraftDB plugin) { this.plugin = plugin; }
    public static ChunkGenerator generator() {
        return new ChunkGenerator() {
            @Override public boolean shouldGenerateNoise() { return false; }
            @Override public boolean shouldGenerateSurface() { return false; }
            @Override public boolean shouldGenerateBedrock() { return false; }
            @Override public boolean shouldGenerateCaves() { return false; }
            @Override public boolean shouldGenerateDecorations() { return false; }
            @Override public boolean shouldGenerateMobs() { return false; }
            @Override public boolean shouldGenerateStructures() { return false; }
            @Override public Location getFixedSpawnLocation(World world, Random random) { return new Location(world, 4.5, 65, -3.5); }
        };
    }
    public boolean enabled() { return plugin.getConfig().getBoolean("library.enabled", false); }
    public boolean owns(World world) { return world != null && WORLD.equals(world.getName()); }
    public World world() {
        World world = Bukkit.getWorld(WORLD);
        if (world == null) world = new WorldCreator(WORLD).generator(generator()).generateStructures(false).createWorld();
        if (world == null) throw new IllegalStateException("Cannot create library world.");
        world.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        world.setGameRule(GameRule.DO_WEATHER_CYCLE, false);
        world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        world.setGameRule(GameRule.DO_FIRE_TICK, false);
        world.setStorm(false); world.setThundering(false); world.setTime(18000);
        if (!lobbyBuilt) {
            lobbyBuilt = true;
            if (plugin.getConfig().getInt("library.style", 1) < STYLE) {
                rebuildAll(world);
                plugin.getConfig().set("library.style", STYLE);
                plugin.saveConfig();
            } else corridorsUpTo(world, maxRoom(roomTables()));
            world.setSpawnLocation(4, 65, -3);
        }
        return world;
    }
    /** Re-applies the current decorative style to every assigned room. Returns the number of rooms. */
    public int rebuild() {
        World world = world();
        int rooms = rebuildAll(world);
        plugin.getConfig().set("library.style", STYLE);
        plugin.saveConfig();
        return rooms;
    }
    private int rebuildAll(World world) {
        Map<Integer, String> rooms = roomTables();
        for (var entry : rooms.entrySet()) { roomBody(world, entry.getKey(), entry.getValue()); built.add(entry.getKey()); }
        corridorsUpTo(world, maxRoom(rooms));
        return rooms.size();
    }
    public Location spawn() { return new Location(world(), 4.5, 65, -3.5, -90, 0); }
    public int room(String table, boolean allocate) {
        var section = plugin.getConfig().getConfigurationSection("library.table-rooms");
        Set<Integer> used = new HashSet<>();
        if (section != null) for (String key : section.getKeys(false)) {
            if (!section.isInt(key)) throw new IllegalStateException("Invalid library room assignment.");
            int value = section.getInt(key);
            if (value < 0 || value > 10000 || !used.add(value)) throw new IllegalStateException("Duplicate/out-of-range library room assignment.");
        }
        String path = "library.table-rooms." + table;
        if (plugin.getConfig().contains(path)) return plugin.getConfig().getInt(path);
        int next = used.stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
        if (next > 10000) throw new IllegalStateException("Library room limit reached.");
        if (allocate) plugin.getConfig().set(path, next);
        return next;
    }
    public Block position(World world, int room, int index) {
        if (index < 0 || index >= CAPACITY) throw new RestApi.ApiException(409, "library_full", "A library room supports at most 64 barrels (1728 records).");
        return world.getBlockAt(room * 32 + 3 + (index % 8) * 3, 65, 3 + (index / 8) * 3);
    }
    public Block allocate(String table, int index) {
        int room = room(table, true);
        World world = world();
        Block target = position(world, room, index);
        if (!target.getType().isAir()) throw new RestApi.ApiException(409, "library_occupied", "Library barrel position is occupied. Nothing overwritten.");
        buildRoom(world, room, table);
        if (changes != null) changes.add(target.getState());
        target.setType(Material.BARREL, false);
        Directional data = (Directional) target.getBlockData(); data.setFacing(BlockFace.NORTH); target.setBlockData(data, false);
        Barrel barrel = (Barrel) target.getState(); barrel.setCustomName(table + " / " + (index + 1) + " of 64"); barrel.update();
        return target;
    }
    public void probe(String table, int first, int count) {
        if (first + count > CAPACITY) throw new RestApi.ApiException(409, "library_full", "Library capacity is 64 barrels per table, even when storage.max-barrels-per-table is larger.");
        World world = Bukkit.getWorld(WORLD);
        int room = room(table, false);
        if (world != null) for (int i = first; i < first + count; i++)
            if (!position(world, room, i).getType().isAir()) throw new RestApi.ApiException(409, "library_occupied", "Library target is occupied.");
    }
    // ---------- decoration (style 2: warm wooden library) ----------

    private Map<Integer, String> roomTables() {
        Map<Integer, String> rooms = new TreeMap<>();
        var section = plugin.getConfig().getConfigurationSection("library.table-rooms");
        if (section != null) for (String table : section.getKeys(false)) rooms.put(section.getInt(table), table);
        return rooms;
    }
    private static int maxRoom(Map<Integer, String> rooms) { return rooms.isEmpty() ? 0 : Collections.max(rooms.keySet()); }
    private static boolean container(Material type) {
        return type == Material.BARREL || type == Material.CHEST || type == Material.TRAPPED_CHEST || Tag.SHULKER_BOXES.isTagged(type);
    }
    /** Barrel slots must stay untouched so allocation and probing keep working. */
    static boolean reserved(int x, int y, int z) {
        if (y != 65 || x < 0 || z < 3 || z > 24 || (z - 3) % 3 != 0) return false;
        int rel = Math.floorMod(x, 32);
        return rel >= 3 && rel <= 24 && (rel - 3) % 3 == 0;
    }
    private void set(World world, int x, int y, int z, BlockData data) {
        if (reserved(x, y, z)) return;
        Block block = world.getBlockAt(x, y, z);
        if (container(block.getType()) || block.getBlockData().equals(data)) return;
        if (changes != null) changes.add(block.getState());
        block.setBlockData(data, false);
    }
    private void set(World world, int x, int y, int z, Material type) { set(world, x, y, z, type.createBlockData()); }
    private static BlockData facing(Material type, BlockFace face) {
        BlockData data = type.createBlockData();
        if (data instanceof Directional d) d.setFacing(face);
        return data;
    }
    private static BlockData hangingLantern() {
        org.bukkit.block.data.type.Lantern lantern = (org.bukkit.block.data.type.Lantern) Material.LANTERN.createBlockData();
        lantern.setHanging(true);
        return lantern;
    }
    private static Material wall(boolean pillar, int y) {
        if (pillar) return Material.DARK_OAK_LOG;
        if (y <= 66) return Material.BOOKSHELF;
        return y <= 68 ? Material.GLASS : Material.DARK_OAK_PLANKS;
    }
    private void corridorsUpTo(World world, int max) {
        Map<Integer, String> rooms = roomTables();
        for (int r = 0; r <= max; r++) corridor(world, r, rooms);
        int end = (max + 1) * 32;
        cap(world, end);
        sign(world, end - 1, 66, -3, BlockFace.WEST, DyeColor.WHITE, "End of shelves", "", "New tables", "appear here");
    }
    private void cap(World world, int x) {
        for (int z = -6; z <= 0; z++) {
            set(world, x, 64, z, Material.POLISHED_DEEPSLATE);
            set(world, x, 70, z, Material.DARK_OAK_PLANKS);
            for (int y = 65; y <= 69; y++) set(world, x, y, z, wall(z == -6 || z == 0 || z == -3 && y >= 67, y));
        }
    }
    private void corridor(World world, int room, Map<Integer, String> rooms) {
        int ox = room * 32;
        boolean door = rooms.containsKey(room);
        for (int x = ox; x < ox + 32; x++) {
            int rel = x - ox;
            boolean pillar = Math.floorMod(x, 8) == 0;
            for (int z = -6; z <= 0; z++) {
                set(world, x, 64, z, z == -6 || z == 0 ? Material.POLISHED_DEEPSLATE : z >= -4 && z <= -2 ? Material.DARK_OAK_PLANKS : Material.SPRUCE_PLANKS);
                set(world, x, 70, z, z == -3 && pillar ? Material.SHROOMLIGHT : Material.DARK_OAK_PLANKS);
                for (int y = 65; y <= 69; y++) {
                    Material type;
                    if (z == -6) type = wall(pillar, y);
                    else if (z == 0) {
                        if (door && rel >= 13 && rel <= 17 && y <= 67) type = Material.AIR;
                        else if (door && (rel == 12 || rel == 18)) type = Material.DARK_OAK_LOG;
                        else type = wall(pillar && !(door && rel >= 13 && rel <= 17), y);
                    } else type = y == 65 && z >= -4 && z <= -2 ? Material.RED_CARPET : Material.AIR;
                    set(world, x, y, z, type);
                }
            }
            if (Math.floorMod(x, 8) == 4) set(world, x, 69, -3, hangingLantern());
            if (Math.floorMod(x, 16) == 8) { set(world, x, 65, -5, Material.POTTED_AZALEA_BUSH); set(world, x, 65, -1, Material.POTTED_FERN); }
        }
        if (door) {
            String[] label = label(room, rooms.get(room));
            sign(world, ox + 11, 66, -1, BlockFace.NORTH, DyeColor.YELLOW, label);
            sign(world, ox + 19, 66, -1, BlockFace.NORTH, DyeColor.YELLOW, label);
        }
        if (room == 0) {
            cap(world, -1);
            sign(world, 0, 66, -3, BlockFace.EAST, DyeColor.YELLOW, "MinecraftDB", "VOID LIBRARY", "", "Tables ->");
            set(world, 0, 65, -5, Material.POTTED_AZALEA_BUSH);
            set(world, 0, 65, -1, Material.POTTED_AZALEA_BUSH);
        }
    }
    private static String[] label(int room, String table) {
        return new String[] {"TABLE " + (room + 1), table.substring(0, Math.min(15, table.length())), table.length() > 15 ? table.substring(15) : "", "64 barrels"};
    }
    private void buildRoom(World world, int room, String table) {
        if (!built.add(room)) return;
        roomBody(world, room, table);
        corridorsUpTo(world, Math.max(room, maxRoom(roomTables())));
    }
    private void roomBody(World world, int room, String table) {
        int ox = room * 32;
        for (int rx = 0; rx < 32; rx++) for (int z = 1; z <= 28; z++) {
            int x = ox + rx;
            boolean wallX = rx == 0 || rx == 31, wallZ = z == 28, isWall = wallX || wallZ;
            boolean border = rx == 1 || rx == 30 || z == 1 || z == 27;
            set(world, x, 64, z, !isWall && border ? Material.SPRUCE_PLANKS : Material.DARK_OAK_PLANKS);
            set(world, x, 70, z, !isWall && z % 3 == 2 && rx % 6 == 1 ? Material.SHROOMLIGHT : Material.DARK_OAK_PLANKS);
            for (int y = 65; y <= 69; y++) {
                if (isWall) { set(world, x, y, z, wall((wallX && wallZ) || (wallZ ? rx : z) % 4 == 0, y)); continue; }
                BlockData data = interior(rx, y, z);
                if (data != null) set(world, x, y, z, data);
            }
        }
        for (int z : new int[] {6, 13, 20}) {
            set(world, ox + 29, 65, z, Material.DARK_OAK_FENCE);
            set(world, ox + 29, 66, z, Material.DARK_OAK_PRESSURE_PLATE);
            set(world, ox + 28, 65, z, facing(Material.DARK_OAK_STAIRS, BlockFace.WEST));
            set(world, ox + 30, 65, z, facing(Material.DARK_OAK_STAIRS, BlockFace.EAST));
        }
        set(world, ox + 29, 65, 25, facing(Material.LECTERN, BlockFace.NORTH));
        set(world, ox + 30, 65, 2, Material.POTTED_FERN);
        set(world, ox + 27, 65, 2, Material.POTTED_AZALEA_BUSH);
        set(world, ox + 30, 65, 26, Material.POTTED_AZALEA_BUSH);
        for (int row = 0; row < 8; row++) {
            int z = 3 + row * 3;
            sign(world, ox + 2, 66, z, BlockFace.WEST, DyeColor.WHITE, "Shelf " + (char) ('A' + row), "", "Barrels", (row * 8 + 1) + " - " + (row * 8 + 8));
        }
        String[] label = label(room, table);
        sign(world, ox + 12, 66, 1, BlockFace.SOUTH, DyeColor.YELLOW, label);
        sign(world, ox + 14, 66, 27, BlockFace.NORTH, DyeColor.YELLOW, label);
    }
    /** Interior block for a room-relative position, or null to leave the slot alone. */
    private static BlockData interior(int rx, int y, int z) {
        boolean shelfRow = z >= 3 && z <= 24 && z % 3 == 0 && rx >= 3 && rx <= 24;
        if (shelfRow) {
            if (y == 65) return rx % 3 == 0 ? null : Material.BOOKSHELF.createBlockData();
            if (y == 66) return Material.BOOKSHELF.createBlockData();
            if (y == 67) return Material.DARK_OAK_SLAB.createBlockData();
            if (y == 68 && (rx == 7 || rx == 20)) return Material.LANTERN.createBlockData();
            return Material.AIR.createBlockData();
        }
        if (y == 65 && (rx <= 2 || (rx >= 13 && rx <= 17 && z <= 2))) return Material.RED_CARPET.createBlockData();
        if (y == 69 && z % 3 == 2 && rx % 6 == 4) return hangingLantern();
        return Material.AIR.createBlockData();
    }
    private void sign(World world, int x, int y, int z, BlockFace face, DyeColor color, String... lines) {
        set(world, x, y, z, facing(Material.DARK_OAK_WALL_SIGN, face));
        Block block = world.getBlockAt(x, y, z);
        if (block.getState() instanceof Sign sign) {
            if (changes != null) changes.add(block.getState());
            SignSide side = sign.getSide(Side.FRONT);
            for (int i = 0; i < 4; i++) side.setLine(i, i < lines.length ? lines[i] : "");
            side.setColor(color);
            side.setGlowingText(true);
            sign.setWaxed(true);
            sign.update(true, false);
        }
    }
    @EventHandler public void serverLoad(org.bukkit.event.server.ServerLoadEvent e) { if (enabled()) world(); }
    @EventHandler public void join(PlayerJoinEvent e) {
        if (enabled()) Bukkit.getScheduler().runTask(plugin, () -> { if (e.getPlayer().isOnline()) e.getPlayer().teleport(spawn()); });
    }
    @EventHandler public void respawn(PlayerRespawnEvent e) { if (enabled()) e.setRespawnLocation(spawn()); }
    @EventHandler(ignoreCancelled = true) public void move(PlayerMoveEvent e) {
        if (e.getTo() != null && owns(e.getTo().getWorld()) && e.getTo().getY() < 63) { e.setTo(spawn()); e.getPlayer().setFallDistance(0); }
    }
    @EventHandler(ignoreCancelled = true) public void teleport(PlayerTeleportEvent e) {
        if (e.getTo() != null && owns(e.getTo().getWorld()) && e.getTo().getY() < 64) e.setTo(spawn());
    }
    @EventHandler(ignoreCancelled = true) public void damage(EntityDamageEvent e) { if (e.getEntity() instanceof Player && owns(e.getEntity().getWorld()) && (e.getCause() == EntityDamageEvent.DamageCause.VOID || e.getCause() == EntityDamageEvent.DamageCause.FALL)) { e.setCancelled(true); if (e.getEntity().getLocation().getY() < 63) e.getEntity().teleport(spawn()); } }
    @EventHandler(ignoreCancelled = true) public void breakBlock(BlockBreakEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void placeBlock(BlockPlaceEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void ignite(BlockIgniteEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void burn(BlockBurnEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void explode(EntityExplodeEvent e) { if (owns(e.getLocation().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void explode(BlockExplodeEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void mobs(CreatureSpawnEvent e) { if (owns(e.getLocation().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void weather(WeatherChangeEvent e) { if (owns(e.getWorld()) && e.toWeatherState()) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void bucket(PlayerBucketEmptyEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void bucketFill(PlayerBucketFillEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void fluid(BlockFromToEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void portal(org.bukkit.event.world.PortalCreateEvent e) { if (owns(e.getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void entityChange(EntityChangeBlockEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonRetractEvent e) { if (owns(e.getBlock().getWorld())) e.setCancelled(true); }
}
