package io.github.minecraftdb;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.Directional;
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
        world.setStorm(false); world.setThundering(false); world.setTime(6000);
        if (!lobbyBuilt) {
            corridor(world, 0);
            sign(world, 2, 65, -5, "MinecraftDB", "VOID LIBRARY", "Tables ->", "Read-only shelves");
            world.setSpawnLocation(4, 65, -3);
            lobbyBuilt = true;
        }
        return world;
    }
    public Location spawn() { return new Location(world(), 4.5, 65, -3.5, 0, 0); }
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
    private void place(World world, int x, int y, int z, Material type) {
        Block block = world.getBlockAt(x, y, z);
        if (block.getType().isAir()) {
            if (changes != null) changes.add(block.getState());
            block.setType(type, false);
        }
    }
    private void corridor(World world, int room) {
        int ox = room * 32;
        for (int x = ox; x < ox + 32; x++) for (int z = -6; z <= 0; z++) {
            place(world, x, 64, z, z == -3 ? Material.POLISHED_ANDESITE : Material.SMOOTH_QUARTZ);
            place(world, x, 70, z, x % 8 == 4 && z == -3 ? Material.SEA_LANTERN : Material.DARK_OAK_PLANKS);
            if (z == -6 || (z == 0 && (x - ox < 13 || x - ox > 17)))
                for (int y = 65; y < 70; y++) place(world, x, y, z, Material.GLASS);
            if ((x == ox || x == ox + 31) && z < 0 && z > -6 && z != -3)
                place(world, x, 65, z, Material.DARK_OAK_FENCE);
            if ((x == ox || x == ox + 31) && z == -3) {
                place(world, x, 65, z, Material.DARK_OAK_FENCE_GATE);
                Block gate = world.getBlockAt(x, 65, z);
                if (gate.getBlockData() instanceof org.bukkit.block.data.type.Gate data) {
                    if (changes != null) changes.add(gate.getState());
                    data.setFacing(BlockFace.EAST); gate.setBlockData(data, false);
                }
            }
        }
    }
    private void buildRoom(World world, int room, String table) {
        if (!built.add(room)) return;
        int ox = room * 32;
        corridor(world, room);
        for (int x = 0; x < 32; x++) for (int z = 0; z <= 28; z++) {
            place(world, ox + x, 64, z, (x + z) % 2 == 0 ? Material.SMOOTH_QUARTZ : Material.POLISHED_ANDESITE);
            place(world, ox + x, 70, z, x % 6 == 3 && z % 6 == 3 ? Material.SEA_LANTERN : Material.DARK_OAK_PLANKS);
            if ((x == 0 || x == 31 || z == 28 || z == 0) && !(z == 0 && x >= 13 && x <= 17))
                for (int y = 65; y < 70; y++) place(world, ox + x, y, z, y == 67 ? Material.GLASS : Material.STONE_BRICKS);
        }
        for (int i = 0; i < CAPACITY; i++) {
            Block pos = position(world, room, i);
            place(world, pos.getX(), 66, pos.getZ(), Material.DARK_OAK_SLAB);
        }
        sign(world, ox + 12, 65, -1, "TABLE " + (room + 1), table.substring(0, Math.min(16, table.length())), table.length() > 16 ? table.substring(16) : "", "64 barrels / 1728");
    }
    private void sign(World world, int x, int y, int z, String... lines) {
        place(world, x, y, z, Material.OAK_SIGN);
        if (world.getBlockAt(x, y, z).getState() instanceof Sign sign) {
            if (changes != null) changes.add(world.getBlockAt(x, y, z).getState());
            org.bukkit.block.data.Rotatable rotation = (org.bukkit.block.data.Rotatable) sign.getBlockData();
            rotation.setRotation(BlockFace.NORTH); sign.setBlockData(rotation);
            for (int i = 0; i < Math.min(4, lines.length); i++) sign.setLine(i, lines[i]);
            sign.setWaxed(true); sign.update();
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
