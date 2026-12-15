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

/**
 * Hub library: one square entrance hall per level, twelve table rooms around it (three per side).
 * Barrels sit in wall shelves inside each room. Free barrel slots hold a bookshelf placeholder.
 * No record payload is stored in configuration.
 */
public final class VoidLibrary implements Listener {
    public static final String WORLD = "mcdb_library";
    public static final int CAPACITY = 64;
    /** Bump when the decorative layout changes. Rebuilds never touch barrels. */
    public static final int STYLE = 4;
    static final int CX = 0, CZ = -512, HALL = 25, ROOM = 16, PER_SIDE = 3, LEVEL_HEIGHT = 12, MAX_LEVELS = 20;
    public static final int PER_LEVEL = 12;
    public static final int MAX_ROOMS = PER_LEVEL * MAX_LEVELS;
    static final Material PLACEHOLDER = Material.BOOKSHELF;
    /** Barrel columns in room coordinates (u along the hall wall, v away from the hall). Two barrels per column. */
    private static final int[][] COLUMNS = columns();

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
            @Override public Location getFixedSpawnLocation(World world, Random random) { return new Location(world, CX + 0.5, 65, CZ + 4.5); }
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
        world.setStorm(false); world.setThundering(false); world.setTime(6000);
        if (!lobbyBuilt) {
            lobbyBuilt = true;
            if (plugin.getConfig().getInt("library.style", 1) < STYLE) {
                rebuildAll(world);
                plugin.getConfig().set("library.style", STYLE);
                plugin.saveConfig();
            } else {
                halls(world);
                built.addAll(roomTables().keySet());
            }
            world.setSpawnLocation(CX, 65, CZ + 4);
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
        halls(world);
        return rooms.size();
    }
    public Location spawn() { return new Location(world(), CX + 0.5, 65, CZ + 4.5, 0, 0); }

    /**
     * Removes a table's room: room blocks become air (barrels must already be gone), the assignment is released
     * and the hall level is redrawn, which closes the doorway and removes the door signs.
     * Returns false when the table has no room.
     */
    public boolean removeRoom(String table) {
        String path = "library.table-rooms." + table;
        if (!plugin.getConfig().contains(path)) return false;
        World world = world();
        int room = plugin.getConfig().getInt(path);
        int topBefore = plugin.getConfig().getInt("library.top-floor", level(room));
        for (int u = 0; u < ROOM; u++) for (int v = 1; v < ROOM; v++) for (int off = 0; off <= 6; off++) {
            Block block = at(world, room, u, v, off);
            if (container(block.getType())) throw new IllegalStateException("Room still contains a container at " + block.getX() + " " + block.getY() + " " + block.getZ() + ".");
        }
        for (int u = 0; u < ROOM; u++) for (int v = 1; v < ROOM; v++) for (int off = 0; off <= 6; off++) {
            Block block = at(world, room, u, v, off);
            if (!block.getType().isAir()) block.setType(Material.AIR, false);
        }
        plugin.getConfig().set(path, null);
        built.remove(room);
        int level = level(room);
        hall(world, level, level < topBefore, roomTables());
        return true;
    }
    /** The room of a table, or null if it has none. Never allocates. */
    public Integer assignedRoom(String table) {
        String path = "library.table-rooms." + table;
        return plugin.getConfig().isInt(path) ? plugin.getConfig().getInt(path) : null;
    }
    public int room(String table, boolean allocate) {
        var section = plugin.getConfig().getConfigurationSection("library.table-rooms");
        Set<Integer> used = new HashSet<>();
        if (section != null) for (String key : section.getKeys(false)) {
            if (!section.isInt(key)) throw new IllegalStateException("Invalid library room assignment.");
            int value = section.getInt(key);
            if (value < 0 || value >= MAX_ROOMS || !used.add(value)) throw new IllegalStateException("Duplicate/out-of-range library room assignment.");
        }
        String path = "library.table-rooms." + table;
        if (plugin.getConfig().contains(path)) return plugin.getConfig().getInt(path);
        int next = 0;
        while (used.contains(next)) next++;
        if (next >= MAX_ROOMS) throw new IllegalStateException("Library room limit reached (" + MAX_ROOMS + " tables).");
        if (allocate) plugin.getConfig().set(path, next);
        return next;
    }

    // ---------- geometry ----------

