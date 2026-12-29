package cerberooz.cerberooz.strafeSMPCore.region;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.regions.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.sign.Side;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.world.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.util.*;
import java.util.Comparator;
import java.util.concurrent.*;
import java.util.logging.Level;

import static cerberooz.cerberooz.strafeSMPCore.region.RegionStorage.*;

public final class RegionPlus implements Listener, AutoCloseable {
    // An 800 x 800 selection can span 51 x 51 chunks when it is off the chunk grid.
    static final int MAX_BLOCKS = 800 * 800 * 64, MAX_CHUNKS = 51 * 51;
    static final int MAX_REGIONS = 16, MAX_TOTAL_BLOCKS = MAX_BLOCKS * 2;
    private static final long SECOND = 1000L;
    private static final int AUTO_RESTORE_SECONDS = 30 * 60;
    private static final Set<Material> TALL_PLANTS = Set.of(Material.TALL_GRASS, Material.LARGE_FERN,
            Material.SUNFLOWER, Material.LILAC, Material.ROSE_BUSH, Material.PEONY,
            Material.TALL_SEAGRASS, Material.PITCHER_PLANT);
    private static final Set<Material> CONTAINERS = Set.of(Material.CHEST, Material.TRAPPED_CHEST, Material.BARREL,
            Material.HOPPER, Material.DISPENSER, Material.DROPPER, Material.FURNACE, Material.BLAST_FURNACE,
            Material.SMOKER, Material.BREWING_STAND, Material.CRAFTER, Material.CHISELED_BOOKSHELF,
            Material.DECORATED_POT, Material.JUKEBOX, Material.LECTERN, Material.CAMPFIRE, Material.SOUL_CAMPFIRE);
    private static final List<String> OPTIONS = List.of("enabled", "snapshot", "restore", "queue", "status", "pause", "resume",
            "build", "map-immunity", "auto-restore", "restore-rate");
    private static final Set<String> SWITCHES = Set.of("enabled", "build", "map-immunity", "auto-restore");
    private enum Rate {
        GENTLE(32, 250000), BALANCED(128, 500000), FAST(256, 1000000);
        final int blocks;
        final long nanos;
        Rate(int blocks, long nanos) { this.blocks = blocks; this.nanos = nanos; }
    }
    private enum Work { CAPTURE, FULL, REPAIR }
    private record ChunkId(UUID world, long key) {}
    private static final class Discovery {
        Iterator<NamespacedKey> keys;
        final Set<Region> pending = new HashSet<>();
        boolean started;
    }

    private static final class Region {
        final Id id;
        boolean enabled, paused;
        boolean immunity = true;
        boolean build = true;
        boolean autoRestore;
        int priority;
        final Set<Long> fullPending = new LinkedHashSet<>();
        Rate rate = Rate.BALANCED;
        String revision, geometry, wait = "";
        Map<Long, ChunkIndex> chunks = Map.of();
        List<Long> keys = List.of();
        final Map<Long, Long> dirty = new LinkedHashMap<>();
        final Set<Long> playerDirty = new HashSet<>();
        final Map<Long, Long> editVersions = new HashMap<>();
        long editSequence;
        final Map<Long, Activity> activity = new HashMap<>();
        final Map<Long, Long> retry = new HashMap<>();
        final Map<Long, String> retryReasons = new HashMap<>();
        boolean changed, active;
        Capture capture;
        ProtectedRegion liveShape;
        Region(Id id) { this.id = id; }
        Settings settings() { return settings(revision, geometry, List.copyOf(fullPending), dirty); }
        Settings settings(String revision, String geometry, List<Long> pending, Map<Long, Long> dirty) {
            return new Settings(enabled, paused, immunity, AUTO_RESTORE_SECONDS, rate.name(),
                    revision, geometry, pending, Map.copyOf(dirty), autoRestore, Set.copyOf(playerDirty), build);
        }
    }

    private static final class Activity {
        long windowStart;
        int edits;

        void record(long now) {
            if (now - windowStart >= 120 * SECOND) {
                windowStart = now;
                edits = 0;
            }
            if (edits < 30) edits++;
        }

        long priorityBoost(long now) {
            return now - windowStart < 120 * SECOND ? edits * 2L * SECOND : 0;
        }
    }

    private record Repair(Region region, World world, long key, long priority) {}

    private static final class Capture {
        final String revision = UUID.randomUUID().toString(), geometry;
        final long volume;
        final List<Long> keys;
        final Map<Long, ChunkIndex> chunks = new LinkedHashMap<>();
        boolean cancelled, committing, blitz;
        Capture(String geometry, List<Long> keys, long volume) { this.geometry = geometry; this.keys = keys; this.volume = volume; }
    }

    private static final class Job {
        final Region region;
        final Work work;
        final long key;
        final long editVersion;
        final String revision;
        final Capture capture;
        CompletableFuture<Chunk> load;
        Chunk chunk;
        int cursor;
        int changedBlocks, blockedBlocks;
        final Set<String> blockingRegions = new TreeSet<>();
        int preflight;
        boolean preflightComplete, ownsTicket;
        ChunkSnapshot snapshot;
        final List<RegionStorage.Block> captured = new ArrayList<>();
        CompletableFuture<ChunkIndex> writing;
        CompletableFuture<Palette> reading, partnerReading;
        long partnerKey;
        Palette palette;
        CompletableFuture<Chunk> partnerLoad;
        Job(Region region, Work work, long key, CompletableFuture<Chunk> load) {
            this.region = region; this.work = work; this.key = key; this.load = load;
            revision = region.revision;
            editVersion = region.editVersions.getOrDefault(key, 0L);
            capture = region.capture;
        }
    }

    private final StrafeSMPCore plugin;
    private final Messages messages;
    private final RegionFlags flags;
    private final RegionStorage storage;
    private final ExecutorService disk = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Strafe-RegionPlus");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<Id, Region> regions = new LinkedHashMap<>();
    private final Map<ChunkId, List<Region>> index = new HashMap<>();
    private final Map<ChunkId, Discovery> discoveries = new LinkedHashMap<>();
    private Set<String> recoveryTargets = Set.of();
    private final CompletableFuture<List<Saved>> startup;
    private CompletableFuture<Void> saving;
    private final BukkitTask ticker;
    private Job job;
    private final Map<Id, Job> suspendedCaptures = new HashMap<>();
    private boolean loaded, loadPaused;
    private volatile boolean closed;
    private long healthySince, ticks;
    private int roundRobin;
    private final Map<UUID, String> confirmations = new HashMap<>();

    public static RegionPlus start(StrafeSMPCore plugin, Messages messages) {
        if (!Bukkit.getPluginManager().isPluginEnabled("WorldGuard")) return null;
        return new RegionPlus(plugin, messages);
    }

    private RegionPlus(StrafeSMPCore plugin, Messages messages) {
        this.plugin = plugin;
        this.messages = messages;
        this.flags = plugin.getRegionFlags();
        storage = new RegionStorage(plugin.getDataFolder().toPath().resolve("region-plus"));
        startup = CompletableFuture.supplyAsync(() -> {
            try { return storage.load(); }
            catch (Exception error) { throw new CompletionException(error); }
        }, disk);
        startup.exceptionally(error -> { plugin.getLogger().log(Level.SEVERE, "Could not load RegionPlus", error); return null; });
        Bukkit.getPluginManager().registerEvents(this, plugin);
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
    }

    private boolean enabled() {
        return !closed && plugin.getConfig().getBoolean("modules.region-plus.enabled", true)
                && Bukkit.getPluginManager().isPluginEnabled("WorldGuard");
    }

    public void reload() {
        if (!loaded) return;
        if (!enabled()) for (Region r : regions.values()) cancelCapture(r);
        reindex();
    }

