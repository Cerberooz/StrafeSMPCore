package cerberooz.cerberooz.strafeSMPCore.region;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.BlockFace;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

/** Snapshot-free, bounded decay of player placements selected by WorldGuard. No chunk loads or tickets. */
final class PlayerBuildDecay implements Listener, AutoCloseable {
    private record ChunkId(UUID world, long key) {}
    record Placement(Material material, long deadline) {
        static Placement read(String value) {
            if (value == null) return null;
            int colon = value.indexOf(':');
            if (colon < 1) return null;
            try {
                Material material = Material.matchMaterial(value.substring(0, colon));
                long deadline = Long.parseLong(value.substring(colon + 1));
                return material != null && deadline > 0 ? new Placement(material, deadline) : null;
            } catch (NumberFormatException invalid) { return null; }
        }
        String encode() { return material.name() + ":" + deadline; }
    }

    private final JavaPlugin plugin;
    private final RegionFlags flags;
    private final NamespacedKey marker;
    private final Map<ChunkId, PlacementIndex> chunks = new HashMap<>();
    private final DecaySchedule queue = new DecaySchedule();
    private final BukkitTask task;
    private boolean loadPaused;
    private long ticks, healthySince;

    PlayerBuildDecay(JavaPlugin plugin, RegionFlags flags) {
        this.plugin = plugin;
        this.flags = flags;
        marker = new NamespacedKey(plugin, "wg_player_build_decay");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        for (World world : Bukkit.getWorlds()) for (Chunk chunk : world.getLoadedChunks()) discover(chunk);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
    }

    private static long key(Chunk chunk) { return ((long) chunk.getX() << 32) | (chunk.getZ() & 0xffffffffL); }
    private static RegionStorage.Id id(UUID world) { return new RegionStorage.Id(world, "worldguard-decay"); }
    private static int position(Block block) { return (block.getY() - block.getWorld().getMinHeight()) * 256 + (block.getZ() & 15) * 16 + (block.getX() & 15); }
    private NamespacedKey tag(int position) { return new NamespacedKey(plugin, "rpd_" + position); }
    private static Block block(Chunk chunk, int position) {
        return chunk.getBlock(position & 15, (position >> 8) + chunk.getWorld().getMinHeight(), (position >> 4) & 15);
    }
    private Placement read(Block block) { return Placement.read(block.getChunk().getPersistentDataContainer().get(tag(position(block)), PersistentDataType.STRING)); }

    private void discover(Chunk chunk) {
        if (chunk.getPersistentDataContainer().has(marker, PersistentDataType.BYTE))
            queue.discover(id(chunk.getWorld().getUID()), key(chunk));
    }

    private void track(Block block, Placement placement) {
        Chunk chunk = block.getChunk();
        var data = chunk.getPersistentDataContainer();
        data.set(marker, PersistentDataType.BYTE, (byte) 1);
        data.set(tag(position(block)), PersistentDataType.STRING, placement.encode());
        ChunkId id = new ChunkId(chunk.getWorld().getUID(), key(chunk));
        PlacementIndex index = chunks.get(id);
        if (index != null) index.put(position(block), placement.deadline());
        if (index == null || index.discovering()) queue.discover(id(id.world()), id.key());
        else schedule(id, index);
    }

    void forget(Block block) {
        Chunk chunk = block.getChunk();
        chunk.getPersistentDataContainer().remove(tag(position(block)));
        ChunkId id = new ChunkId(chunk.getWorld().getUID(), key(chunk));
        PlacementIndex index = chunks.get(id);
        if (index != null) {
            index.put(position(block), 0);
            if (!index.discovering()) schedule(id, index);
        }
    }