    private static int[][] columns() {
        List<int[]> list = new ArrayList<>();
        for (int v = 3; v <= 12; v++) list.add(new int[] {1, v});
        for (int u = 2; u <= 13; u++) list.add(new int[] {u, 14});
        for (int v = 12; v >= 3; v--) list.add(new int[] {14, v});
        if (list.size() * 2 != CAPACITY) throw new IllegalStateException("Library slot layout mismatch.");
        return list.toArray(new int[0][]);
    }
    static int level(int room) { return room / PER_LEVEL; }
    static int side(int room) { return room % PER_LEVEL / PER_SIDE; }
    static int base(int level) { return 64 + LEVEL_HEIGHT * level; }
    /** a runs along the hall wall, d is the distance from the hall centre. Sides: 0 north, 1 east, 2 south, 3 west. */
    static int[] xz(int side, int a, int d) {
        return switch (side) {
            case 0 -> new int[] {CX + a, CZ - d};
            case 1 -> new int[] {CX + d, CZ + a};
            case 2 -> new int[] {CX - a, CZ + d};
            default -> new int[] {CX - d, CZ - a};
        };
    }
    static BlockFace inward(int side) { return new BlockFace[] {BlockFace.SOUTH, BlockFace.WEST, BlockFace.NORTH, BlockFace.EAST}[side]; }
    static BlockFace along(int side) { return new BlockFace[] {BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.NORTH}[side]; }
    private static int roomA(int room, int u) { return -24 + ROOM * (room % PER_SIDE) + u; }
    private static Block at(World world, int room, int u, int v, int off) {
        int[] p = xz(side(room), roomA(room, u), HALL + v);
        return world.getBlockAt(p[0], base(level(room)) + off, p[1]);
    }
    public Block position(World world, int room, int index) {
        if (index < 0 || index >= CAPACITY) throw new RestApi.ApiException(409, "library_full", "A library room supports at most 64 barrels (1728 records).");
        if (room < 0 || room >= MAX_ROOMS) throw new IllegalStateException("Library room out of range.");
        int[] column = COLUMNS[index / 2];
        return at(world, room, column[0], column[1], 1 + index % 2);
    }
    /** True when every barrel of the table already sits at its slot in the current layout. */
    public boolean onLayout(String table, List<Block> barrels) {
        if (!plugin.getConfig().contains("library.table-rooms." + table) || barrels.isEmpty()) return false;
        int room = room(table, false);
        for (int i = 0; i < barrels.size(); i++) {
            Block b = barrels.get(i);
            if (i >= CAPACITY || !owns(b.getWorld()) || !b.equals(position(b.getWorld(), room, i))) return false;
        }
        return true;
    }
    private static boolean free(Block block) { return block.getType().isAir() || block.getType() == PLACEHOLDER; }
    private BlockFace barrelFacing(int room, int index) {
        int[] column = COLUMNS[index / 2];
        int side = side(room);
        if (column[0] == 1) return along(side);
        if (column[0] == 14) return along(side).getOppositeFace();
        return inward(side);
    }
    public Block allocate(String table, int index) {
        int room = room(table, true);
        World world = world();
        Block target = position(world, room, index);
        if (!free(target)) throw new RestApi.ApiException(409, "library_occupied", "Library barrel position is occupied. Nothing overwritten.");
        buildRoom(world, room, table);
        if (changes != null) changes.add(target.getState());
        target.setType(Material.BARREL, false);
        Directional data = (Directional) target.getBlockData(); data.setFacing(barrelFacing(room, index)); target.setBlockData(data, false);
        Barrel barrel = (Barrel) target.getState(); barrel.setCustomName(table + " / " + (index + 1) + " of 64"); barrel.update();
        return target;
    }
    public void probe(String table, int first, int count) {
        if (first + count > CAPACITY) throw new RestApi.ApiException(409, "library_full", "Library capacity is 64 barrels per table, even when storage.max-barrels-per-table is larger.");
        World world = Bukkit.getWorld(WORLD);
        int room = room(table, false);
        if (world != null) for (int i = first; i < first + count; i++)
            if (!free(position(world, room, i))) throw new RestApi.ApiException(409, "library_occupied", "Library target is occupied.");
    }
    /** Bounds of the retired row layout (0.5.0 / 0.5.1) for cleanup, as {minX, maxX, minZ, maxZ, minY, maxY}. */
    public static int[] legacyBounds(int maxRoom) { return new int[] {-1, (maxRoom + 1) * 32, -6, 28, 64, 70}; }

    // ---------- decoration ----------