    private Map<String, ProtectedRegion> worldRegions(World world) {
        var manager = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));
        return manager == null ? Map.of() : manager.getRegions();
    }

    private ProtectedRegion shape(Region region) {
        World world = Bukkit.getWorld(region.id.world());
        if (world == null) return null;
        var manager = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));
        return manager == null ? null : manager.getRegion(region.id.region());
    }

    private static String geometry(ProtectedRegion shape) {
        return shape.getType() + ":" + shape.getMinimumPoint() + ":" + shape.getMaximumPoint() + ":" + shape.getPoints();
    }

    private void validate(Region region, ProtectedRegion shape) {
        if (!region.id.region().matches("[a-z0-9_+'-]{1,100}")) throw new IllegalArgumentException("Unsupported region ID.");
        if (!(shape instanceof ProtectedCuboidRegion || shape instanceof ProtectedPolygonalRegion)
                || region.id.region().equals("__global__")) throw new IllegalArgumentException("Select a bounded WorldGuard region.");
        World world = Bukkit.getWorld(region.id.world());
        var min = shape.getMinimumPoint();
        var max = shape.getMaximumPoint();
        if (world == null || min.y() < world.getMinHeight() || max.y() >= world.getMaxHeight())
            throw new IllegalArgumentException("Region bounds exceed world height.");
        validateSize(min, max);
        if (plugin.getBattles() != null && plugin.getBattles().arenaCells().overlapsRegion(world.getUID(), min.x(), min.z(), max.x(), max.z()))
            throw new IllegalArgumentException("Overlaps managed duel cells.");
    }

    static long validateSize(BlockVector3 min, BlockVector3 max) {
        long chunkWidth = (long) (max.x() >> 4) - (min.x() >> 4) + 1;
        long chunkDepth = (long) (max.z() >> 4) - (min.z() >> 4) + 1;
        if (chunkWidth * chunkDepth > MAX_CHUNKS)
            throw new IllegalArgumentException("Region exceeds " + MAX_CHUNKS + " chunks.");
        long width = (long) max.x() - min.x() + 1, depth = (long) max.z() - min.z() + 1;
        long height = (long) max.y() - min.y() + 1;
        if (height > MAX_BLOCKS / (width * depth))
            throw new IllegalArgumentException(String.format(Locale.US, "Region bounds exceed %,d block positions.", MAX_BLOCKS));
        return width * depth * height;
    }

    private static List<Long> chunkKeys(BlockVector3 min, BlockVector3 max) {
        List<Long> chunks = new ArrayList<>();
        for (int x = min.x() >> 4; x <= max.x() >> 4; x++)
            for (int z = min.z() >> 4; z <= max.z() >> 4; z++) chunks.add(chunkKey(x, z));
        return List.copyOf(chunks);
    }

    private void reindex() {
        Map<Id, Integer> previousPriorities = new HashMap<>();
        for (Region r : regions.values()) if (r.active) previousPriorities.put(r.id, r.priority);
        index.clear();
        for (Region region : regions.values()) {
            region.active = false;
            if (!enabled() || !region.enabled) {
                continue;
            }
            ProtectedRegion shape = shape(region);
            if (shape == null || region.revision != null && !Objects.equals(region.geometry, geometry(shape))) {
                region.wait = "Region changed or unavailable. Capture a new snapshot if its shape changed.";
                continue;
            }
            try { validate(region, shape); }
            catch (IllegalArgumentException error) {
                region.wait = error.getMessage();
                continue;
            }
            region.liveShape = shape;
            if (region.revision == null) region.keys = chunkKeys(shape.getMinimumPoint(), shape.getMaximumPoint());
            region.active = true;
            region.priority = shape.getPriority();
            for (long key : region.keys) {
                index.computeIfAbsent(new ChunkId(region.id.world(), key), ignored -> new ArrayList<>()).add(region);
            }
        }
        Comparator<Region> precedence = Comparator.comparingInt((Region r) -> r.priority).reversed()
                .thenComparing(r -> r.id.region());
        for (List<Region> candidates : index.values()) candidates.sort(precedence);
        Map<Id, Integer> currentPriorities = new HashMap<>();
        for (Region r : regions.values()) if (r.active) currentPriorities.put(r.id, r.priority);
        if (!previousPriorities.equals(currentPriorities)) {
            for (Region r : regions.values()) {
                if (!r.active) continue;
                reconcile(r);
            }
        }
        if (job != null && (!enabled() || !job.region.enabled || job.work != Work.CAPTURE && !job.region.active))
            stopJob();
        Set<String> targets = new HashSet<>();
        for (Region r : regions.values()) if (r.active && r.autoRestore && r.revision != null)
            targets.add(r.id + "/" + r.revision + "/" + r.priority);
        if (!Objects.equals(targets, recoveryTargets)) {
            recoveryTargets = targets;
            discoveries.clear();
            if (!targets.isEmpty()) for (World world : Bukkit.getWorlds())
                for (Chunk chunk : world.getLoadedChunks()) discover(chunk);
        }
    }

    private void tick() {
        if (closed) return;
        ticks++;
        if (!loaded) {
            if (!startup.isDone() || startup.isCompletedExceptionally()) return;
            for (Saved saved : startup.join()) {
                Settings s = saved.settings();
                Region r = new Region(saved.id());
                r.enabled = s.enabled(); r.paused = s.paused();
                r.immunity = s.immunity();
                r.build = s.buildEnabled();
                r.autoRestore = s.revision() != null && s.autoRestoreEnabled();
                r.rate = Rate.valueOf(s.rate());
                r.revision = s.revision(); r.geometry = s.geometry(); r.fullPending.addAll(s.fullPending());
                r.chunks = saved.chunks(); r.keys = List.copyOf(r.chunks.keySet());
                if (r.autoRestore) {
                    if (s.playerDirty() != null) r.playerDirty.addAll(s.playerDirty());
                    r.dirty.putAll(s.dirty());
                    r.dirty.keySet().retainAll(r.playerDirty);

                }
                if (r.enabled) reconcile(r);
                regions.put(r.id, r);
            }
            loaded = true;
            reindex();
        }
        if (ticks % 20 == 0) { reindex(); persist(); refreshOpenStatus(); }
        if (job != null && job.writing != null) {
            if (!job.writing.isDone()) return;
            finishCaptureChunk();
            return;
        }
        if (!enabled()) { stopJob(); return; }
        if (job != null && job.region.paused) yieldPausedJob();
        if (regions.values().stream().noneMatch(r -> r.enabled && !r.paused)) return;
        double mspt = Bukkit.getAverageTickTime();
        double tps = Bukkit.getTPS()[0];
        long now = System.currentTimeMillis();
        if (mspt >= 45 || tps < 18.5) { loadPaused = true; healthySince = 0; }
        if (loadPaused) {
            if (mspt <= 40 && tps >= 19.5) {
                if (healthySince == 0) healthySince = now;
                if (now - healthySince >= 5000) loadPaused = false;
            } else healthySince = 0;
        }
        if (loadPaused && !blitzJob(job)) {
            if (!hasBlitzCapture()) {
                pauseJob();
                return;
            }
            if (job != null && job.writing == null) yieldPausedJob();
        }
        if (!loadPaused) recoverDirtyChunks(now);
        if (job == null) { if (ticks % 5 == 0 || hasBlitzCapture()) schedule(now); return; }
        try { advance(now); }
        catch (RuntimeException error) {
            Job failed = job;
            plugin.getLogger().log(Level.WARNING, "RegionPlus terrain job failed", error);
            if (failed != null) failJob(failed, "Terrain job failed. See console.");
        }
    }

    private static boolean blitzJob(Job job) {
        return job != null && job.work == Work.CAPTURE && job.capture != null && job.capture.blitz;
    }

    private boolean hasBlitzCapture() {
        return regions.values().stream().anyMatch(region -> region.enabled && !region.paused
                && region.capture != null && region.capture.blitz);
    }

    private void reconcile(Region region) {
        // Loading or enabling a region is not evidence that its terrain was edited.
        region.dirty.keySet().retainAll(region.playerDirty);
    }

    private void schedule(long now) {
        if (regions.isEmpty()) return;
        List<Region> list = List.copyOf(regions.values());
        for (int i = 0; i < list.size(); i++) {
            Region r = list.get(Math.floorMod(roundRobin++, list.size()));
            if (!r.enabled || r.paused) continue;
            if (loadPaused && (r.capture == null || !r.capture.blitz)) continue;
            World world = Bukkit.getWorld(r.id.world());
            if (world == null) continue;
            if (r.capture != null && !r.capture.committing) {
                long key = r.capture.keys.get(r.capture.chunks.size());
                startJob(world, r, Work.CAPTURE, key);
                return;
            }
            if (!r.active || r.capture != null || r.fullPending.isEmpty() && r.dirty.isEmpty()) continue;
            for (long key : r.fullPending) {
                if (r.retry.getOrDefault(key, 0L) <= now) { startJob(world, r, Work.FULL, key); return; }
            }
            Repair repair = nextRepair(r, world, now, null);
            if (repair != null) {
                for (Region other : list) {
                    if (other == r || !other.enabled || !other.active || other.paused || other.capture != null || other.dirty.isEmpty()) continue;
                    World otherWorld = Bukkit.getWorld(other.id.world());
                    if (otherWorld == null) continue;
                    repair = nextRepair(other, otherWorld, now, repair);
                }
                startJob(repair.world(), repair.region(), Work.REPAIR, repair.key());
                return;
            }
        }
    }

    private Repair nextRepair(Region r, World world, long now, Repair best) {
        if (!r.autoRestore || r.revision == null) return best;
        Set<Long> nearby = nearbyChunks(world);
        for (var entry : r.dirty.entrySet()) {
            long key = entry.getKey();
            long wait = now - entry.getValue();
            if (r.fullPending.contains(key) || wait < AUTO_RESTORE_SECONDS * SECOND && nearby.contains(key)
                    || r.retry.getOrDefault(key, 0L) > now) continue;
            Activity activity = r.activity.get(key);
            long priority = wait + (activity == null ? 0 : activity.priorityBoost(now));
            if (best == null || priority > best.priority()) best = new Repair(r, world, key, priority);
        }
        return best;
    }

    private static Set<Long> nearbyChunks(World world) {
        Set<Long> result = new HashSet<>();
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            int x = at.getBlockX() >> 4, z = at.getBlockZ() >> 4;
            for (int dx = -1; dx <= 1; dx++)
                for (int dz = -1; dz <= 1; dz++) result.add(chunkKey(x + dx, z + dz));
        }
        return result;
    }

    private static boolean occupied(World world, long key) {
        int x = cx(key), z = cz(key);
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            if (Math.abs((at.getBlockX() >> 4) - x) <= 1 && Math.abs((at.getBlockZ() >> 4) - z) <= 1) return true;
        }
        return false;
    }

    private void startJob(World world, Region r, Work work, long key) {
        r.wait = "";
        r.retryReasons.remove(key);
        try {
            Job suspended = work == Work.CAPTURE ? suspendedCaptures.remove(r.id) : null;
            if (suspended != null && suspended.capture == r.capture && suspended.key == key) {
                job = suspended;
                if (!job.load.isDone() || job.load.isCancelled() || job.load.isCompletedExceptionally()
                        || job.load.getNow(null) == null || !job.load.getNow(null).isLoaded()) requestChunk(job, world);
            } else {
                job = new Job(r, work, key, new CompletableFuture<>());
                requestChunk(job, world);
            }
            if ((work == Work.FULL || work == Work.REPAIR) && r.revision != null)
                job.reading = readSnapshot(r.id, job.revision, key);
        } catch (RuntimeException error) {
            r.wait = "Could not request chunk";
            r.retry.put(key, System.currentTimeMillis() + 5000);
            r.retryReasons.put(key, r.wait);
            if (work == Work.CAPTURE) cancelCapture(r);
        }
    }

    private void requestChunk(Job requested, World world) {
        CompletableFuture<Chunk> ready = new CompletableFuture<>();
        requested.load = ready;
        world.getChunkAtAsync(cx(requested.key), cz(requested.key), false, false)
                .orTimeout(15, TimeUnit.SECONDS).whenComplete((chunk, error) -> {
                    Runnable completed = () -> acceptChunk(requested, ready, chunk, error);
                    if (Bukkit.isPrimaryThread()) completed.run();
                    else if (!closed && plugin.isEnabled()) {
                        try { Bukkit.getScheduler().runTask(plugin, completed); }
                        catch (org.bukkit.plugin.IllegalPluginAccessException stopped) {
                            ready.completeExceptionally(stopped);
                        }
                    }
                });
    }

    private void acceptChunk(Job requested, CompletableFuture<Chunk> ready, Chunk chunk, Throwable error) {
        if (closed || job != requested || requested.load != ready || ready.isCancelled()) return;
        if (error != null) { ready.completeExceptionally(error); return; }
        if (chunk == null) { ready.complete(null); return; }
        // Pin in the load-completion callback, before the server can unload this remote
        // chunk between async completion and the next RegionPlus tick.
        if (enabled() && requested.region.enabled && !requested.region.paused && (!loadPaused || blitzJob(requested))) {
            requested.ownsTicket = chunk.addPluginChunkTicket(plugin);
            requested.chunk = chunk;
        }
        ready.complete(chunk);
    }

    private void advance(long now) {
        Job j = job;
        Region r = j.region;
        ProtectedRegion shape = shape(r);
        String expected = j.work == Work.CAPTURE ? j.capture.geometry : r.revision == null ? geometry(r.liveShape) : r.geometry;
        if (shape == null || !Objects.equals(expected, geometry(shape))) {
            if (j.work == Work.CAPTURE) cancelCapture(r);
            r.wait = "Region geometry changed";
            stopJob(); reindex(); return;
        }
        if (j.work != Work.CAPTURE && !Objects.equals(j.revision, r.revision)) {
            stopJob();
            return;
        }
        if (!j.load.isDone()) return;
        if (j.load.isCompletedExceptionally() || j.load.getNow(null) == null) {
            failJob(j, "Chunk unavailable or not generated");
            return;
        }
        Chunk chunk = j.load.getNow(null);
        if (j.work == Work.REPAIR && now - r.dirty.getOrDefault(j.key, now) < AUTO_RESTORE_SECONDS * SECOND
                && occupied(chunk.getWorld(), j.key)) {
            r.wait = "Player returned; waiting until 30 minutes after the first edit";
            stopJob(); return;
        }
        if (j.reading != null && j.palette == null) {
            if (!j.reading.isDone()) return;
            j.palette = j.reading.join();
        }
        if (!chunk.isLoaded()) {
            releaseTicket(j);
            requestChunk(j, chunk.getWorld());
            return;
        }
        if (j.chunk == null) {
            j.ownsTicket = chunk.addPluginChunkTicket(plugin);
            j.chunk = chunk;
        }
        long deadline = System.nanoTime() + r.rate.nanos;
        if (j.work == Work.CAPTURE) {
            if (j.snapshot == null) j.snapshot = chunk.getChunkSnapshot(false, false, false);
            int min = shape.getMinimumPoint().y(), max = shape.getMaximumPoint().y();
            int count = (max - min + 1) * 256;
            int budget = r.rate.blocks;
            while (j.cursor < count && (j.capture.blitz || budget-- > 0 && System.nanoTime() < deadline)) {
                int index = (min - chunk.getWorld().getMinHeight()) * 256 + j.cursor++;
                org.bukkit.block.Block block = block(chunk, index);
                if (shape.contains(BlockVector3.at(block.getX(), block.getY(), block.getZ()))) j.captured.add(captureDecoration(block, index));
            }
            if (j.cursor == count) {
                releaseTicket(j);
                List<RegionStorage.Block> data = List.copyOf(j.captured);
                ChunkSnapshot snapshot = j.snapshot;
                int minHeight = chunk.getWorld().getMinHeight();
                j.writing = CompletableFuture.supplyAsync(() -> {
                    List<RegionStorage.Block> captured = new ArrayList<>(data.size());
                    for (RegionStorage.Block decoration : data) {
                        int index = decoration.index();
                        String blockData = snapshot.getBlockData(index & 15, (index >> 8) + minHeight, (index >> 4) & 15).getAsString();
                        captured.add(new RegionStorage.Block(index, blockData, decoration.front(), decoration.back(), decoration.banner()));
                    }
                    try { return storage.chunk(r.id, j.capture.revision, j.key, captured); }
                    catch (Exception error) { throw new CompletionException(error); }
                }, disk);
            }
            return;
        }
        restore(j, now, deadline);
    }

    private static RegionStorage.Block captureDecoration(org.bukkit.block.Block block, int index) {
        List<String> front = null, back = null, banner = null;
        String material = block.getType().name();
        if (material.endsWith("_SIGN") && block.getState() instanceof Sign sign) {
            front = List.of(sign.getSide(Side.FRONT).getLines());
            back = List.of(sign.getSide(Side.BACK).getLines());
        } else if (material.endsWith("_BANNER") && block.getState() instanceof Banner flag) {
            banner = flag.getPatterns().stream().map(pattern -> pattern.getColor().name() + "/" + pattern.getPattern().getKey()).toList();
        }
        return new RegionStorage.Block(index, null, front, back, banner);
    }

    private void finishCaptureChunk() {
        Job j = job;
        Region r = j.region;
        job = null;
        if (j.writing.isCompletedExceptionally()) {
            try { j.writing.join(); }
            catch (CompletionException error) { plugin.getLogger().log(Level.WARNING, "Could not write RegionPlus snapshot", error.getCause()); }
            failJob(j, "Could not write snapshot");
            return;
        }
        Capture c = j.capture;
        if (c.cancelled || r.capture != c) return;
        c.chunks.put(j.key, j.writing.join());
        if (c.chunks.size() < c.keys.size()) return;
        c.committing = true;
        String previous = r.revision;
        Settings candidate = r.settings(c.revision, c.geometry, List.of(), Map.of());
        Settings next = new Settings(candidate.enabled(), candidate.paused(), candidate.immunity(), candidate.delay(),
                candidate.rate(), candidate.revision(), candidate.geometry(), candidate.fullPending(), candidate.dirty(),
                candidate.autoRestore(), Set.of(), candidate.build());
        submit(() -> storage.save(r.id, next)).whenComplete((ignored, error) -> {
            if (!closed && plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                if (closed || r.capture != c) return;
                r.capture = null;
                if (error != null) { r.wait = "Could not commit snapshot"; return; }
                r.revision = c.revision; r.geometry = c.geometry;
                r.chunks = Map.copyOf(c.chunks); r.keys = c.keys;
                r.fullPending.clear(); r.dirty.clear(); r.playerDirty.clear(); r.editVersions.clear(); r.activity.clear();
                r.retry.clear(); r.retryReasons.clear();
                if (r.enabled) reconcile(r);
                r.changed = true;
                reindex();
                submit(() -> storage.discard(r.id, previous));
            });
        });
    }

    private void restore(Job j, long now, long deadline) {
        Region r = j.region;
        Palette blocks = j.palette;
        int blockCount = blocks == null ? 0 : blocks.size();
        int budget = r.rate.blocks;
        while (!j.preflightComplete && j.preflight < blockCount && budget > 0 && System.nanoTime() < deadline) {
            budget--;
            RegionStorage.Block saved = blocks.get(j.preflight++);
            org.bukkit.block.Block live = block(j.chunk, saved.index());
            if (at(live) == r && shouldReplace(j, placed(r, live), now) && !matches(live, saved) && nonemptyContainer(live)) {
                failJob(j, "Waiting for a nonempty container to be cleared");
                return;
            }
        }
        j.preflightComplete = j.preflight == blockCount;
        if (!j.preflightComplete) return;
        boolean complete = false;
        while (budget-- > 0 && System.nanoTime() < deadline) {
            if (j.cursor >= blockCount) {
                complete = true;
                break;
            }
            RegionStorage.Block saved = blocks.get(j.cursor);
            org.bukkit.block.Block live = block(j.chunk, saved.index());
            Region owner = at(live);
            if (owner != r) {
                if (!matches(live, saved)) {
                    j.blockedBlocks++;
                    j.blockingRegions.add(owner == null ? "no active region" : owner.id.region());
                }
                j.cursor++;
                continue;
            }
            Placement placed = placed(r, live);
            if (!shouldReplace(j, placed, now)) { j.cursor++; continue; }
            if (!matches(live, saved)) {
                if (nonemptyContainer(live)) {
                    failJob(j, "Waiting for a nonempty container to be cleared");
                    return;
                }
                var target = Bukkit.createBlockData(saved.data());
                BlockFace paired = partner(target);
                if (paired == null) paired = partner(live.getBlockData());
                if (paired != null) {
                    int x = live.getX() + paired.getModX(), z = live.getZ() + paired.getModZ();
                    int y = live.getY() + paired.getModY();
                    if (!r.keys.contains(chunkKey(x >> 4, z >> 4))
                            || y < live.getWorld().getMinHeight() || y >= live.getWorld().getMaxHeight()) {
                        failJob(j, "Paired block crosses the region boundary");
                        return;
                    }
                    if (!live.getWorld().isChunkLoaded(x >> 4, z >> 4)) {
                        deferPartner(j, x >> 4, z >> 4);
                        return;
                    }
                    org.bukkit.block.Block other = live.getRelative(paired);
                    j.partnerLoad = null;
                    long otherKey = key(other);
                    Palette otherPalette = blocks;
                    if (blocks != null && otherKey != j.key) {
                        if (j.partnerReading == null || j.partnerKey != otherKey) {
                            if (j.partnerReading != null) j.partnerReading.cancel(false);
                            j.partnerKey = otherKey;
                            j.partnerReading = readSnapshot(r.id, j.revision, otherKey);
                        }
                        if (!j.partnerReading.isDone()) return;
                        otherPalette = j.partnerReading.join();
                    }
                    RegionStorage.Block otherSaved = otherPalette == null ? airBaseline(index(other)) : otherPalette.find(index(other));
                    if (otherSaved == null || at(other) != r) {
                        failJob(j, "Paired block crosses the region boundary");
                        return;
                    }
                    if (!matches(other, otherSaved)) {
                        if (budget <= 0) return;
                        if (nonemptyContainer(other) || !shouldReplace(j, placed(r, other), now)) {
                            failJob(j, "Waiting for a paired block to become safe to restore");
                            return;
                        }
                        other.setBlockData(Bukkit.createBlockData(otherSaved.data()), false);
                        if (!matches(other, otherSaved)) {
                            failJob(j, "Paired block did not match the snapshot after restoration");
                            return;
                        }
                        j.changedBlocks++;
                        decorate(other, otherSaved);
                        removePlacement(other);
                        budget--;
                    }
                }
                live.setBlockData(target, false);
                if (!matches(live, saved)) {
                    failJob(j, "Block did not match the snapshot after restoration");
                    return;
                }
                j.changedBlocks++;
                decorate(live, saved);
            } else if (decorationChanged(live, saved)) {
                decorate(live, saved);
            }
            if (placed != null) removePlacement(live);
            j.cursor++;
        }
        if (!complete) return;
        if (j.blockedBlocks > 0) {
            failJob(j, j.blockedBlocks + " changed blocks have different region ownership (overlapping region or inactive index): "
                    + String.join(", ", j.blockingRegions));
            return;
        }
        if (j.work == Work.FULL) plugin.getLogger().info("RegionPlus chunk reset completed"
                + " (region=" + r.id.region() + ", world=" + r.id.world() + ", chunk=" + cx(j.key) + "," + cz(j.key)
                + ", snapshot=" + j.revision + ", checked=" + j.cursor + ", changed=" + j.changedBlocks + ").");
        if (j.work == Work.FULL) r.fullPending.remove(j.key);
        if ((j.work == Work.FULL || j.work == Work.REPAIR)
                && r.editVersions.getOrDefault(j.key, 0L) == j.editVersion) {
            journal(j.chunk, r, 0);
            r.dirty.remove(j.key);
            r.playerDirty.remove(j.key);
            r.editVersions.remove(j.key);
        }
        r.retry.remove(j.key);
        r.retryReasons.remove(j.key);
        r.changed = true;
        stopJob();
    }

    private static RegionStorage.Block airBaseline(int index) {
        return new RegionStorage.Block(index, "minecraft:air", null, null, null);
    }

    private CompletableFuture<Palette> readSnapshot(Id id, String revision, long key) {
        return CompletableFuture.supplyAsync(() -> {
            try { return storage.readChunk(id, revision, key); }
            catch (IOException error) { throw new CompletionException(error); }
        }, disk);
    }

    private void deferPartner(Job j, int x, int z) {
        if (j.partnerLoad == null) {
            j.partnerLoad = j.chunk.getWorld().getChunkAtAsync(x, z, false, false).orTimeout(15, TimeUnit.SECONDS);
        } else if (j.partnerLoad.isDone()) {
            failJob(j, "Paired block chunk unavailable");
        }
    }

    static BlockFace partner(org.bukkit.block.data.BlockData data) {
        if (data instanceof Bed bed) return bed.getPart() == Bed.Part.FOOT
                ? bed.getFacing() : bed.getFacing().getOppositeFace();
        if (data instanceof Bisected halves && (data instanceof Door || TALL_PLANTS.contains(data.getMaterial())))
            return halves.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN;
        return null;
    }

    private static boolean shouldReplace(Job job, Placement placed, long now) {
        return job.work == Work.FULL || job.work == Work.REPAIR;
    }

    static boolean nonemptyContainer(org.bukkit.block.Block block) {
        Material type = block.getType();
        if (!type.name().endsWith("SHULKER_BOX") && !CONTAINERS.contains(type)) return false;
        BlockState state = block.getState(false);
        if (state instanceof org.bukkit.inventory.InventoryHolder holder) return !holder.getInventory().isEmpty();
        if (state instanceof Jukebox jukebox) return jukebox.hasRecord();
        if (state instanceof Campfire fire) {
            for (int slot = 0; slot < fire.getSize(); slot++) if (fire.getItem(slot) != null) return true;
        }
        return false;
    }

    private static boolean decorationChanged(org.bukkit.block.Block block, RegionStorage.Block saved) {
        if (saved.front() == null && saved.banner() == null) return false;
        RegionStorage.Block current = captureDecoration(block, saved.index());
        return !Objects.equals(current.front(), saved.front()) || !Objects.equals(current.back(), saved.back())
                || !Objects.equals(current.banner(), saved.banner());
    }

    private static boolean matches(org.bukkit.block.Block live, RegionStorage.Block saved) {
        return live.getBlockData().getAsString().equals(saved.data());
    }

    private static void decorate(org.bukkit.block.Block block, RegionStorage.Block saved) {
        if (saved.front() != null && block.getState() instanceof Sign sign) {
            for (int i = 0; i < 4; i++) {
                sign.getSide(Side.FRONT).setLine(i, saved.front().get(i));
                sign.getSide(Side.BACK).setLine(i, saved.back().get(i));
            }
            sign.update(false, false);
        } else if (saved.banner() != null && block.getState() instanceof Banner flag) {
            List<Pattern> patterns = new ArrayList<>();
            for (String value : saved.banner()) {
                String[] split = value.split("/", 2);
                var type = Registry.BANNER_PATTERN.get(NamespacedKey.fromString(split[1]));
                if (type != null) patterns.add(new Pattern(DyeColor.valueOf(split[0]), type));
            }
            flag.setPatterns(patterns);
            flag.update(false, false);
        }
    }

    private void failJob(Job j, String message) {
        j.region.wait = message;
        j.region.retry.put(j.key, System.currentTimeMillis() + 5000);
        j.region.retryReasons.put(j.key, message);
        if (j.work == Work.CAPTURE) cancelCapture(j.region);
        stopJob();
    }

    private void releaseTicket(Job j) {
        if (j.chunk != null) {
            if (j.ownsTicket) j.chunk.removePluginChunkTicket(plugin);
            j.ownsTicket = false;
            j.chunk = null;
        }
    }

    private void yieldPausedJob() {
        if (job == null || job.writing != null) return;
        if (job.work != Work.CAPTURE) {
            stopJob();
            return;
        }
        pauseJob();
        suspendedCaptures.put(job.region.id, job);
        job = null;
    }

    private void pauseJob() {
        if (job == null) return;
        releaseTicket(job);
        // Capture cursor, immutable snapshot and collected decoration stay available for resume.
        // Restore work is also revalidated by advance() before the next write.
    }

    private void stopJob() {
        if (job == null) return;
        releaseTicket(job);
        if (job.writing != null) return;
        if (!job.load.isDone()) job.load.cancel(false);
        if (job.partnerLoad != null && !job.partnerLoad.isDone()) job.partnerLoad.cancel(false);
        if (job.reading != null) job.reading.cancel(false);
        if (job.partnerReading != null) job.partnerReading.cancel(false);
        job = null;
    }

    private void cancelCapture(Region r) {
        Capture c = r.capture;
        if (c == null || c.committing) return;
        c.cancelled = true;
        suspendedCaptures.remove(r.id);
        r.capture = null;
        submit(() -> storage.discard(r.id, c.revision));
    }

    @FunctionalInterface private interface DiskAction { void run() throws Exception; }
    private CompletableFuture<Void> submit(DiskAction action) {
        return CompletableFuture.runAsync(() -> {
            try { action.run(); }
            catch (Exception error) {
                plugin.getLogger().log(Level.WARNING, "RegionPlus storage operation failed", error);
                throw new CompletionException(error);
            }
        }, disk);
    }

    private void persist() {
        if (saving != null && !saving.isDone()) return;
        if (saving != null && saving.isCompletedExceptionally()) {
            for (Region r : regions.values()) r.changed = true;
        }
        Map<Id, Settings> pending = new LinkedHashMap<>();
        for (Region r : regions.values()) {
            if (!r.changed || r.capture != null && r.capture.committing) continue;
            pending.put(r.id, r.settings());
            r.changed = false;
        }
        if (pending.isEmpty()) return;
        saving = submit(() -> { for (var entry : pending.entrySet()) storage.save(entry.getKey(), entry.getValue()); });
    }

    private static long chunkKey(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    private static int cx(long key) { return (int) (key >> 32); }
    private static int cz(long key) { return (int) key; }
    private static long key(org.bukkit.block.Block block) { return chunkKey(block.getX() >> 4, block.getZ() >> 4); }
    private static int index(org.bukkit.block.Block block) {
        return (block.getY() - block.getWorld().getMinHeight()) * 256 + (block.getZ() & 15) * 16 + (block.getX() & 15);
    }
    private static org.bukkit.block.Block block(Chunk chunk, int index) {
        return chunk.getBlock(index & 15, (index >> 8) + chunk.getWorld().getMinHeight(), (index >> 4) & 15);
    }

    private record Placement(String revision, Material material, long deadline) {}
    private NamespacedKey placementKey(org.bukkit.block.Block block) {
        return new NamespacedKey(plugin, "rp_" + index(block));
    }
    private Placement placement(org.bukkit.block.Block block, Material material) {
        String encoded = block.getChunk().getPersistentDataContainer().get(placementKey(block), PersistentDataType.STRING);
        if (encoded == null) return null;
        String[] parts = encoded.split(":", 3);
        if (parts.length != 3) return null;
        Material type = Material.matchMaterial(parts[1]);
        if (type != material) return null;
        try { return new Placement(parts[0], type, Long.parseLong(parts[2])); }
        catch (NumberFormatException ignored) { return null; }
    }
    private void removePlacement(org.bukkit.block.Block block) {
        block.getChunk().getPersistentDataContainer().remove(placementKey(block));
        if (flags != null) flags.forgetPlacement(block);
    }

    private NamespacedKey journalKey(Region r) {
        return new NamespacedKey(plugin, "rp_dirty_" + UUID.nameUUIDFromBytes(
                (r.id.world() + "/" + r.id.region()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** Persist queue evidence alongside the actual chunk, independently of the JSON save worker. */
    private void journal(Chunk chunk, Region r, long firstEdit) {
        chunk.getPersistentDataContainer().set(journalKey(r), PersistentDataType.STRING, r.revision + ":" + firstEdit);
    }

    private void discover(Chunk chunk) {
        ChunkId id = new ChunkId(chunk.getWorld().getUID(), chunkKey(chunk.getX(), chunk.getZ()));
        if (index.getOrDefault(id, List.of()).stream().anyMatch(r -> r.active && r.autoRestore && r.revision != null))
            discoveries.putIfAbsent(id, new Discovery());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void chunkLoaded(ChunkLoadEvent event) { if (loaded) discover(event.getChunk()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void chunkUnloaded(ChunkUnloadEvent event) {
        discoveries.remove(new ChunkId(event.getWorld().getUID(), chunkKey(event.getChunk().getX(), event.getChunk().getZ())));
    }

    private void recover(Region r, Chunk chunk, long key, long firstEdit, long now) {
        long timestamp = Math.min(firstEdit, now);
        Long previous = r.dirty.get(key);
        boolean changed = r.playerDirty.add(key) || previous == null || timestamp < previous;
        if (previous != null) timestamp = Math.min(timestamp, previous);
        r.dirty.put(key, timestamp);
        journal(chunk, r, timestamp);
        if (changed) { r.editVersions.put(key, ++r.editSequence); r.changed = true; }
    }

    /** Read only saved placement metadata in loaded chunks; never scan terrain or load chunks. */
    private void recoverDirtyChunks(long now) {
        long deadline = System.nanoTime() + 250_000;
        for (int steps = 0; steps < 32 && !discoveries.isEmpty() && System.nanoTime() < deadline; steps++) {
            var iterator = discoveries.entrySet().iterator();
            var entry = iterator.next();ChunkId id = entry.getKey();Discovery d = entry.getValue();
            iterator.remove();
            World world = Bukkit.getWorld(id.world());
            if (world == null || !world.isChunkLoaded(cx(id.key()), cz(id.key()))) continue;
            Chunk chunk = world.getChunkAt(cx(id.key()), cz(id.key()));
            if (!d.started) {
                d.started = true;
                for (Region r : index.getOrDefault(id, List.of())) {
                    if (!r.active || !r.autoRestore || r.revision == null) continue;
                    String value = chunk.getPersistentDataContainer().get(journalKey(r), PersistentDataType.STRING);
                    Long firstEdit = null;
                    if (value != null && value.startsWith(r.revision + ":"))
                        try { firstEdit = Long.parseLong(value.substring(r.revision.length() + 1)); } catch (NumberFormatException ignored) { }
                    if (firstEdit != null && firstEdit > 0) recover(r, chunk, id.key(), firstEdit, now);
                    else if (firstEdit != null && firstEdit == 0) {
                        // A completed chunk save can be newer than the asynchronous JSON settings save.
                        boolean changed = r.dirty.remove(id.key()) != null;
                        changed |= r.playerDirty.remove(id.key());
                        if (changed) {
                            r.editVersions.remove(id.key());r.changed = true;
                            if (job != null && job.region == r && job.key == id.key() && job.work == Work.REPAIR) stopJob();
                        }
                    } else if (r.playerDirty.contains(id.key()) && r.dirty.containsKey(id.key()))
                        journal(chunk, r, r.dirty.get(id.key()));
                    else d.pending.add(r);
                }
                if (d.pending.isEmpty()) continue;
                d.keys = chunk.getPersistentDataContainer().getKeys().iterator();
                discoveries.put(id, d);
                continue;
            }
            d.pending.removeIf(r -> !r.active || !r.autoRestore || !Objects.equals(r.id.world(), id.world()));
            if (d.pending.isEmpty() || !d.keys.hasNext()) {
                for (Region r : d.pending) journal(chunk, r, 0);
                continue;
            }
            discoveries.put(id, d); // Share the recovery budget fairly between loaded chunks.
            NamespacedKey key = d.keys.next();
            if (!key.getNamespace().equals(plugin.namespace()) || !key.getKey().startsWith("rp_")) continue;
            int position;
            try { position = Integer.parseInt(key.getKey().substring(3)); } catch (NumberFormatException ignored) { continue; }
            if (position < 0 || position >= (world.getMaxHeight() - world.getMinHeight()) * 256) continue;
            org.bukkit.block.Block live = block(chunk, position);Region owner = at(live);
            if (owner == null || !d.pending.contains(owner) || placed(owner, live) == null) continue;
            recover(owner, chunk, id.key(), now, now);
            d.pending.remove(owner);
        }
    }

    private Region at(org.bukkit.block.Block block) {
        if (index.isEmpty()) return null;
        long key = key(block);
        List<Region> candidates = index.get(new ChunkId(block.getWorld().getUID(), key));
        if (candidates == null) return null;
        int position = index(block);
        for (Region r : candidates)
            if (r.revision == null
                    ? r.liveShape != null && r.liveShape.contains(BlockVector3.at(block.getX(), block.getY(), block.getZ()))
                    : r.chunks.get(key).containsPosition(position)) return r;
        return null;
    }

    private static String placementRevision(Region region) {
        return region.revision != null ? region.revision
                : UUID.nameUUIDFromBytes((region.id.world() + "/" + region.id.region()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private Placement placed(Region r, org.bukkit.block.Block block) {
        return placed(r, block, block.getType());
    }

    private Placement placed(Region r, org.bukkit.block.Block block, Material material) {
        Placement placed = placement(block, material);
        if (placed == null) return null;
        if (placementRevision(r).equals(placed.revision())) return placed;
        // Placement provenance survives priority changes between overlapping active regions.
        for (Region owner : regions.values())
            if (owner.id.world().equals(r.id.world()) && Objects.equals(placementRevision(owner), placed.revision())) return placed;
        return null;
    }

    private boolean mapBlock(Region r, org.bukkit.block.Block block) {
        return mapBlock(r, block, block.getType());
    }

    private boolean mapBlock(Region r, org.bukkit.block.Block block, Material material) {
        ChunkIndex chunk = r.chunks.get(key(block));
        return (r.revision == null ? !material.isAir() : chunk != null && chunk.hasMapBlock(index(block)))
                && placed(r, block, material) == null;
    }

    private void playerEdit(Region r, org.bukkit.block.Block block) {
        if (!r.autoRestore || r.revision == null) return;
        long now = System.currentTimeMillis();
        long key = key(block);
        r.playerDirty.add(key);
        r.activity.computeIfAbsent(key, ignored -> new Activity()).record(now);
        r.dirty.putIfAbsent(key, now);
        journal(block.getChunk(), r, r.dirty.get(key));
        r.editVersions.put(key, ++r.editSequence);
        r.changed = true;
    }

    private void dirty(Region r, org.bukkit.block.Block block) {
        if (!r.autoRestore || r.revision == null || !r.playerDirty.contains(key(block))) return;
        r.dirty.putIfAbsent(key(block), System.currentTimeMillis());
        journal(block.getChunk(), r, r.dirty.get(key(block)));
        r.editVersions.put(key(block), ++r.editSequence);
        r.changed = true;
    }

    private static boolean bypasses(Player player) {
        return WorldGuard.getInstance().getPlatform().getSessionManager().hasBypass(
                WorldGuardPlugin.inst().wrapPlayer(player), BukkitAdapter.adapt(player.getWorld()));
    }

    private static boolean worldGuardBuild(Player player, org.bukkit.block.Block block, StateFlag action) {
        return WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery().testBuild(
                BukkitAdapter.adapt(block.getLocation()), WorldGuardPlugin.inst().wrapPlayer(player), action);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Region r = at(event.getBlock());
        if (r == null || bypasses(event.getPlayer())) return;
        if (!r.build || r.immunity && !breakablePlant(event.getBlock().getType()) && mapBlock(r, event.getBlock())
                || !worldGuardBuild(event.getPlayer(), event.getBlock(), Flags.BLOCK_BREAK)) {
            event.setCancelled(true);
        }
    }

    /** Vegetation can be cleared with Build on; trees, terrain and decorations stay protected. */
    private static boolean breakablePlant(Material material) {
        return switch (material) {
            case SHORT_GRASS, TALL_GRASS, FERN, LARGE_FERN, DEAD_BUSH, BUSH, FIREFLY_BUSH,
                    SWEET_BERRY_BUSH, SHORT_DRY_GRASS, TALL_DRY_GRASS, LEAF_LITTER,
                    DANDELION, POPPY, BLUE_ORCHID, ALLIUM, AZURE_BLUET, RED_TULIP, ORANGE_TULIP,
                    WHITE_TULIP, PINK_TULIP, OXEYE_DAISY, CORNFLOWER, LILY_OF_THE_VALLEY,
                    WITHER_ROSE, SUNFLOWER, LILAC, ROSE_BUSH, PEONY, TORCHFLOWER, PITCHER_PLANT,
                    OPEN_EYEBLOSSOM, CLOSED_EYEBLOSSOM, PINK_PETALS, WILDFLOWERS,
                    BROWN_MUSHROOM, RED_MUSHROOM, CRIMSON_FUNGUS, WARPED_FUNGUS,
                    CRIMSON_ROOTS, WARPED_ROOTS, NETHER_SPROUTS, HANGING_ROOTS,
                    OAK_SAPLING, SPRUCE_SAPLING, BIRCH_SAPLING, JUNGLE_SAPLING, ACACIA_SAPLING,
                    DARK_OAK_SAPLING, CHERRY_SAPLING, PALE_OAK_SAPLING, MANGROVE_PROPAGULE,
                    AZALEA, FLOWERING_AZALEA, WHEAT, CARROTS, POTATOES, BEETROOTS,
                    NETHER_WART, COCOA, TORCHFLOWER_CROP, PITCHER_CROP,
                    SUGAR_CANE, BAMBOO, BAMBOO_SAPLING, VINE, GLOW_LICHEN, LILY_PAD,
                    SEAGRASS, TALL_SEAGRASS, KELP, KELP_PLANT -> true;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) {
        Region r = at(event.getBlock());
        if (r == null) return;
        removePlacement(event.getBlock());
        playerEdit(r, event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (index.isEmpty() || bypasses(event.getPlayer())) return;
        for (BlockState state : replacedStates(event)) {
            org.bukkit.block.Block block = state.getBlock();
            Region r = at(block);
            if (r != null && (!r.build || r.immunity && mapBlock(r, block, state.getType())
                    || !worldGuardBuild(event.getPlayer(), block, Flags.BLOCK_PLACE))) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(BlockPlaceEvent event) {
        if (index.isEmpty()) return;
        for (org.bukkit.block.Block block : placements(event)) {
            Region r = at(block);
            if (r == null) continue;
            var data = block.getChunk().getPersistentDataContainer();
            data.set(placementKey(block), PersistentDataType.STRING, placementRevision(r) + ":" + block.getType().name() + ":0");
            playerEdit(r, block);
        }
    }

    private static List<org.bukkit.block.Block> placements(BlockPlaceEvent event) {
        return replacedStates(event).stream().map(BlockState::getBlock).toList();
    }

    private static List<BlockState> replacedStates(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi)
            return multi.getReplacedBlockStates();
        return List.of(event.getBlockReplacedState());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void worldLoaded(WorldLoadEvent event) { if (loaded) reindex(); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void worldUnloading(WorldUnloadEvent event) {
        UUID world = event.getWorld().getUID();
        discoveries.keySet().removeIf(key -> key.world().equals(world));
        index.keySet().removeIf(key -> key.world().equals(world));
        for (Region r : regions.values()) {
            if (!r.id.world().equals(world)) continue;
            r.active = false;
        }
        if (job != null && job.region.id.world().equals(world)) stopJob();
    }

    private boolean protect(org.bukkit.block.Block block) {
        Region r = at(block);
        return r != null && r.immunity && mapBlock(r, block);
    }

    private void natural(org.bukkit.block.Block block, Cancellable event) {
        Region r = at(block);
        if (r == null) return;
        if (r.immunity && mapBlock(r, block)) event.setCancelled(true);
        else dirty(r, block);
    }

    private void explosion(List<org.bukkit.block.Block> blocks) {
        blocks.removeIf(block -> {
            Region r = at(block);
            return r != null && r.immunity && mapBlock(r, block);
        });
    }

    private void explosionChanged(List<org.bukkit.block.Block> blocks) {
        for (org.bukkit.block.Block block : blocks) {
            Region r = at(block);
            if (r == null) continue;
            removePlacement(block);
            dirty(r, block);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(EntityExplodeEvent event) { explosion(event.blockList()); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(BlockExplodeEvent event) { explosion(event.blockList()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(EntityExplodeEvent event) { explosionChanged(event.blockList()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void exploded(BlockExplodeEvent event) { explosionChanged(event.blockList()); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucketEmpty(PlayerBucketEmptyEvent event) {
        Region r = at(event.getBlock());
        if (r == null || bypasses(event.getPlayer())) return;
        if (!r.build || !worldGuardBuild(event.getPlayer(), event.getBlock(), Flags.BLOCK_PLACE)) {
            event.setCancelled(true);
            return;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void bucketEmptied(PlayerBucketEmptyEvent event) {
        Region r = at(event.getBlock());
        if (r == null) return;
        playerEdit(r, event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucketFill(PlayerBucketFillEvent event) {
        Region r = at(event.getBlock());
        if (r != null && !bypasses(event.getPlayer())
                && (!r.build || !worldGuardBuild(event.getPlayer(), event.getBlock(), Flags.BLOCK_BREAK)))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void bucketFilled(PlayerBucketFillEvent event) {
        Region r = at(event.getBlock());
        if (r != null) playerEdit(r, event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fertilize(BlockFertilizeEvent event) {
        if (event.getBlocks().stream().anyMatch(state -> protect(state.getBlock()))) event.setCancelled(true);
        else for (BlockState state : event.getBlocks()) natural(state.getBlock(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void structure(StructureGrowEvent event) {
        if (event.getBlocks().stream().anyMatch(state -> protect(state.getBlock()))) event.setCancelled(true);
        else for (BlockState state : event.getBlocks()) natural(state.getBlock(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void sponge(SpongeAbsorbEvent event) {
        event.getBlocks().removeIf(state -> protect(state.getBlock()));
        for (BlockState state : event.getBlocks()) natural(state.getBlock(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void sign(SignChangeEvent event) {
        if (protect(event.getBlock())) event.setCancelled(true);
        else natural(event.getBlock(), event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mob(EntityChangeBlockEvent event) {
        if (!(event.getEntity() instanceof Player)) natural(event.getBlock(), event);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void burn(BlockBurnEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void ignite(BlockIgniteEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void leaves(LeavesDecayEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fade(BlockFadeEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void form(BlockFormEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void grow(BlockGrowEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void spread(BlockSpreadEvent event) { natural(event.getBlock(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        if (index.isEmpty()) return;
        Material fluid = event.getBlock().getType();
        if (fluid == Material.DRAGON_EGG) {
            natural(event.getToBlock(), event);
            return;
        }
        org.bukkit.block.Block target = event.getToBlock();
        Region r = at(target);
        if (r == null) return;
        if (r.immunity && mapBlock(r, target)
                && (fluid == Material.LAVA || !(canWash(target)
                    || target.getType() == Material.WATER && waterAllowed(target)))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void flowed(BlockFromToEvent event) {
        org.bukkit.block.Block target = event.getToBlock();
        Region r = at(target);
        if (r == null) return;
        Material source = event.getBlock().getType();
        if (source != Material.LAVA && source != Material.DRAGON_EGG && canWash(target)) washed(r, target);
        dirty(r, target);
    }

    private boolean canWash(org.bukkit.block.Block block) {
        if (!waterDestroyable(block.getType()) || !waterAllowed(block)) return false;
        org.bukkit.block.Block other = plantHalf(block);
        return other == null || waterAllowed(other);
    }

    private boolean waterAllowed(org.bukkit.block.Block block) {
        return flags != null && Boolean.TRUE.equals(flags.waterGriefing(block));
    }

    private static boolean waterDestroyable(Material material) {
        return switch (material) {
            case SHORT_GRASS, TALL_GRASS, FERN, LARGE_FERN, DEAD_BUSH, BROWN_MUSHROOM, RED_MUSHROOM,
                    BUSH, FIREFLY_BUSH, SWEET_BERRY_BUSH, SHORT_DRY_GRASS, TALL_DRY_GRASS, LEAF_LITTER,
                    TORCH, WALL_TORCH, SOUL_TORCH, SOUL_WALL_TORCH, REDSTONE_TORCH, REDSTONE_WALL_TORCH,
                    REDSTONE_WIRE, REPEATER, COMPARATOR, LEVER, TRIPWIRE, TRIPWIRE_HOOK, SNOW,
                    COBWEB, HANGING_ROOTS, CRIMSON_ROOTS, WARPED_ROOTS, NETHER_SPROUTS,
                    CRIMSON_FUNGUS, WARPED_FUNGUS, MOSS_CARPET -> true;
            default -> Tag.FLOWERS.isTagged(material) || Tag.SAPLINGS.isTagged(material)
                    || Tag.CROPS.isTagged(material) || Tag.RAILS.isTagged(material)
                    || Tag.WOOL_CARPETS.isTagged(material) || Tag.BUTTONS.isTagged(material)
                    || Tag.PRESSURE_PLATES.isTagged(material);
        };
    }

    private static org.bukkit.block.Block plantHalf(org.bukkit.block.Block block) {
        if (block.getBlockData() instanceof Bisected halves) {
            org.bukkit.block.Block other = block.getRelative(halves.getHalf() == Bisected.Half.BOTTOM ? BlockFace.UP : BlockFace.DOWN);
            if (other.getType() == block.getType()) return other;
        }
        return null;
    }

    private void washed(Region r, org.bukkit.block.Block block) {
        // Observe both halves without replacing blocks or changing vanilla drops.
        org.bukkit.block.Block other = plantHalf(block);
        if (other != null && at(other) == r) {
            removePlacement(other);
            dirty(r, other);
        }
        removePlacement(block);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void physics(BlockPhysicsEvent event) {
        Region r = at(event.getBlock());
        if (r == null || !r.immunity || !mapBlock(r, event.getBlock())) return;
        if (RegionFlags.isWater(event.getBlock()) && waterAllowed(event.getBlock())
                || (RegionFlags.isWater(event.getSourceBlock()) || event.getChangedType() == Material.WATER)
                    && canWash(event.getBlock())) return;
        event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void piston(BlockPistonExtendEvent event) { piston(event.getBlocks(), event.getDirection(), event); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void piston(BlockPistonRetractEvent event) { piston(event.getBlocks(), event.getDirection().getOppositeFace(), event); }
    private void piston(List<org.bukkit.block.Block> blocks, BlockFace direction, Cancellable event) {
        if (index.isEmpty()) return;
        for (org.bukkit.block.Block source : blocks) {
            org.bukkit.block.Block target = source.getRelative(direction);
            Region from = at(source), to = at(target);
            if (from != null && (protect(source) || placed(from, source) != null)
                    || to != null && protect(target)) {
                event.setCancelled(true);
                return;
            }
        }
        for (org.bukkit.block.Block source : blocks) {
            natural(source, event);
            natural(source.getRelative(direction), event);
        }
    }

    private static boolean admin(CommandSender sender) { return sender.hasPermission("strafe.region.admin"); }

    public boolean command(CommandSender sender, String[] args) {
        if (!admin(sender)) { tell(sender, "No permission."); return true; }
        if (!loaded || !enabled()) {
            tell(sender, startup.isCompletedExceptionally() ? "RegionPlus storage failed to load. See console."
                    : loaded ? "RegionPlus is disabled." : "RegionPlus is loading.");
            return true;
        }
        try {
            List<String> parts = new ArrayList<>(Arrays.asList(args).subList(1, args.length));
            World world = sender instanceof Player player ? player.getWorld() : null;
            int worldFlag = parts.indexOf("--world");
            if (worldFlag >= 0) {
                if (worldFlag + 1 >= parts.size()) throw new IllegalArgumentException("Specify a world after --world.");
                world = Bukkit.getWorld(parts.remove(worldFlag + 1));
                parts.remove(worldFlag);
            }
            if (world == null) throw new IllegalArgumentException("Specify a loaded world with --world <world>.");
            if (parts.size() > 3) throw new IllegalArgumentException("Too many arguments.");
            if (parts.isEmpty()) {
                if (sender instanceof Player player) openList(player, world, 0);
                else tell(sender, "Usage: /strafe region <region> <option> [value] --world <world>");
                return true;
            }
            String id = parts.getFirst().toLowerCase(Locale.ROOT);
            ProtectedRegion shape = worldRegions(world).get(id);
            if (shape == null || id.equals("__global__")) throw new IllegalArgumentException("WorldGuard region not found.");
            Id key = new Id(world.getUID(), id);
            if (parts.size() == 1 && sender instanceof Player player) openRegion(player, world, id);
            else {
                String option = parts.size() >= 2 ? parts.get(1).toLowerCase(Locale.ROOT) : "status";
                String value = parts.size() >= 3 ? parts.get(2) : "";
                execute(sender, key, shape, option, value);
            }
        } catch (IllegalArgumentException error) { tell(sender, error.getMessage()); }
        return true;
    }

    private void execute(CommandSender sender, Id id, ProtectedRegion shape, String option, String value) {
        Region r = regions.get(id);
        if (option.equals("status")) { tell(sender, id.region() + " · " + status(r)); return; }
        if (option.equals("queue")) {
            if (!(sender instanceof Player player)) throw new IllegalArgumentException("Open the restore queue in game.");
            if (r == null) throw new IllegalArgumentException("Enable RegionPlus for this region first.");
            openQueue(player, Bukkit.getWorld(id.world()), r, 0);
            return;
        }
        if (!OPTIONS.contains(option)) throw new IllegalArgumentException("Unknown region option.");
        if (r == null) {
            if (!option.equals("enabled") || !on(value)) throw new IllegalArgumentException("Enable RegionPlus for this region first.");
            if (regions.size() >= MAX_REGIONS) throw new IllegalArgumentException("RegionPlus region limit reached.");
            r = new Region(id);
            validate(r, shape);
            regions.put(id, r);
        }
        if (r.capture != null && r.capture.committing && !option.equals("enabled"))
            throw new IllegalArgumentException("Snapshot is committing. Try again shortly.");
        if (!option.equals("enabled") && !r.enabled) throw new IllegalArgumentException("Enable RegionPlus for this region first.");
        switch (option) {
            case "enabled" -> {
                boolean next = on(value);
                if (next) validate(r, shape);
                if (!next) {
                    cancelCapture(r);
                    if (job != null && job.region == r) stopJob();
                }
                if (next && !r.enabled) reconcile(r);
                r.enabled = next;
                if (!next) r.wait = "";
                reindex();
            }
            case "snapshot" -> {
                boolean blitz = value.equalsIgnoreCase("blitz") || value.equalsIgnoreCase("blitz-confirm");
                if (r.capture != null) {
                    if (blitz && !r.capture.committing) {
                        r.capture.blitz = true;
                        tell(sender, "Blitz enabled for this snapshot.");
                        return;
                    }
                    throw new IllegalArgumentException("Snapshot already in progress.");
                }
                if (r.revision != null && !(blitz ? value.equalsIgnoreCase("blitz-confirm") : value.equalsIgnoreCase("confirm")))
                    throw new IllegalArgumentException(blitz
                            ? "Use 'snapshot blitz-confirm' to replace the baseline in Blitz mode."
                            : "Repeat with 'snapshot confirm' to replace the baseline.");
                validate(r, shape);
                var min = shape.getMinimumPoint();
                var max = shape.getMaximumPoint();
                List<Long> chunks = chunkKeys(min, max);
                long volume = validateSize(min, max);
                long used = regions.values().stream().mapToLong(other -> {
                    long stored = other.chunks.values().stream().mapToLong(ChunkIndex::size).sum();
                    return other.capture == null ? stored : stored + other.capture.volume;
                }).sum();
                if (used + volume > MAX_TOTAL_BLOCKS)
                    throw new IllegalArgumentException("RegionPlus snapshot storage limit reached.");
                r.capture = new Capture(geometry(shape), chunks, volume);
                r.capture.blitz = blitz;
                r.paused = false;
                if (job != null && job.region == r) stopJob();
                tell(sender, blitz ? "Blitz snapshot queued." : "Snapshot queued.");
                return;
            }
            case "restore" -> {
                if (!r.active || r.revision == null || r.capture != null) throw new IllegalArgumentException("A valid snapshot is required.");
                if (!value.equalsIgnoreCase("confirm")) throw new IllegalArgumentException("Repeat with 'restore confirm' to reset all terrain and player builds.");
                r.fullPending.clear();
                r.fullPending.addAll(r.keys);
                r.retry.clear();
                r.retryReasons.clear();
                if (job != null && job.region == r) stopJob();
            }
            case "pause" -> {
                r.paused = true;
                if (job != null && job.region == r && job.writing == null) yieldPausedJob();
            }
            case "resume" -> { r.paused = false; r.retry.clear(); r.retryReasons.clear(); }
            case "map-immunity" -> r.immunity = on(value);
            case "build" -> r.build = on(value);
            case "auto-restore" -> {
                boolean automatic = on(value);
                if (automatic && (r.revision == null || !r.active))
                    throw new IllegalArgumentException("Capture a valid snapshot before enabling Auto Restore.");
                r.autoRestore = automatic;
                if (r.autoRestore) reconcile(r);
                else {
                    r.dirty.clear();
                    r.playerDirty.clear();
                    r.editVersions.clear();
                    r.activity.clear();
                    if (job != null && job.region == r && job.work == Work.REPAIR) stopJob();
                }
            }
            case "restore-rate" -> {
                try { r.rate = Rate.valueOf(value.toUpperCase(Locale.ROOT)); }
                catch (IllegalArgumentException error) { throw new IllegalArgumentException("Choose gentle, balanced, or fast."); }
            }
            default -> throw new IllegalArgumentException("Unknown region option.");
        }
        r.changed = true;
        persist();
        tell(sender, id.region() + " · " + status(r));
    }

    private static boolean on(String value) {
        if (value.equalsIgnoreCase("on")) return true;
        if (value.equalsIgnoreCase("off")) return false;
        throw new IllegalArgumentException("Use on or off.");
    }

    private String status(Region r) {
        if (r == null || !r.enabled) return "Disabled";
        String state = r.paused || r.revision != null && !r.active ? "Paused" : r.active ? "Active" : "Needs snapshot";
        state += " · Auto Restore " + onOff(r.autoRestore);
        state += " · Build " + onOff(r.build);
        if (r.revision == null && r.active) state += " · No snapshot";
        if (r.active) state += " · Priority " + r.priority;
        if (r.capture != null) state += (r.capture.blitz ? " · Blitz capturing " : " · Capturing ") + r.capture.chunks.size() + "/" + r.capture.keys.size();
        if (!r.fullPending.isEmpty()) state += " · Restoring " + (r.keys.size() - r.fullPending.size()) + "/" + r.keys.size();
        if (!r.dirty.isEmpty()) state += " · " + r.dirty.size() + " dirty chunks";
        if (r.paused) state += " · Manually paused";
        if (loadPaused && (r.capture == null || !r.capture.blitz)) state += " · Paused for server load";
        if (job != null && job.region == r && job.work == Work.CAPTURE) {
            ProtectedRegion shape = shape(r);
            if (shape != null) {
                int total = (shape.getMaximumPoint().y() - shape.getMinimumPoint().y() + 1) * 256;
                state += " · Current chunk " + job.cursor + "/" + total + " positions";
            }
            if (job.writing != null) state += " · Saving snapshot chunk";
            else if (!job.load.isDone()) state += " · Loading chunk";
            else if (job.chunk == null) state += " · Acquiring chunk";
        }
        if (!r.wait.isEmpty()) state += " · " + r.wait;
        return state;
    }

    public List<String> complete(CommandSender sender, String[] args) {
        if (!admin(sender) || !enabled() || args.length < 2) return List.of();
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        World world = sender instanceof Player player ? player.getWorld() : null;
        for (int i = 1; i < args.length - 2; i++) if (args[i].equals("--world")) world = Bukkit.getWorld(args[i + 1]);
        List<String> options;
        if (args[args.length - 2].equals("--world")) options = Bukkit.getWorlds().stream().map(World::getName).toList();
        else if (args.length == 2) {
            options = (world == null ? Bukkit.getWorlds().stream() : java.util.stream.Stream.of(world))
                    .flatMap(w -> worldRegions(w).keySet().stream()).filter(id -> !id.equals("__global__")).distinct().sorted().toList();
        } else if (args.length == 3) options = OPTIONS;
        else if (args.length == 4 && SWITCHES.contains(args[2])) options = List.of("on", "off");
        else if (args.length == 4 && args[2].equals("restore-rate")) options = List.of("gentle", "balanced", "fast");
        else if (args.length == 4 && args[2].equals("snapshot")) options = List.of("confirm", "blitz", "blitz-confirm", "--world");
        else if (args.length == 4 && args[2].equals("restore")) options = List.of("confirm", "--world");
        else options = List.of("--world");
        return options.stream().filter(option -> option.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }

    private record Menu(UUID world, String region, int page, List<String> ids) implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }

    private static final class QueueMenu implements InventoryHolder {
        final Id region;
        int page;
        List<Long> chunks = List.of();
        QueueMenu(Id region, int page) { this.region = region; this.page = page; }
        @Override public Inventory getInventory() { return null; }
    }

    private List<Long> queuedChunks(Region r) {
        Set<Long> chunks = new HashSet<>(r.dirty.keySet());
        chunks.addAll(r.fullPending);
        if (job != null && job.region == r && job.work != Work.CAPTURE) chunks.add(job.key);
        return chunks.stream().sorted(Comparator
                .comparing((Long key) -> !r.fullPending.contains(key))
                .thenComparingLong(key -> r.dirty.getOrDefault(key, 0L))
                .thenComparingLong(Long::longValue)).toList();
    }

    private void openQueue(Player player, World world, Region r, int page) {
        if (world == null) { tell(player, "The region world is unavailable."); return; }
        Inventory inventory = Bukkit.createInventory(new QueueMenu(r.id, page), 54,
                Component.text("Restore Queue · " + r.id.region()));
        renderQueue(inventory, world, r, System.currentTimeMillis());
        player.openInventory(inventory);
    }

    private void renderQueue(Inventory inventory, World world, Region r, long now) {
        QueueMenu menu = (QueueMenu) inventory.getHolder();
        menu.chunks = queuedChunks(r);
        menu.page = Math.clamp(menu.page, 0, Math.max(0, (menu.chunks.size() - 1) / 45));
        inventory.clear();
        for (int slot = 0; slot < 45 && menu.page * 45 + slot < menu.chunks.size(); slot++) {
            long key = menu.chunks.get(menu.page * 45 + slot);
            boolean full = r.fullPending.contains(key);
            String current = chunkStatus(r, world, key, now);
            List<String> lore = new ArrayList<>();
            lore.add("Status · " + current);
            lore.add(full ? "Manual snapshot reset · includes player builds" : "Automatic snapshot reset · includes player builds");
            long firstEdit = r.dirty.getOrDefault(key, now);
            lore.add(full || !occupied(world, key) ? "Timer · ready now" : "Timer · " + remainingRestoreTime(firstEdit, now));
            lore.add("Block origin · " + ((long) cx(key) * 16) + ", " + ((long) cz(key) * 16));
            lore.add("Left-click to teleport");
            lore.add("Right-click twice to restore this chunk now");
            lore.add("Restore now removes player builds in this chunk");
            inventory.setItem(slot, icon(current.startsWith("Restoring") ? Material.LIME_CONCRETE
                    : full ? Material.ORANGE_CONCRETE : Material.GRASS_BLOCK,
                    "Chunk " + cx(key) + ", " + cz(key), lore));
        }
        if (menu.chunks.isEmpty()) {
            boolean recovering = discoveries.entrySet().stream().anyMatch(e -> e.getKey().world().equals(r.id.world())
                    && r.chunks.containsKey(e.getKey().key()) && (!e.getValue().started || e.getValue().pending.contains(r)));
            inventory.setItem(22, recovering ? icon(Material.CLOCK, "Checking saved edits", "Recovering queue entries from loaded chunks")
                    : icon(Material.LIME_DYE, "Queue empty", "No chunks are queued for restoration"));
        }
        if (menu.page > 0) inventory.setItem(45, icon(Material.ARROW, "Previous", ""));
        inventory.setItem(48, icon(Material.ARROW, "Back", "Region settings"));
        inventory.setItem(49, icon(Material.CLOCK, "Page " + (menu.page + 1) + " · " + menu.chunks.size() + " chunks",
                List.of("Updates every second", "Timers show eligibility; work may wait for safety checks")));
        if ((menu.page + 1) * 45 < menu.chunks.size()) inventory.setItem(53, icon(Material.ARROW, "Next", ""));
    }

    private static String remainingRestoreTime(long firstEdit, long now) {
        long seconds = (Math.max(0, AUTO_RESTORE_SECONDS * SECOND - (now - firstEdit)) + 999) / SECOND;
        return seconds == 0 ? "ready now" : seconds / 60 + "m " + seconds % 60 + "s";
    }

    private String chunkStatus(Region r, World world, long key, long now) {
        if (!enabled() || !r.enabled) return "RegionPlus disabled";
        if (r.paused) return "Manually paused";
        if (!r.active || r.revision == null) return "Waiting for a valid snapshot";
        if (loadPaused) return "Paused for server load";
        if (r.capture != null) return "Waiting for snapshot capture";
        if (job != null && job.region == r && job.key == key && job.work != Work.CAPTURE) {
            if (!job.load.isDone()) return "Loading chunk";
            if (job.reading != null && !job.reading.isDone()) return "Loading snapshot";
            if (job.partnerLoad != null || job.partnerReading != null && !job.partnerReading.isDone()) return "Waiting for paired block";
            int count = job.palette == null ? 0 : job.palette.size();
            return job.preflightComplete ? "Restoring " + job.cursor + "/" + count
                    : "Checking containers " + job.preflight + "/" + count;
        }
        String reason = r.retryReasons.get(key);
        if (r.retry.getOrDefault(key, 0L) > now)
            return (reason == null ? "Retry" : reason) + " · retry in " + ((r.retry.get(key) - now + 999) / SECOND) + "s";
        if (reason != null) return reason + " · queued to retry";
        if (!r.fullPending.contains(key)) {
            if (!r.autoRestore) return "Auto Restore off";
            if (now - r.dirty.getOrDefault(key, now) < AUTO_RESTORE_SECONDS * SECOND && occupied(world, key))
                return "Players nearby; waiting for first-edit timer";
        }
        return job == null ? "Ready" : "Waiting for restore worker";
    }

    private void restoreChunkNow(Region r, World world, long key) {
        if (!r.enabled || !r.active || r.revision == null || r.capture != null || !r.chunks.containsKey(key))
            throw new IllegalArgumentException("A valid active snapshot is required.");
        if (!queuedChunks(r).contains(key)) throw new IllegalArgumentException("This chunk has already left the queue.");
        if (job != null && job.region == r && job.key == key && job.work == Work.FULL)
            throw new IllegalArgumentException("This chunk is already being restored.");
        r.fullPending.add(key);
        r.retry.remove(key);
        r.retryReasons.remove(key);
        r.changed = true;
        if (job != null && job.region == r && job.key == key && job.work == Work.REPAIR) stopJob();
        persist();
        if (job == null && !r.paused && !loadPaused) startJob(world, r, Work.FULL, key);
    }

    private void teleportToQueuedChunk(Player player, World world, long key) {
        player.closeInventory();
        world.getChunkAtAsync(cx(key), cz(key), false, false).orTimeout(15, TimeUnit.SECONDS).whenComplete((chunk, error) -> {
            if (closed || !plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline() || !admin(player)) return;
                if (error != null || chunk == null || !world.isChunkLoaded(cx(key), cz(key))) {
                    tell(player, "Could not load that chunk for teleport."); return;
                }
                // Hold the already loaded chunk only for the synchronous landing search.
                boolean ticket = chunk.addPluginChunkTicket(plugin);
                try {
                    Location destination = queueTeleportLocation(chunk);
                    if (destination == null) { tell(player, "No safe surface landing was found in that chunk."); return; }
                    if (!player.teleport(destination, org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.PLUGIN))
                        tell(player, "The teleport was rejected.");
                    else player.setFallDistance(0);
                } finally { if (ticket) chunk.removePluginChunkTicket(plugin); }
            });
        });
    }

    private static Location queueTeleportLocation(Chunk chunk) {
        World world = chunk.getWorld();
        for (int radius = 0; radius <= 8; radius++) {
            for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                int localX = 8 + dx, localZ = 8 + dz;
                if (localX < 0 || localX > 15 || localZ < 0 || localZ > 15) continue;
                int x = (chunk.getX() << 4) + localX, z = (chunk.getZ() << 4) + localZ;
                int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                if (y < world.getMinHeight() || y + 2 >= world.getMaxHeight()) continue;
                org.bukkit.block.Block ground = world.getBlockAt(x, y, z);
                org.bukkit.block.Block feet = world.getBlockAt(x, y + 1, z), head = world.getBlockAt(x, y + 2, z);
                if (!ground.getType().isSolid() || !feet.isPassable() || !head.isPassable()
                        || unsafeLanding(ground) || unsafeLanding(feet) || unsafeLanding(head)) continue;
                return new Location(world, x + .5, y + 1.05, z + .5);
            }
        }
        return null;
    }

    private static boolean unsafeLanding(org.bukkit.block.Block block) {
        if (block.getBlockData() instanceof org.bukkit.block.data.Waterlogged water && water.isWaterlogged()) return true;
        return block.isLiquid() || switch (block.getType()) {
            case FIRE, SOUL_FIRE, CACTUS, MAGMA_BLOCK, POWDER_SNOW, SWEET_BERRY_BUSH, CAMPFIRE, SOUL_CAMPFIRE,
                    WITHER_ROSE, POINTED_DRIPSTONE -> true;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void queueClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof QueueMenu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= 54) return;
        Inventory original = event.getView().getTopInventory();
        int offset = menu.page * 45 + slot;
        Long key = slot < 45 && offset < menu.chunks.size() ? menu.chunks.get(offset) : null;
        boolean right = event.isRightClick(), left = event.isLeftClick();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!enabled() || !admin(player) || !player.isOnline() || player.getOpenInventory().getTopInventory() != original) return;
            Region r = regions.get(menu.region);
            World world = Bukkit.getWorld(menu.region.world());
            if (r == null || world == null) { player.closeInventory(); return; }
            if (slot == 48) { openRegion(player, world, r.id.region()); return; }
            if (slot == 45 || slot == 53) { openQueue(player, world, r, menu.page + (slot == 45 ? -1 : 1)); return; }
            if (key == null) return;
            if (left) { teleportToQueuedChunk(player, world, key); return; }
            if (!right) return;
            String confirmation = r.id + ":chunk:" + r.revision + ":" + key;
            if (!confirmation.equals(confirmations.remove(player.getUniqueId()))) {
                confirmations.put(player.getUniqueId(), confirmation);
                tell(player, "Right-click the same chunk again to reset it to the snapshot, including player builds.");
                return;
            }
            try {
                restoreChunkNow(r, world, key);
                tell(player, "Chunk " + cx(key) + ", " + cz(key) + " queued for an immediate snapshot reset.");
            } catch (IllegalArgumentException error) { tell(player, error.getMessage()); }
            renderQueue(original, world, r, System.currentTimeMillis());
        });
    }

    private void openList(Player player, World world, int requested) {
        List<String> ids = worldRegions(world).keySet().stream().filter(id -> !id.equals("__global__")).sorted().toList();
        int page = Math.clamp(requested, 0, Math.max(0, (ids.size() - 1) / 45));
        Inventory inventory = Bukkit.createInventory(new Menu(world.getUID(), null, page, ids), 54, Component.text("RegionPlus · " + world.getName()));
        for (int slot = 0; slot < 45 && slot + page * 45 < ids.size(); slot++) {
            String id = ids.get(slot + page * 45);
            Region r = regions.get(new Id(world.getUID(), id));
            inventory.setItem(slot, icon(r != null && r.enabled ? Material.LIME_DYE : Material.GRAY_DYE, id, status(r)));
        }
        if (page > 0) inventory.setItem(45, icon(Material.ARROW, "Previous", ""));
        if ((page + 1) * 45 < ids.size()) inventory.setItem(53, icon(Material.ARROW, "Next", ""));
        player.openInventory(inventory);
    }

    private void refreshOpenStatus() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Inventory inventory = player.getOpenInventory().getTopInventory();
            if (inventory.getHolder() instanceof QueueMenu queue) {
                Region r = regions.get(queue.region);
                World world = Bukkit.getWorld(queue.region.world());
                if (!admin(player) || r == null || world == null) player.closeInventory();
                else renderQueue(inventory, world, r, System.currentTimeMillis());
                continue;
            }
            if (!(inventory.getHolder() instanceof Menu menu)) continue;
            if (menu.region != null) {
                inventory.setItem(4, icon(Material.BOOK, "Status", status(regions.get(new Id(menu.world, menu.region)))));
            } else {
                for (int slot = 0; slot < 45 && slot + menu.page * 45 < menu.ids.size(); slot++) {
                    String id = menu.ids.get(slot + menu.page * 45);
                    Region r = regions.get(new Id(menu.world, id));
                    inventory.setItem(slot, icon(r != null && r.enabled ? Material.LIME_DYE : Material.GRAY_DYE, id, status(r)));
                }
            }
        }
    }

    private void openRegion(Player player, World world, String id) {
        Region r = regions.getOrDefault(new Id(world.getUID(), id), new Region(new Id(world.getUID(), id)));
        Inventory inventory = Bukkit.createInventory(new Menu(world.getUID(), id, 0, List.of()), 45, Component.text("RegionPlus · " + id));
        inventory.setItem(4, icon(Material.BOOK, "Status", status(r)));
        inventory.setItem(10, icon(Material.LEVER, "RegionPlus Enabled", onOff(r.enabled)));
        inventory.setItem(12, icon(Material.MAP, "Save Snapshot", "Required for terrain restoration"));
        inventory.setItem(13, icon(Material.NETHER_STAR, "Blitz Snapshot", "No capture budget · Click twice to confirm"));
        inventory.setItem(14, icon(Material.RECOVERY_COMPASS, "Full Restore", "Click to confirm reset"));
        inventory.setItem(16, icon(Material.CLOCK, r.paused ? "Resume Work" : "Pause Work", ""));
        inventory.setItem(20, icon(Material.BRICKS, "Build", List.of(onOff(r.build)
                + " · Place and break player builds", "Also allows clearing grass and plants")));
        inventory.setItem(21, icon(Material.SHIELD, "Map Immunity", onOff(r.immunity)));
        inventory.setItem(30, icon(Material.REPEATER, "Auto Restore Timing", List.of(
                "Empty area · eligible immediately", "Players nearby · 30 minutes after the first player edit")));
        inventory.setItem(32, icon(Material.REDSTONE, "Restore Rate", r.rate.name().toLowerCase(Locale.ROOT)));
        inventory.setItem(37, icon(Material.COMPARATOR, "Auto Restore", onOff(r.autoRestore)));
        inventory.setItem(38, icon(Material.CHEST, "Restore Queue", "Inspect chunks, teleport, or restore a chunk now"));
        inventory.setItem(36, icon(Material.ARROW, "Back", ""));
        player.openInventory(inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || event.getRawSlot() < 0
                || event.getRawSlot() >= event.getView().getTopInventory().getSize()) return;
        int slot = event.getRawSlot();
        var original = event.getView().getTopInventory();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!enabled() || !admin(player) || !player.isOnline() || player.getOpenInventory().getTopInventory() != original) return;
            World world = Bukkit.getWorld(menu.world);
            if (world == null) { player.closeInventory(); return; }
            if (menu.region == null) {
                int i = slot + menu.page * 45;
                if (slot < 45 && i < menu.ids.size()) openRegion(player, world, menu.ids.get(i));
                else if (slot == 45 || slot == 53) openList(player, world, menu.page + (slot == 45 ? -1 : 1));
                return;
            }
            if (slot == 36) { openList(player, world, 0); return; }
            Id id = new Id(world.getUID(), menu.region);
            ProtectedRegion shape = worldRegions(world).get(menu.region);
            if (shape == null) { openList(player, world, 0); return; }
            Region r = regions.getOrDefault(id, new Region(id));
            if (slot == 38) { openQueue(player, world, r, 0); return; }
            String option;
            String value;
            switch (slot) {
                case 10 -> { option = "enabled"; value = onOff(!r.enabled); }
                case 12, 13, 14 -> {
                    option = slot == 14 ? "restore" : "snapshot";
                    String confirm = id + ":" + option + ":" + slot;
                    if ((slot == 13 || slot == 14 || r.revision != null) && !confirm.equals(confirmations.remove(player.getUniqueId()))) {
                        confirmations.put(player.getUniqueId(), confirm);
                        tell(player, slot == 13 ? "Click Blitz again to confirm. This can stall server ticks." : "Click again to confirm " + option + ".");
                        return;
                    }
                    value = slot == 13 ? "blitz-confirm" : "confirm";
                }
                case 16 -> { option = r.paused ? "resume" : "pause"; value = ""; }
                case 21 -> { option = "map-immunity"; value = onOff(!r.immunity); }
                case 20 -> { option = "build"; value = onOff(!r.build); }
                case 37 -> { option = "auto-restore"; value = onOff(!r.autoRestore); }
                case 32 -> { option = "restore-rate"; value = Rate.values()[(r.rate.ordinal() + 1) % Rate.values().length].name(); }
                default -> { openRegion(player, world, menu.region); return; }
            }
            try { execute(player, id, shape, option, value); }
            catch (IllegalArgumentException error) { tell(player, error.getMessage()); }
            openRegion(player, world, menu.region);
        });
    }

    @EventHandler
    public void closeMenu(InventoryCloseEvent event) {
        if (event.getInventory().getHolder() instanceof Menu || event.getInventory().getHolder() instanceof QueueMenu)
            confirmations.remove(event.getPlayer().getUniqueId());
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu
                || event.getView().getTopInventory().getHolder() instanceof QueueMenu) event.setCancelled(true);
    }

    private static ItemStack icon(Material material, String title, String detail) {
        return icon(material, title, detail.isEmpty() ? List.of() : List.of(detail));
    }

    private static ItemStack icon(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        item.editMeta(meta -> {
            meta.displayName(Component.text(title, NamedTextColor.AQUA));
            if (!lore.isEmpty()) meta.lore(lore.stream().map(line -> Component.text(line, NamedTextColor.GRAY)).toList());
        });
        return item;
    }

    private static String onOff(boolean value) { return value ? "on" : "off"; }
    private void tell(CommandSender sender, String text) {
        messages.sendComponent(sender, Component.text(text, NamedTextColor.AQUA));
    }

    @Override public void close() {
        closed = true;
        ticker.cancel();
        HandlerList.unregisterAll(this);
        stopJob();
        index.clear();
        discoveries.clear();
        for (Region region : regions.values()) cancelCapture(region);
        suspendedCaptures.clear();
        Map<Id, Settings> finalState = new LinkedHashMap<>();
        for (Region r : regions.values())
            if (r.capture == null || !r.capture.committing) finalState.put(r.id, r.settings());
        submit(() -> { for (var entry : finalState.entrySet()) storage.save(entry.getKey(), entry.getValue()); });
        disk.shutdown();
    }
}