    private void schedule(ChunkId id, PlacementIndex index) {
        long next = index.firstExpiry();
        if (next == Long.MAX_VALUE) {
            queue.remove(id(id.world()), id.key());
            chunks.remove(id);
        } else queue.put(id(id.world()), id.key(), next);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        List<Block> blocks = event instanceof BlockMultiPlaceEvent multi
                ? multi.getReplacedBlockStates().stream().map(BlockState::getBlock).toList() : List.of(event.getBlockPlaced());
        long now = System.currentTimeMillis();
        for (Block block : blocks) {
            int seconds = flags.decaySeconds(block);
            if (seconds > 0) track(block, new Placement(block.getType(), now + seconds * 1000L));
            else forget(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { forget(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void flowed(BlockFromToEvent event) { forget(event.getToBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(EntityExplodeEvent event) { event.blockList().forEach(this::forget); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(BlockExplodeEvent event) { event.blockList().forEach(this::forget); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void loaded(ChunkLoadEvent event) { discover(event.getChunk()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unloaded(ChunkUnloadEvent event) { unload(new ChunkId(event.getWorld().getUID(), key(event.getChunk()))); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unloaded(WorldUnloadEvent event) {
        UUID world = event.getWorld().getUID();
        chunks.keySet().removeIf(id -> id.world().equals(world));
        queue.removeRegion(id(world));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void piston(BlockPistonExtendEvent event) { move(event.getBlocks(), event.getDirection()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void piston(BlockPistonRetractEvent event) { move(event.getBlocks(), event.getDirection().getOppositeFace()); }
    private void move(List<Block> blocks, BlockFace direction) {
        Map<Block, Placement> moved = new LinkedHashMap<>();
        for (Block block : blocks) {
            Placement placement = read(block);
            if (placement != null && placement.material() == block.getType()) moved.put(block.getRelative(direction), placement);
        }
        blocks.forEach(this::forget);
        moved.forEach(this::track);
    }

    private void unload(ChunkId id) { chunks.remove(id); queue.remove(id(id.world()), id.key()); }

    private void tick() {
        if (queue.size() == 0) return;
        long now = System.currentTimeMillis();
        if (++ticks % 20 == 1) {
            double mspt = Bukkit.getAverageTickTime(), tps = Bukkit.getTPS()[0];
            if (mspt >= 45 || tps < 18.5) { loadPaused = true; healthySince = 0; }
            else if (loadPaused) {
                if (mspt <= 40 && tps >= 19.5) {
                    if (healthySince == 0) healthySince = now;
                    if (now - healthySince >= 5000) loadPaused = false;
                } else healthySince = 0;
            }
        }
        if (loadPaused) return;
        long deadline = System.nanoTime() + 250_000;
        int budget = 32;
        while (budget-- > 0 && System.nanoTime() < deadline) {
            var due = queue.next(null, now);
            if (due == null) return;
            ChunkId id = new ChunkId(due.region().world(), due.chunk());
            World world = Bukkit.getWorld(id.world());
            int x = (int) (id.key() >> 32), z = (int) id.key();
            if (world == null || !world.isChunkLoaded(x, z)) { unload(id); continue; }
            Chunk chunk = world.getChunkAt(x, z);
            PlacementIndex index = chunks.computeIfAbsent(id, ignored -> new PlacementIndex(chunk.getPersistentDataContainer().getKeys().iterator()));
            if (index.discovering()) {
                NamespacedKey key = index.nextKey();
                if (key != null && key.getNamespace().equals(marker.getNamespace()) && key.getKey().startsWith("rpd_")) {
                    try {
                        int position = Integer.parseInt(key.getKey().substring(4));
                        if (position >= 0 && position < (world.getMaxHeight() - world.getMinHeight()) * 256) {
                            Placement placement = Placement.read(chunk.getPersistentDataContainer().get(key, PersistentDataType.STRING));
                            if (placement != null) index.put(position, placement.deadline());
                        }
                    } catch (NumberFormatException ignored) { }
                }
                if (!index.discovering()) schedule(id, index);
                continue;
            }
            PlacementIndex.Entry entry = index.next(null, now);
            if (entry == null) { schedule(id, index); continue; }
            Block live = block(chunk, entry.position());
            Placement placement = read(live);
            if (placement == null || placement.material() != live.getType() || flags.decaySeconds(live) == 0) {
                forget(live);
                continue;
            }
            if (placement.deadline() > now) {
                index.put(entry.position(), placement.deadline());
                schedule(id, index);
                continue;
            }
            if (!erase(live, placement)) {
                index.put(entry.position(), now + 5000);
                schedule(id, index);
            }
        }
    }

    private boolean erase(Block live, Placement placement) {
        if (RegionPlus.nonemptyContainer(live)) return false;
        BlockFace face = RegionPlus.partner(live.getBlockData());
        if (face != null) {
            int x = live.getX() + face.getModX(), z = live.getZ() + face.getModZ();
            if (!live.getWorld().isChunkLoaded(x >> 4, z >> 4)) return false;
            Block other = live.getRelative(face);
            if (other.getType() == live.getType()) {
                Placement pair = read(other);
                if (!placement.equals(pair) || flags.decaySeconds(other) == 0) {
                    // The other half is no longer ours, or its region opted out. Leave the
                    // structure intact rather than retrying this orphaned record forever.
                    forget(live);
                    if (placement.equals(pair)) forget(other);
                    return true;
                }
                if (RegionPlus.nonemptyContainer(other)) return false;
                clear(other);
            }
        }
        clear(live);
        return true;
    }

    private void clear(Block block) {
        forget(block);
        // Invalidate RegionPlus provenance too, so a later restore does not preserve this placement.
        block.getChunk().getPersistentDataContainer().remove(new NamespacedKey(plugin, "rp_" + position(block)));
        block.setType(Material.AIR, false);
    }

    @Override public void close() {
        task.cancel();
        HandlerList.unregisterAll(this);
        chunks.clear();
        queue.clear();
        // Deadlines remain in chunk PDC for restart recovery.
    }
}