    private Map<Integer, String> roomTables() {
        Map<Integer, String> rooms = new TreeMap<>();
        var section = plugin.getConfig().getConfigurationSection("library.table-rooms");
        if (section != null) for (String table : section.getKeys(false)) rooms.put(section.getInt(table), table);
        return rooms;
    }
    private static boolean container(Material type) {
        return type == Material.BARREL || type == Material.CHEST || type == Material.TRAPPED_CHEST || Tag.SHULKER_BOXES.isTagged(type);
    }
    private void set(Block block, BlockData data) {
        if (container(block.getType()) || block.getBlockData().equals(data)) return;
        if (changes != null) changes.add(block.getState());
        block.setBlockData(data, false);
    }
    private void set(World world, int x, int y, int z, BlockData data) { set(world.getBlockAt(x, y, z), data); }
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
    private static String[] label(int room, String table) {
        return new String[] {"TABLE " + (room + 1), table.substring(0, Math.min(15, table.length())), table.length() > 15 ? table.substring(15) : "", "64 barrels"};
    }
    private void halls(World world) {
        Map<Integer, String> rooms = roomTables();
        // Keep already built galleries when the last room upstairs is dropped.
        int top = Math.max(Math.clamp(plugin.getConfig().getInt("library.top-floor"), 0, MAX_LEVELS - 1),
                rooms.isEmpty() ? 0 : level(Collections.max(rooms.keySet())));
        plugin.getConfig().set("library.top-floor", top);
        for (int level = 0; level <= top; level++) hall(world, level, level < top, rooms);
        dome(world, top);
    }

    // Style 4: neoclassical stone library inspired by the Uncensored Library, scaled down to the existing footprint.
    static final int DOME_R = 14, DOME_H = 10;
    private static final Material[] ACCENTS = {Material.RED_STAINED_GLASS, Material.BLUE_STAINED_GLASS, Material.GREEN_STAINED_GLASS,
            Material.PURPLE_STAINED_GLASS, Material.ORANGE_STAINED_GLASS, Material.CYAN_STAINED_GLASS, Material.MAGENTA_STAINED_GLASS,
            Material.LIME_STAINED_GLASS, Material.LIGHT_BLUE_STAINED_GLASS, Material.YELLOW_STAINED_GLASS, Material.PINK_STAINED_GLASS,
            Material.BROWN_STAINED_GLASS};
    private static final Material[] CARPETS = {Material.RED_CARPET, Material.BLUE_CARPET, Material.GREEN_CARPET,
            Material.PURPLE_CARPET, Material.ORANGE_CARPET, Material.CYAN_CARPET, Material.MAGENTA_CARPET,
            Material.LIME_CARPET, Material.LIGHT_BLUE_CARPET, Material.YELLOW_CARPET, Material.PINK_CARPET,
            Material.BROWN_CARPET};
    /** Patterned stone floor of the hall: white rings, a dark compass rose and sea lanterns at the eight compass points. */
    private static Material hallFloor(int dx, int dz) {
        int ax = Math.abs(dx), az = Math.abs(dz);
        if (ax == HALL || az == HALL) return Material.STONE_BRICKS;
        double r = Math.sqrt(dx * dx + dz * dz);
        if ((ax == 0 && az == 11) || (az == 0 && ax == 11) || (ax == 8 && az == 8)) return Material.SEA_LANTERN;
        if (Math.floorMod(dx, 8) == 4 && Math.floorMod(dz, 8) == 4 && r > DOME_R + 2) return Material.SEA_LANTERN;
        if (Math.abs(r - 6) < 0.5 || Math.abs(r - 12) < 0.5 || Math.abs(r - 18) < 0.5) return Material.POLISHED_DIORITE;
        if ((dx == 0 || dz == 0) && r <= 12 || ax == az && r <= 8) return Material.POLISHED_DEEPSLATE;
        return Material.POLISHED_ANDESITE;
    }
    /** Copper dome with ribs, a ring of glass and an oculus over the top hall. A lower floor never gets one. */
    private void dome(World world, int top) {
        int y0 = base(top) + LEVEL_HEIGHT;
        double ri = DOME_R - 1.3, hi = DOME_H - 1.3;
        for (int dx = -DOME_R; dx <= DOME_R; dx++) for (int dz = -DOME_R; dz <= DOME_R; dz++) {
            double r = Math.sqrt(dx * dx + dz * dz);
            if (r > DOME_R + 0.5) continue;
            for (int dy = 0; dy <= DOME_H; dy++) {
                double outer = (r * r) / ((DOME_R + 0.5) * (DOME_R + 0.5)) + (double) dy * dy / ((DOME_H + 0.5) * (DOME_H + 0.5));
                double inner = (r * r) / (ri * ri) + (double) dy * dy / (hi * hi);
                Material m;
                if (outer > 1) continue;
                if (inner < 1) m = Material.AIR;
                else if (r <= 2.2) m = Material.GLASS;
                else if (dy >= 2 && dy <= 3 && !(dx == 0 || dz == 0 || Math.abs(dx) == Math.abs(dz))) m = Material.LIGHT_BLUE_STAINED_GLASS;
                else if (dx == 0 || dz == 0 || Math.abs(dx) == Math.abs(dz)) m = Material.WAXED_WEATHERED_CUT_COPPER;
                else m = Material.WAXED_OXIDIZED_CUT_COPPER;
                if (dy == 0 && m == Material.AIR) continue; // roof opening is drawn by hall()
                set(world, CX + dx, y0 + dy, CZ + dz, m);
            }
        }
    }
    private void hall(World world, int level, boolean above, Map<Integer, String> rooms) {
        int y0 = base(level);
        for (int dx = -HALL; dx <= HALL; dx++) for (int dz = -HALL; dz <= HALL; dz++) {
            int x = CX + dx, z = CZ + dz;
            boolean ring = Math.abs(dx) == HALL || Math.abs(dz) == HALL;
            if (level == 0) set(world, x, y0, z, hallFloor(dx, dz));
            Material lid;
            if (above) lid = dx == 0 && dz == 2 ? Material.AIR : hallFloor(dx, dz);
            else lid = !ring && dx * dx + dz * dz < (DOME_R - 1) * (DOME_R - 1) ? Material.AIR : Material.SMOOTH_STONE;
            set(world, x, y0 + LEVEL_HEIGHT, z, lid);
            for (int off = 1; off < LEVEL_HEIGHT; off++) {
                if (ring) { set(world, x, y0 + off, z, hallWall(level, dx, dz, off, rooms)); continue; }
                set(world, x, y0 + off, z, hallInside(level, dx, dz, off, above, rooms));
            }
        }
        if (above) for (int off = 1; off <= LEVEL_HEIGHT; off++) set(world, CX, y0 + off, CZ + 2, facing(Material.LADDER, BlockFace.SOUTH));
        String floor = "Floor " + (level + 1);
        sign(world, CX, y0 + 3, CZ - 2, BlockFace.NORTH, DyeColor.YELLOW, "MinecraftDB", "VOID LIBRARY", "", floor);
        sign(world, CX + 2, y0 + 3, CZ, BlockFace.EAST, DyeColor.YELLOW, "MinecraftDB", "VOID LIBRARY", "", floor);
        sign(world, CX - 2, y0 + 3, CZ, BlockFace.WEST, DyeColor.YELLOW, "MinecraftDB", "VOID LIBRARY", "", floor);
        if (!above) sign(world, CX, y0 + 3, CZ + 2, BlockFace.SOUTH, DyeColor.YELLOW, "MinecraftDB", "VOID LIBRARY", "", floor);
        for (int side = 0; side < 4; side++) for (int k = 0; k < PER_SIDE; k++) {
            int room = level * PER_LEVEL + side * PER_SIDE + k;
            if (!rooms.containsKey(room)) continue;
            String[] text = label(room, rooms.get(room));
            for (int u : new int[] {6, 9}) {
                int[] p = xz(side, roomA(room, u), HALL - 1);
                sign(world, p[0], y0 + 2, p[1], inward(side), DyeColor.YELLOW, text);
            }
        }
    }
    private static int[] sideOf(int dx, int dz) {
        if (dz == -HALL) return new int[] {0, dx};
        if (dx == HALL) return new int[] {1, dz};
        if (dz == HALL) return new int[] {2, -dx};
        return new int[] {3, -dz};
    }
    private static BlockData hallWall(int level, int dx, int dz, int off, Map<Integer, String> rooms) {
        if (Math.abs(dx) == HALL && Math.abs(dz) == HALL) return (off == LEVEL_HEIGHT - 1 ? Material.CHISELED_QUARTZ_BLOCK : Material.QUARTZ_PILLAR).createBlockData();
        int[] sa = sideOf(dx, dz);
        int a = sa[1];
        if (a == -24 || a == -8 || a == 8 || a == 24) return (off == LEVEL_HEIGHT - 1 || off == 1 ? Material.CHISELED_QUARTZ_BLOCK : Material.QUARTZ_PILLAR).createBlockData();
        if (a >= -24 && a <= 23) {
            int k = (a + 24) / ROOM, u = a + 24 - ROOM * k;
            boolean exists = rooms.containsKey(level * PER_LEVEL + sa[0] * PER_SIDE + k);
            if (exists && (u == 7 || u == 8) && off <= 3) return Material.AIR.createBlockData();
            if (exists && (u == 6 || u == 9) && off <= 4) return Material.QUARTZ_PILLAR.createBlockData();
            if (exists && (u == 7 || u == 8) && off == 4) return Material.CHISELED_STONE_BRICKS.createBlockData();
        }
        if (off == 1) return Material.STONE_BRICKS.createBlockData();
        if (off <= 4) return Material.BOOKSHELF.createBlockData();
        if (off == 5 || off == 10) return Material.CHISELED_STONE_BRICKS.createBlockData();
        if (off >= 6 && off <= 8 && Math.floorMod(a, 4) != 0) return Material.GLASS.createBlockData();
        if (off == 11) return Material.SMOOTH_STONE.createBlockData();
        return Material.STONE_BRICKS.createBlockData();
    }
    private static BlockData hallInside(int level, int dx, int dz, int off, boolean above, Map<Integer, String> rooms) {
        int ax = Math.abs(dx), az = Math.abs(dz);
        if (ax <= 1 && az <= 1) {
            if (off == LEVEL_HEIGHT - 1) return (ax + az == 0 ? Material.SEA_LANTERN : Material.CHISELED_QUARTZ_BLOCK).createBlockData();
            return (ax == 1 && az == 1 ? Material.QUARTZ_PILLAR : Material.QUARTZ_BLOCK).createBlockData();
        }
        // Twelve columns carry a lit circular cornice just below the dome.
        int radius2 = ax * ax + az * az;
        if (off == LEVEL_HEIGHT - 1 && radius2 >= 144 && radius2 <= 196)
            return (ax == 0 || az == 0 || ax == az ? Material.SEA_LANTERN : Material.SMOOTH_QUARTZ).createBlockData();
        int da = Math.abs(ax - 9) + Math.abs(az - 9);
        int distance = Math.min(da, Math.abs(Math.max(ax, az) - 12) + Math.abs(Math.min(ax, az) - 5));
        if (distance == 0) return (off == 1 || off >= 10 ? Material.CHISELED_QUARTZ_BLOCK : Material.QUARTZ_PILLAR).createBlockData();
        if (distance == 1 && off == 10) return Material.SMOOTH_QUARTZ.createBlockData();
        if (off == 1) {
            if (ax == 2 && az == 2) return Material.LANTERN.createBlockData();
            if (ax == 23 && az == 23) return Material.POTTED_AZALEA_BUSH.createBlockData();
            if ((ax == 9 && az == 8 || ax == 8 && az == 9)) return Material.POTTED_FERN.createBlockData();
            if (ax <= 2 && az <= 2 && !(dx == 0 && dz == 2 && (above || level > 0))) return Material.RED_CARPET.createBlockData();
            if (carpet(level, dx, dz, rooms)) return Material.RED_CARPET.createBlockData();
        }
        if (off == LEVEL_HEIGHT - 1 && (dx == -16 || dx == 0 || dx == 16) && (dz == -16 || dz == 0 || dz == 16) && !(dx == 0 && dz == 0)) return hangingLantern();
        return Material.AIR.createBlockData();
    }
    /** Short red runners from every existing door towards the centre. */
    private static boolean carpet(int level, int dx, int dz, Map<Integer, String> rooms) {
        for (int side = 0; side < 4; side++) for (int k = 0; k < PER_SIDE; k++) {
            if (!rooms.containsKey(level * PER_LEVEL + side * PER_SIDE + k)) continue;
            for (int u = 7; u <= 8; u++) for (int d = HALL - 4; d < HALL; d++) {
                int[] p = xz(side, -24 + ROOM * k + u, d);
                if (p[0] - CX == dx && p[1] - CZ == dz) return true;
            }
        }
        return false;
    }
    private void buildRoom(World world, int room, String table) {
        if (!built.add(room)) return;
        roomBody(world, room, table);
        int floor = level(room), top = plugin.getConfig().getInt("library.top-floor", -1);
        if (floor > top) halls(world);
        else hall(world, floor, floor < top, roomTables());
    }
    private void roomBody(World world, int room, String table) {
        int side = side(room);
        Material glass = ACCENTS[room % ACCENTS.length];
        Set<Long> slots = new HashSet<>();
        for (int[] c : COLUMNS) slots.add((long) c[0] << 8 | c[1]);
        for (int u = 0; u < ROOM; u++) for (int v = 1; v < ROOM; v++) {
            boolean wall = u == 0 || u == ROOM - 1 || v == ROOM - 1;
            boolean rim = u == 1 || u == ROOM - 2 || v == ROOM - 2 || v == 1;
            set(at(world, room, u, v, 0), (wall ? Material.STONE_BRICKS : rim ? Material.POLISHED_DIORITE : Material.POLISHED_ANDESITE).createBlockData());
            boolean light = (u == 5 || u == 10) && (v == 5 || v == 10);
            set(at(world, room, u, v, 6), (light ? Material.SEA_LANTERN : Material.SMOOTH_STONE).createBlockData());
            for (int off = 1; off <= 5; off++) {
                Block block = at(world, room, u, v, off);
                if (wall) {
                    boolean pillar = (u == 0 || u == ROOM - 1) && (v == ROOM - 1 || v % 5 == 0) || v == ROOM - 1 && u % 5 == 0;
                    Material m = pillar ? (off == 5 ? Material.CHISELED_QUARTZ_BLOCK : Material.QUARTZ_PILLAR)
                            : off == 5 ? Material.CHISELED_STONE_BRICKS
                            : off >= 3 && off <= 4 ? glass
                            : Material.STONE_BRICKS;
                    set(block, m.createBlockData());
                    continue;
                }
                if (slots.contains((long) u << 8 | v)) {
                    if (off <= 2) {
                        if (block.getType().isAir()) set(block, PLACEHOLDER.createBlockData());
                        continue;
                    }
                    set(block, (off <= 4 ? Material.BOOKSHELF : Material.AIR).createBlockData());
                    continue;
                }
                set(block, roomInside(room, side, u, v, off));
            }
        }
        String[] text = label(room, table);
        for (int u : new int[] {6, 9}) {
            Block s = at(world, room, u, 1, 3);
            sign(world, s.getX(), s.getY(), s.getZ(), inward(side).getOppositeFace(), DyeColor.YELLOW, text);
        }
        for (int c = 0; c < COLUMNS.length; c += 4) {
            int[] col = COLUMNS[c];
            int du = col[0] == 1 ? 1 : col[0] == 14 ? -1 : 0, dv = col[1] == 14 ? -1 : 0;
            Block s = at(world, room, col[0] + du, col[1] + dv, 3);
            BlockFace face = col[0] == 1 ? along(side) : col[0] == 14 ? along(side).getOppositeFace() : inward(side);
            sign(world, s.getX(), s.getY(), s.getZ(), face, DyeColor.WHITE, "Barrels", (c * 2 + 1) + " - " + (c * 2 + 8));
        }
    }
    private static BlockData roomInside(int room, int side, int u, int v, int off) {
        boolean corner = (u == 1 || u == ROOM - 2) && (v == ROOM - 2 || v == ROOM - 3);
        if (corner) return (off <= 4 ? Material.BOOKSHELF : Material.AIR).createBlockData();
        if (off == 1) {
            if ((u == 1 || u == ROOM - 2) && v == 1) return Material.POTTED_FERN.createBlockData();
            if (u == 7 && v == 8) return facing(Material.LECTERN, inward(side));
            if (u == 8 && v == 8) return Material.DARK_OAK_FENCE.createBlockData();
            if (u >= 5 && u <= 10 && v >= 5 && v <= 11) return CARPETS[room % CARPETS.length].createBlockData();
        }
        if (off == 2 && u == 8 && v == 8) return Material.DARK_OAK_PRESSURE_PLATE.createBlockData();
        if (off == 5 && (u == 7 || u == 8) && (v == 3 || v == 12)) return hangingLantern();
        return Material.AIR.createBlockData();
    }
    private void sign(World world, int x, int y, int z, BlockFace face, DyeColor color, String... lines) {
        Block block = world.getBlockAt(x, y, z);
        if (container(block.getType())) return;
        set(block, facing(Material.DARK_OAK_WALL_SIGN, face));
        if (block.getState() instanceof Sign sign) {
            if (changes != null) changes.add(block.getState());
            SignSide front = sign.getSide(Side.FRONT);
            for (int i = 0; i < 4; i++) front.setLine(i, i < lines.length ? lines[i] : "");
            front.setColor(color);
            front.setGlowingText(true);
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
