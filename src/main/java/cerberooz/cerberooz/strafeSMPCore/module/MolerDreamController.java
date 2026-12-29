package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Main-thread ownership/validation; immutable FAWE build requests and journal I/O use dedicated workers. */
public final class MolerDreamController implements Listener, AutoCloseable {
    private static final String ROOT = "items.molers_dream.mole.";
    private static final NamespacedKey COOLDOWN = new NamespacedKey("strafesmpcore", "molers_dream");
    private static final String ENTRY_HORN = "minecraft:item.goat_horn.sound.5"; // Call
    private static final Particle.DustOptions WHITE_DUST = new Particle.DustOptions(Color.WHITE, 1.0f);
    private enum Phase { SCANNING, BUILDING, ENTERING, RECOVERING, ACTIVE, AUDITING, RESTORING, VERIFYING, RETIRED, FAILED }
    record Anchor(UUID world, double x, double y, double z, float yaw, float pitch) {
        static Anchor of(Location at) { return new Anchor(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch()); }
        boolean valid() { return world != null && Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
            && Float.isFinite(yaw) && Float.isFinite(pitch) && Math.abs(x) < 30_000_000 && Math.abs(z) < 30_000_000; }
        Location location() { World found = Bukkit.getWorld(world); return found == null ? null : new Location(found, x, y, z, yaw, pitch); }
    }
    record Saved(int format, UUID id, UUID world, UUID owner, UUID target, MoleChamberGeometry bounds,
                 String phase, String[] original, Map<UUID, Anchor> anchors, long terrainBoot, Set<Long> restored, long cooldownExpiry, long createdOrder, boolean mobTarget) {
        Saved(int format, UUID id, UUID world, UUID owner, UUID target, MoleChamberGeometry bounds,
              String phase, String[] original, Map<UUID, Anchor> anchors, long terrainBoot, Set<Long> restored) {
            this(format, id, world, owner, target, bounds, phase, original, anchors, terrainBoot, restored, 0, 0, false);
        }
        Saved(int format, UUID id, UUID world, UUID owner, UUID target, MoleChamberGeometry bounds,
              String phase, String[] original, Map<UUID, Anchor> anchors, long terrainBoot, Set<Long> restored, long cooldownExpiry) {
            this(format, id, world, owner, target, bounds, phase, original, anchors, terrainBoot, restored, cooldownExpiry, 0, false);
        }
        Saved(int format, UUID id, UUID world, UUID owner, UUID target, MoleChamberGeometry bounds,
              String phase, String[] original, Map<UUID, Anchor> anchors, long terrainBoot, Set<Long> restored, long cooldownExpiry, long createdOrder) {
            this(format, id, world, owner, target, bounds, phase, original, anchors, terrainBoot, restored, cooldownExpiry, createdOrder, false);
        }
        Saved withTerrain(String[] data) { return new Saved(format, id, world, owner, target, bounds, phase, data, anchors, terrainBoot, restored, cooldownExpiry, createdOrder, mobTarget); }
    }
    private static final class Chamber {
        UUID id, world, owner, target;
        MoleChamberGeometry bounds;
        Phase phase;
        final Map<UUID, Anchor> anchors = new HashMap<>();
        final Set<ChunkKey> chunks = new HashSet<>();
        final Set<ChunkKey> loadingChunks = new HashSet<>();
        boolean loading, loaded, saving, loadFailed, durable, abortRequested, editing;
        boolean mobTarget, mobReturning;
        final AtomicBoolean cancelBuild = new AtomicBoolean();
        int candidate, generation, saves;
        long deadline, retryAt, cooldownExpiry, createdOrder, castStarted, castReadyAt, nextParticle, terrainBoot;
        double tetherSquared;
        int centerX, centerY, centerZ;
        MoleProtectionBridge.Permit permit;
        MoleCastEffects castEffects;
        boolean targetNotified;
        long nextEffects;
        World world() { return Bukkit.getWorld(world); }
        Saved saved() { return new Saved(2, id, world, owner, target, bounds, phase.name(),
            null, Map.copyOf(anchors), terrainBoot,
            Set.of(), cooldownExpiry, createdOrder, mobTarget); }
    }
    private record ChunkKey(UUID world, int x, int z) { }
    private static final class Pin { final Chunk chunk; final boolean owned; int count;
        Pin(Chunk chunk, boolean owned) { this.chunk = chunk; this.owned = owned; } }
    private record Settings(int cooldown, int centerY, int capacity, long budget, int timeout, int windup, double tether) { }
    private final JavaPlugin plugin;
    private final Messages messages;
    private final TeamService teams;
    private final BattleService battles;
    private final Predicate<ItemStack> isItem;
    private final Supplier<YamlConfiguration> config;
    private final MoleProtectionBridge protection;
    private final MoleChamberJournal journal;
    private final MoleAsyncBuilder builder;
    private final NamespacedKey cooldownUntil;
    private final Map<UUID, Chamber> live = new LinkedHashMap<>(), retired = new HashMap<>();
    private final Map<UUID, Set<UUID>> returnIndex = new HashMap<>();
    private final Map<ChunkKey, Set<Chamber>> index = new HashMap<>();
    private final Map<ChunkKey, Pin> pins = new HashMap<>();
    private final Map<ChunkKey, Integer> loadingPins = new HashMap<>();
    private final Map<UUID, Chamber> pending = new HashMap<>();
    private final Map<UUID, Location> internalMoves = new HashMap<>();
    private final Map<UUID, UUID> rescueInFlight = new HashMap<>();
    private final Map<UUID, Long> nextRescue = new HashMap<>();
    private record Feedback(String key, long sentAt) { }
    private final Map<UUID, Feedback> feedback = new HashMap<>();
    private final Map<UUID, Long> durableCooldowns = new HashMap<>();
    private final PriorityQueue<Chamber> cooldownRecords = new PriorityQueue<>(java.util.Comparator.comparingLong(c -> c.cooldownExpiry));
    private final Set<UUID> cooldownQueued = new HashSet<>();
    private Deque<Saved> startup;
    private final BukkitTask task;
    private Chamber job;
    private boolean loaded, healthy = true, closed;
    private long nextOrder;
    private YamlConfiguration settingsSource;
    private Settings settings;

    MolerDreamController(JavaPlugin plugin, Messages messages, TeamService teams, Predicate<ItemStack> isItem,
                         Supplier<YamlConfiguration> config) {
        this.plugin = plugin; this.messages = messages; this.teams = teams; this.isItem = isItem; this.config = config;
        battles = plugin instanceof StrafeSMPCore core ? core.getBattles() : null;
        protection = new MoleProtectionBridge(plugin);
        cooldownUntil = new NamespacedKey(plugin, "molers_dream_ready_at");
        journal = new MoleChamberJournal(plugin.getDataFolder().toPath().resolve("mole-chambers"));
        builder = new MoleAsyncBuilder();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        journal.load().whenComplete((records, error) -> main(() -> {
            if (error != null) { fail(null, error); return; }
            startup = new ArrayDeque<>(records);
        }));
    }

    private Settings settings() {
        YamlConfiguration source = config.get();
        if (settings == null || settingsSource != source) {
            settings = new Settings(clamp(source.getInt(ROOT + "cooldown-seconds", 300), 1, 86400), source.getInt(ROOT + "center-y", 0),
                clamp(source.getInt(ROOT + "max-live-chambers", 4), 1, 16),
                (long)(Math.max(.25, Math.min(4, finite(source.getDouble(ROOT + "work-budget-ms", 2), 2))) * 1_000_000),
                clamp(source.getInt(ROOT + "preparation-timeout-seconds", 120), 1, 300),
                clamp(source.getInt(ROOT + "cast-seconds", 5), 0, 60),
                Math.max(3, Math.min(64, finite(source.getDouble(ROOT + "tether-range", 50), 50))));
            settingsSource = source;
        }
        return settings;
    }
    private static double finite(double value, double fallback) { return Double.isFinite(value) ? value : fallback; }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    public boolean busy(Player player) { return !loaded && healthy || pending.containsKey(player.getUniqueId())
        || rescueInFlight.containsKey(player.getUniqueId()) || at(player.getLocation()) != null; }
    private Chamber at(Location at) {
        if (index.isEmpty() || at == null) return null;
        World world = at.getWorld();
        return world == null ? null : atCoordinates(world.getUID(), at.getX(), at.getY(), at.getZ());
    }
    private Chamber atBlock(org.bukkit.block.Block block) {
        if (index.isEmpty()) return null;
        return atCoordinates(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
    }
    private Chamber atCoordinates(UUID world, double x, double y, double z) {
        Set<Chamber> candidates = index.get(new ChunkKey(world, Location.locToBlock(x) >> 4, Location.locToBlock(z) >> 4));
        Chamber waiting = null;
        if (candidates != null) for (Chamber chamber : candidates) if (chamber.bounds.contains(x, y, z)) {
            if (live.containsKey(chamber.id)) return chamber;
            waiting = chamber;
        }
        return waiting;
    }
    private boolean locked(Location at) { Chamber c = at(at); return c != null && c.phase != Phase.ACTIVE && c.phase != Phase.AUDITING; }
    private boolean lockedBlock(org.bukkit.block.Block block) { Chamber c = atBlock(block); return c != null && c.phase != Phase.ACTIVE && c.phase != Phase.AUDITING; }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interact(PlayerInteractEntityEvent event) {
        if (event.getHand() != EquipmentSlot.HAND || !(event.getRightClicked() instanceof LivingEntity target)
                || !(target instanceof Player || target instanceof Mob)
                || !isItem.test(event.getPlayer().getInventory().getItemInMainHand())) return;
        event.setCancelled(true);
        Player actor = event.getPlayer();
        if (!config.get().getBoolean("items.molers_dream.enabled", true)
                || !plugin.getConfig().getBoolean("modules.custom-items.enabled", true)) return;
        if (!Bukkit.getPluginManager().isPluginEnabled("FastAsyncWorldEdit")) { tell(actor, "requires-fawe"); return; }
        long remaining = Math.max(actor.getPersistentDataContainer().getOrDefault(cooldownUntil, PersistentDataType.LONG, 0L),
            durableCooldowns.getOrDefault(actor.getUniqueId(), 0L)) - System.currentTimeMillis();
        if (remaining > 0) { tell(actor, "cooldown", Map.of("seconds", (remaining + 999) / 1000)); return; }
        Chamber selected = pending.get(actor.getUniqueId());
        if (selected != null && actor.getUniqueId().equals(selected.owner)) { tell(actor, "busy"); return; }
        if (!loaded || !healthy || closed || retired.size() >= 20_000) { tell(actor, "unavailable"); return; }
        if (live.size() >= settings().capacity()) { tell(actor, "no-arenas"); return; }
        if (job != null) { tell(actor, "arena-not-ready"); return; }
        if (busy(actor) || pending.containsKey(target.getUniqueId()) || at(target.getLocation()) != null
                || target instanceof Player player && busy(player) || !eligible(actor, target)) { tell(actor, "invalid-target"); return; }
        MoleProtectionBridge.Permit permit = target instanceof Player player ? protection.permit(actor, player) : protection.mobPermit(actor, (Mob)target);
        if (permit == null) { tell(actor, "protection-unavailable"); return; }
        if (!permit.pvp(actor.getLocation()) || !permit.pvp(target.getLocation())) { tell(actor, "protected"); return; }
        OptionalInt safeY = MoleChamberGeometry.safeCenterY(actor.getWorld(), settings().centerY());
        if (safeY.isEmpty()) { tell(actor, "unavailable"); return; }
        Chamber c = new Chamber(); c.id = UUID.randomUUID(); c.world = actor.getWorld().getUID();
        c.createdOrder = nextOrder = Math.max(System.currentTimeMillis(), nextOrder + 1);
        c.owner = actor.getUniqueId(); c.target = target.getUniqueId(); c.permit = permit; c.phase = Phase.SCANNING;
        c.mobTarget = target instanceof Mob;
        c.centerX = actor.getLocation().getBlockX(); c.centerZ = actor.getLocation().getBlockZ();
        c.centerY = safeY.getAsInt();
        c.castStarted = System.nanoTime();
        c.castReadyAt = c.castStarted + TimeUnit.SECONDS.toNanos(settings().windup());
        c.tetherSquared = settings().tether() * settings().tether();
        c.deadline = c.castStarted + TimeUnit.SECONDS.toNanos(Math.max(settings().timeout(), settings().windup() + 1));
        c.anchors.put(c.owner, Anchor.of(actor.getLocation())); c.anchors.put(c.target, Anchor.of(target.getLocation()));
        live.put(c.id, c); pending.put(c.owner, c); pending.put(c.target, c); indexAnchors(c);
        job = c; tell(actor, "preparing"); candidate(c);
        if (live.get(c.id) == c && !c.abortRequested) {
            c.castEffects = new MoleCastEffects(target);
            c.castEffects.refresh();
            c.targetNotified = true;
            if (target instanceof Player player) tell(player, "target-selected");
        }
    }

    private boolean eligible(Player a, LivingEntity b) {
        return stableEligible(a, b) && a.hasLineOfSight(b) && a.getLocation().distanceSquared(b.getLocation()) <= 9
            && outsideOtherChamber(a) && outsideOtherChamber(b);
    }
    private boolean castEligible(Chamber c) {
        Player a = Bukkit.getPlayer(c.owner); LivingEntity b = target(c);
        return stableEligible(a, b) && a.getWorld().getUID().equals(c.world)
            && a.getLocation().distanceSquared(b.getLocation()) <= c.tetherSquared
            && outsideOtherChamber(a) && outsideOtherChamber(b)
            && c.permit != null && c.permit.valid() && c.permit.pvp(a.getLocation()) && c.permit.pvp(b.getLocation());
    }
    private void cancelCast(Chamber c, String reason) {
        endCast(c, true);
        if (!c.abortRequested) {
            c.abortRequested = true; c.cancelBuild.set(true);
            pending.remove(c.owner, c); pending.remove(c.target, c);
            Player actor = Bukkit.getPlayer(c.owner); if (actor != null) tell(actor, reason);
        }
        // Keep construction tickets until FAWE has finished flushing, even when the cast is cancelled.
        if (!c.editing && !c.saving) { if (c.durable) rollback(c, reason); else abandon(c, reason); }
    }
    private void updateCast(Chamber c) {
        if (c.abortRequested) { cancelCast(c, "interrupted"); return; }
        if (System.nanoTime() >= c.deadline || !castEligible(c)) { cancelCast(c, "interrupted"); return; }
        long now = System.nanoTime();
        if (c.castEffects != null && now >= c.nextEffects) {
            c.nextEffects = now + TimeUnit.SECONDS.toNanos(1);
            c.castEffects.refresh();
        }
        if (now < c.nextParticle) return;
        c.nextParticle = now + TimeUnit.MILLISECONDS.toNanos(100);
        LivingEntity target = target(c);
        Location origin = target.getLocation(); double progress = (now - c.castStarted) / 1_000_000_000.0;
        for (int point = 0; point < 4; point++) {
            double angle = progress * Math.PI * 3 + point * Math.PI / 2;
            Location at = origin.clone().add(Math.cos(angle) * .65, .2 + ((progress + point * .25) % 1) * 1.6, Math.sin(angle) * .65);
            origin.getWorld().spawnParticle(Particle.DUST, at, 1, 0, 0, 0, 0, WHITE_DUST);
        }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void castEffectChanged(EntityPotionEffectEvent event) {
        Chamber c = pending.get(event.getEntity().getUniqueId());
        if (c != null && c.target.equals(event.getEntity().getUniqueId()) && c.castEffects != null)
            c.castEffects.changed(event);
    }
    private void endCast(Chamber c, boolean escaped) {
        if (c.castEffects != null) { c.castEffects.close(); c.castEffects = null; }
        if (c.targetNotified) {
            c.targetNotified = false;
            Player player = Bukkit.getPlayer(c.target);
            if (escaped && player != null && player.isOnline()) tell(player, "target-escaped");
        }
    }
    private boolean outsideOtherChamber(LivingEntity entity) {
        Chamber c = at(entity.getLocation());
        return c == null || pending.get(entity.getUniqueId()) == c;
    }
    private LivingEntity target(Chamber c) {
        if (!c.mobTarget) return Bukkit.getPlayer(c.target);
        Entity found = Bukkit.getEntity(c.target); return found instanceof Mob mob ? mob : null;
    }
    private boolean stableEligible(Player a, LivingEntity b) {
        if (a == null || b == null || a == b || !a.isOnline() || a.isDead() || b.isDead()
                || a.getGameMode() != GameMode.SURVIVAL || a.isInvulnerable() || b.isInvulnerable()
                || a.isInsideVehicle() || b.isInsideVehicle() || !a.getPassengers().isEmpty() || !b.getPassengers().isEmpty()
                || a.getWorld() != b.getWorld()) return false;
        if (a.getWorld().getName().equalsIgnoreCase(plugin.getConfig().getString("battles.arena-world", "teambattles"))) return false;
        if (battles != null && !battles.canEnterSurvivalAbility(a)) return false;
        if (b instanceof Mob mob) {
            if (!mob.isValid() || mob.hasMetadata("NPC") || mob.isLeashed() || !Double.isFinite(mob.getWidth()) || !Double.isFinite(mob.getHeight())
                    || mob.getWidth() > 3 || mob.getHeight() > 3) return false;
            return !(mob instanceof Tameable pet) || pet.getOwnerUniqueId() == null || !friendlyOwner(a, pet.getOwnerUniqueId());
        }
        if (!(b instanceof Player player) || !player.isOnline() || player.getGameMode() != GameMode.SURVIVAL || !a.getWorld().getPVP() || !a.canSee(player)
                || battles != null && !battles.canEnterSurvivalAbility(player)) return false;
        Team first = teams.byPlayer(a.getUniqueId()), second = teams.byPlayer(player.getUniqueId());
        if (first != null && second != null && (first.id().equals(second.id()) || teams.alliances().areAllied(first, second))) return false;
        return protection.pvpEligible(a) && protection.pvpEligible(player);
    }
    private boolean friendlyOwner(Player actor, UUID owner) {
        if (actor.getUniqueId().equals(owner)) return true;
        Team a = teams.byPlayer(actor.getUniqueId()), b = teams.byPlayer(owner);
        return a != null && b != null && (a.id().equals(b.id()) || teams.alliances().areAllied(a, b));
    }

    private void candidate(Chamber c) {
        unindex(c); releasePins(c); c.loaded = c.loading = c.loadFailed = false; c.generation++;
        if (System.nanoTime() >= c.deadline) { abandon(c, "interrupted"); return; }
        if (c.candidate >= 9) { abandon(c, "protected"); return; }
        int[][] offsets = {{0,0},{48,0},{0,48},{-48,0},{0,-48},{48,48},{-48,48},{-48,-48},{48,-48}};
        int[] offset = offsets[c.candidate++];
        c.bounds = MoleChamberGeometry.centered(c.centerX + offset[0], c.centerY, c.centerZ + offset[1]);
        World world = c.world();
        if (world == null) { abandon(c, "unavailable"); return; }
        if (!c.permit.regionClear(world, c.bounds)) { candidate(c); return; }
        index(c); loadChunks(c);
    }
    private void tick() {
        if (closed) return;
        if (!loaded) {
            if (startup == null || !healthy) return;
            long until = System.nanoTime() + settings().budget(); int count = 0;
            try {
                while (!startup.isEmpty() && count++ < 16 && System.nanoTime() < until) recover(startup.removeFirst());
                if (startup.isEmpty()) {
                    startup = null; loaded = true;
                    for (Player player : Bukkit.getOnlinePlayers()) {
                        applyCooldown(player);
                        if (returnIndex.containsKey(player.getUniqueId())) nextRescue.put(player.getUniqueId(), 0L);
                    }
                }
            } catch (RuntimeException invalid) { startup = null; fail(null, invalid); }
            return;
        }
        long now = System.currentTimeMillis();
        for (int count = 0; count < 4 && !cooldownRecords.isEmpty() && cooldownRecords.peek().cooldownExpiry <= now; count++) {
            if (cooldownRecords.peek().saving) break;
            Chamber expired = cooldownRecords.remove(); cooldownQueued.remove(expired.id);
            durableCooldowns.remove(expired.owner, expired.cooldownExpiry);
            if (expired.phase == Phase.RETIRED && expired.terrainBoot == 0 && expired.anchors.isEmpty() && !expired.saving) deleteRetired(expired);
        }
        if (job != null) {
            Chamber current = job;
            if (current.phase == Phase.SCANNING || current.phase == Phase.BUILDING || current.phase == Phase.ENTERING) updateCast(current);
            boolean preparing = current.phase == Phase.SCANNING || current.phase == Phase.BUILDING || current.phase == Phase.ENTERING;
            if (job == current && (!current.abortRequested || !preparing) && !current.saving && !current.loading && !current.editing) {
                if (current.loadFailed) {
                    cancelCast(current, "interrupted");
                } else if (current.loaded) work(current);
                else loadChunks(current);
            }
        }
        // Only returning players are retained here; cooldowns do not need a polling task.
        int checked = 0;
        long rescueBudget = System.nanoTime() + settings().budget();
        if (!nextRescue.isEmpty()) for (UUID id : new ArrayList<>(nextRescue.keySet())) {
            if (checked >= 4 || System.nanoTime() >= rescueBudget) break;
            if (now < nextRescue.get(id)) continue;
            Player player = Bukkit.getPlayer(id);
            if (player == null) { nextRescue.remove(id); continue; }
            if (rescueInFlight.containsKey(id) || rescueInFlight.size() >= 4) continue;
            checked++;
            rescue(player);
        }
    }

    private void work(Chamber c) {
        if (c.abortRequested) { cancelCast(c, "interrupted"); return; }
        if (c.phase == Phase.SCANNING) {
            if (!castEligible(c)) { abandon(c, "interrupted"); return; }
            if (!c.permit.regionClear(c.world(), c.bounds)) { candidate(c); return; }
            c.phase = Phase.BUILDING;
            save(c, () -> { c.durable = true; if (c.abortRequested) rollback(c, "interrupted"); else startBuild(c); });
        } else if (c.phase == Phase.ENTERING && System.nanoTime() >= c.castReadyAt) transfer(c);
    }

    private void startBuild(Chamber c) {
        if (!c.durable) { fail(c, new IllegalStateException("Mole build requires durable entry metadata")); return; }
        if (!castEligible(c) || !c.permit.regionClear(c.world(), c.bounds)) { rollback(c, "protected"); return; }
        c.editing = true;
        try {
            builder.build(c.world(), c.bounds, c.cancelBuild).whenComplete((complete, error) -> main(() -> {
                c.editing = false;
                if (error != null || !Boolean.TRUE.equals(complete) || c.abortRequested) {
                    if (error != null) plugin.getLogger().warning("Moler's Dream FAWE build failed; partial terrain is permanent and entry was cancelled.");
                    rollback(c, "interrupted"); return;
                }
                if (!c.permit.valid() || !c.permit.regionClear(c.world(), c.bounds)) { rollback(c, "protected"); return; }
                c.phase = Phase.ENTERING;
            }));
        } catch (RuntimeException | LinkageError error) {
            c.editing = false; rollback(c, "interrupted");
        }
    }

    private void transfer(Chamber c) {
        Player a = Bukkit.getPlayer(c.owner); LivingEntity b = target(c);
        World world = c.world();
        if (System.nanoTime() >= c.deadline || world == null || !castEligible(c)
                || !c.permit.pvp(a.getLocation()) || !c.permit.pvp(b.getLocation())
                || !c.permit.regionClear(world, c.bounds)) { rollback(c, "interrupted"); return; }
        Location first = c.bounds.spawn(world, true), second = c.bounds.spawn(world, false);
        Location departure = b.getLocation().clone();
        if (!c.permit.pvp(first) || !c.permit.pvp(second)
                || !move(a, first) || !near(a, first) || !stableEligible(a, b)
                || !c.permit.pvp(b.getLocation()) || !move(b, second) || !near(b, second) || !near(a, first) || !stableEligible(a, b)) {
            rollback(c, "interrupted"); return;
        }
        endCast(c, false);
        playEntryHorn(departure, a, b);
        c.phase = Phase.ACTIVE;
        c.cooldownExpiry = System.currentTimeMillis() + settings().cooldown() * 1000L;
        unindexAnchors(c); c.anchors.clear(); c.phase = Phase.RETIRED; c.terrainBoot = 0;
        save(c, () -> {
            pending.remove(c.owner, c); pending.remove(c.target, c); job = null;
            c.permit = null;
            rememberCooldown(c); applyCooldown(a);
            retire(c);
            tell(a, "activated"); if (b instanceof Player player && player.isOnline()) tell(player, "pulled");
        });
    }
    private void playEntryHorn(Location departure, Player caster, LivingEntity target) {
        Set<UUID> listeners = new HashSet<>();
        if (caster.isOnline()) {
            listeners.add(caster.getUniqueId());
            caster.playSound(caster.getLocation(), ENTRY_HORN, SoundCategory.RECORDS, 1.0f, 1.0f);
        }
        if (target instanceof Player player && player.isOnline() && listeners.add(player.getUniqueId()))
            player.playSound(player.getLocation(), ENTRY_HORN, SoundCategory.RECORDS, 1.0f, 1.0f);
        World source = departure.getWorld();
        if (source == null) return;
        for (Player player : source.getNearbyPlayers(departure, 32)) {
            Location at = player.getLocation();
            if (player.isOnline() && at.getWorld() == source && at.distanceSquared(departure) <= 32 * 32
                    && listeners.add(player.getUniqueId()))
                player.playSound(departure, ENTRY_HORN, SoundCategory.RECORDS, 1.0f, 1.0f);
        }
    }
    private static boolean near(LivingEntity entity, Location at) {
        return (entity instanceof Player player ? player.isOnline() : entity.isValid()) && !entity.isDead()
            && entity.getWorld() == at.getWorld() && entity.getLocation().distanceSquared(at) < 1;
    }
    private void rememberCooldown(Chamber c) {
        if (c.cooldownExpiry <= System.currentTimeMillis()) return;
        durableCooldowns.merge(c.owner, c.cooldownExpiry, Math::max);
        if (cooldownQueued.add(c.id)) cooldownRecords.add(c);
    }
    private void applyCooldown(Player player) {
        long old = player.getPersistentDataContainer().getOrDefault(cooldownUntil, PersistentDataType.LONG, 0L);
        long expiry = Math.max(old, durableCooldowns.getOrDefault(player.getUniqueId(), 0L));
        long remaining = expiry - System.currentTimeMillis();
        if (remaining <= 0) return;
        if (expiry > old) player.getPersistentDataContainer().set(cooldownUntil, PersistentDataType.LONG, expiry);
        player.setCooldown(COOLDOWN, (int)Math.min(Integer.MAX_VALUE, (remaining + 49) / 50));
    }
    /** Clear every source of this ability's cooldown; durable I/O remains on the journal worker. */
    public CompletableFuture<Void> resetCooldown(Player player) {
        if (!loaded || !healthy || closed) return CompletableFuture.failedFuture(new IllegalStateException("Mole cooldown storage is unavailable"));
        UUID owner = player.getUniqueId();
        List<Chamber> records = java.util.stream.Stream.concat(live.values().stream(), retired.values().stream())
            .filter(c -> c.owner.equals(owner) && c.cooldownExpiry > 0).distinct().toList();
        cooldownRecords.removeIf(c -> c.owner.equals(owner));
        for (Chamber c : records) { cooldownQueued.remove(c.id); c.cooldownExpiry = 0; }
        durableCooldowns.remove(owner);
        player.getPersistentDataContainer().remove(cooldownUntil);
        player.setCooldown(COOLDOWN, 0);
        return CompletableFuture.allOf(records.stream().map(c -> save(c, () -> {
            if (c.phase == Phase.RETIRED && !live.containsKey(c.id) && c.anchors.isEmpty()) deleteRetired(c);
        })).toArray(CompletableFuture[]::new));
    }
    private boolean move(LivingEntity entity, Location destination) {
        internalMoves.put(entity.getUniqueId(), destination);
        try {
            boolean moved = entity instanceof Player player ? protection.teleport(player, destination)
                : entity.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN);
            if (moved) entity.setFallDistance(0);
            return moved;
        } finally { internalMoves.remove(entity.getUniqueId()); }
    }
    private void tell(Player player, String key) { tell(player, key, Map.of()); }
    private void tell(Player player, String key, Map<String, ?> values) {
        long now = System.nanoTime(); Feedback previous = feedback.get(player.getUniqueId());
        if (previous != null && previous.key().equals(key) && now - previous.sentAt() < TimeUnit.SECONDS.toNanos(2)) return;
        feedback.put(player.getUniqueId(), new Feedback(key, now));
        messages.sendWithoutPrefix(player, "custom-items.mole." + key, values);
    }

    private CompletableFuture<Void> save(Chamber c, Runnable complete) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        c.saves++; c.saving = true;
        Phase expected = c.phase; int generation = c.generation;
        journal.save(c.saved()).whenComplete((ignored, error) -> main(() -> {
            c.saves--; c.saving = c.saves > 0;
            if (error != null) { fail(c, error); result.completeExceptionally(error); return; }
            try {
                if (c.phase == expected && c.generation == generation) complete.run();
                result.complete(null);
            } catch (RuntimeException errorInCallback) {
                fail(c, errorInCallback); result.completeExceptionally(errorInCallback);
            }
        }));
        return result;
    }
    private void fail(Chamber c, Throwable error) {
        healthy = false;
        if (c != null) {
            endCast(c, true);
            c.phase = Phase.FAILED; c.retryAt = Long.MAX_VALUE;
            c.permit = null;
            pending.remove(c.owner, c); pending.remove(c.target, c);
            if (job == c) job = null;
            c.cancelBuild.set(true);
            unindex(c); live.remove(c.id); retired.put(c.id, c);
            if (!c.editing) releasePins(c);
            for (UUID id : c.anchors.keySet()) if (Bukkit.getPlayer(id) != null) nextRescue.put(id, 0L);
        }
        plugin.getLogger().log(java.util.logging.Level.SEVERE,
            "Moler's Dream entry metadata failed. Casting disabled; repair storage and restart. Terrain is permanent.", error);
    }
    private void recover(Saved saved) {
        if ((saved.format() != 1 && saved.format() != 2) || saved.id() == null || saved.world() == null
                || saved.bounds() == null || saved.owner() == null || saved.target() == null || saved.phase() == null
                || saved.anchors() == null || saved.anchors().size() > 64
                || Math.abs((long)saved.bounds().x()) > 29_999_980 || Math.abs((long)saved.bounds().z()) > 29_999_980
                || Math.abs((long)saved.bounds().y()) > 10_000)
            throw new IllegalStateException("Invalid mole chamber recovery metadata");
        Phase.valueOf(saved.phase());
        if (saved.anchors().entrySet().stream().anyMatch(e -> e.getKey() == null || e.getValue() == null || !e.getValue().valid()))
            throw new IllegalStateException("Invalid mole return anchor");
        Chamber c = new Chamber(); c.id = saved.id(); c.world = saved.world(); c.owner = saved.owner(); c.target = saved.target();
        c.mobTarget = saved.mobTarget(); c.bounds = saved.bounds(); c.phase = Phase.RETIRED;
        c.terrainBoot = 0; c.cooldownExpiry = saved.cooldownExpiry(); c.createdOrder = saved.createdOrder();
        nextOrder = Math.max(nextOrder, c.createdOrder); c.anchors.putAll(saved.anchors());
        if (c.mobTarget) c.anchors.remove(c.target);
        rememberCooldown(c); indexAnchors(c); retired.put(c.id, c);
        // Migration deliberately leaves existing terrain as-is. Persist format 2 before deleting old snapshots.
        save(c, () -> {
            for (UUID id : c.anchors.keySet()) if (Bukkit.getPlayer(id) != null) nextRescue.put(id, 0L);
            if (c.anchors.isEmpty() && c.cooldownExpiry <= System.currentTimeMillis()) deleteRetired(c);
        });
    }
    private void abandon(Chamber c, String message) {
        endCast(c, true);
        if (c.durable) { rollback(c, message); return; }
        pending.remove(c.owner, c); pending.remove(c.target, c); live.remove(c.id); unindex(c); unindexAnchors(c);
        c.generation++; releasePins(c); if (job == c) job = null;
        Player owner = Bukkit.getPlayer(c.owner); if (owner != null && !c.abortRequested) tell(owner, message);
    }
    private void rollback(Chamber c, String message) {
        endCast(c, true);
        if (c.editing || c.saving && (c.phase == Phase.BUILDING || c.phase == Phase.ENTERING)) { cancelCast(c, message); return; }
        if (!c.durable) { abandon(c, message); return; }
        pending.remove(c.owner, c); pending.remove(c.target, c);
        c.phase = Phase.RETIRED; c.terrainBoot = 0; c.permit = null; c.cooldownExpiry = 0;
        returnMob(c); if (c.mobTarget) c.anchors.remove(c.target);
        save(c, () -> retire(c));
        Player owner = Bukkit.getPlayer(c.owner); if (owner != null && !c.abortRequested) tell(owner, message);
    }
    private void retire(Chamber c) {
        c.permit = null;
        unindex(c); releasePins(c); live.remove(c.id); retired.put(c.id, c); if (job == c) job = null;
        pending.remove(c.owner, c); pending.remove(c.target, c);
        for (UUID id : c.anchors.keySet()) if (Bukkit.getPlayer(id) != null) nextRescue.putIfAbsent(id, 0L);
        if (c.anchors.isEmpty() && c.terrainBoot == 0 && c.cooldownExpiry <= System.currentTimeMillis()) deleteRetired(c);
    }
    private void deleteRetired(Chamber c) {
        journal.delete(c.id).whenComplete((ignored, error) -> main(() -> {
            if (error != null) { fail(null, error); return; }
            retired.remove(c.id, c); unindexAnchors(c); unindex(c);
        }));
    }
    private void indexAnchors(Chamber c) {
        for (UUID player : c.anchors.keySet()) if (!c.mobTarget || !player.equals(c.target))
            returnIndex.computeIfAbsent(player, ignored -> new HashSet<>()).add(c.id);
    }
    private void unindexAnchors(Chamber c) {
        for (UUID id : c.anchors.keySet()) {
            Set<UUID> records = returnIndex.get(id); if (records == null) continue;
            records.remove(c.id); if (records.isEmpty()) returnIndex.remove(id);
        }
    }
    private void clearAnchor(Chamber c, UUID id) {
        c.anchors.remove(id);
        Set<UUID> records = returnIndex.get(id);
        if (records != null) { records.remove(c.id); if (records.isEmpty()) returnIndex.remove(id); }
        if (c.phase == Phase.RETIRED && c.anchors.isEmpty() && c.terrainBoot == 0 && c.cooldownExpiry <= System.currentTimeMillis()) deleteRetired(c);
        else save(c, () -> {});
    }
    private void remember(Chamber c, Player player, Location before) {
        if (c.anchors.containsKey(player.getUniqueId())) return;
        if (c.anchors.size() >= 64) return;
        Location safe = before != null && before.getWorld() != null && !in(c, before) ? before
            : player.getWorld().getSpawnLocation();
        c.anchors.put(player.getUniqueId(), Anchor.of(safe)); indexAnchors(c);
        save(c, () -> {});
    }
    private void evacuate(Chamber c) {
        World world = c.world(); if (world == null || !c.loaded) return;
        returnMob(c);
        for (Entity entity : world.getNearbyEntities(c.bounds.box())) {
            if (!(entity instanceof Player player)) continue;
            if (!in(c, player.getLocation()) || player.isDead()) continue;
            remember(c, player, null); nextRescue.putIfAbsent(player.getUniqueId(), 0L);
        }
    }
    private void returnMob(Chamber c) {
        if (!c.mobTarget || c.mobReturning || c.phase == Phase.ACTIVE || c.phase == Phase.AUDITING) return;
        LivingEntity mob = target(c); Anchor anchor = c.anchors.get(c.target);
        if (mob == null || !mob.isValid() || mob.isDead() || !in(c, mob.getLocation()) || anchor == null) return;
        Location destination = anchor.location(); if (destination == null) return;
        c.mobReturning = true;
        try {
            destination.getWorld().getChunkAtAsync(destination.getBlockX() >> 4, destination.getBlockZ() >> 4, false)
                .orTimeout(5, TimeUnit.SECONDS).whenComplete((chunk, error) -> main(() -> {
                    c.mobReturning = false;
                    if (error != null || chunk == null || c.phase == Phase.ACTIVE || c.phase == Phase.AUDITING
                            || target(c) != mob || !mob.isValid() || mob.isDead() || !in(c, mob.getLocation())) return;
                    Location safe = safeDestination(destination, mob);
                    if (safe != null) move(mob, safe);
                }));
        } catch (RuntimeException unavailable) { c.mobReturning = false; }
    }
    private boolean mobFits(LivingEntity mob, Location at) {
        if (!Double.isFinite(mob.getWidth()) || !Double.isFinite(mob.getHeight()) || mob.getWidth() > 3 || mob.getHeight() > 3) return false;
        double half = mob.getWidth() / 2;
        for (int x = (int)Math.floor(at.getX() - half); x <= (int)Math.floor(at.getX() + half - .001); x++)
            for (int z = (int)Math.floor(at.getZ() - half); z <= (int)Math.floor(at.getZ() + half - .001); z++) {
                if (!at.getWorld().isChunkLoaded(x >> 4, z >> 4)) return false;
                for (int y = at.getBlockY(); y < Math.ceil(at.getY() + mob.getHeight()); y++)
                    if (!at.getWorld().getBlockAt(x, y, z).isPassable()) return false;
            }
        return true;
    }
    private void rescue(Player player) {
        UUID id = player.getUniqueId(); nextRescue.put(id, System.currentTimeMillis() + 1000);
        if (!loaded || !player.isOnline() || player.isDead() || rescueInFlight.containsKey(id)) return;
        Set<UUID> records = returnIndex.get(id);
        if (records == null) { nextRescue.remove(id); return; }
        Chamber current = at(player.getLocation());
        // A new, durably entered chamber at the same coordinates supersedes older tombstones.
        if (current != null && current.phase == Phase.RECOVERING) return;
        if (current != null && (current.phase == Phase.ACTIVE || current.phase == Phase.AUDITING) && current.anchors.containsKey(id)) {
            nextRescue.remove(id); return;
        }
        int cleared = 0;
        for (UUID record : new HashSet<>(records)) {
            Chamber c = live.get(record); if (c == null) c = retired.get(record);
            if (c == null) continue;
            if (c.phase == Phase.ACTIVE || c.phase == Phase.AUDITING || c.phase == Phase.SCANNING || c.phase == Phase.RECOVERING) continue;
            if (!in(c, player.getLocation())) {
                if (c.phase == Phase.RETIRED && cleared++ < 4) clearAnchor(c, id);
                continue;
            }
            Location destination = c.anchors.get(id).location();
            if (destination == null) destination = player.getWorld().getSpawnLocation();
            returnSafely(player, c, destination, 0); return;
        }
        if (cleared == 0) nextRescue.remove(id);
    }
    private void returnSafely(Player player, Chamber c, Location destination, int fallback) {
        UUID id = player.getUniqueId(); World world = destination.getWorld();
        UUID attempt = rescueInFlight.computeIfAbsent(id, ignored -> UUID.randomUUID());
        CompletableFuture<Chunk> load;
        try { load = world.getChunkAtAsync(destination.getBlockX() >> 4, destination.getBlockZ() >> 4, false); }
        catch (RuntimeException unavailable) {
            rescueInFlight.remove(id, attempt); nextRescue.put(id, System.currentTimeMillis() + 5000); return;
        }
        load.orTimeout(5, TimeUnit.SECONDS)
            .whenComplete((chunk, error) -> main(() -> {
                // A quit/rejoin can start a new return while this session's chunk future is still outstanding.
                if (!attempt.equals(rescueInFlight.get(id))) return;
                if (!player.isOnline() || Bukkit.getPlayer(id) != player) {
                    rescueInFlight.remove(id, attempt);
                    if (Bukkit.getPlayer(id) == null) nextRescue.remove(id);
                    return;
                }
                if (c.phase == Phase.ACTIVE || c.phase == Phase.AUDITING || c.phase == Phase.RECOVERING) {
                    rescueInFlight.remove(id, attempt); return;
                }
                // The player may have escaped or another successful recovery may already have returned them.
                if (!in(c, player.getLocation())) { rescueInFlight.remove(id, attempt); return; }
                try {
                    Location safe = error == null && chunk != null ? safeDestination(destination) : null;
                    if (safe != null && move(player, safe) && !in(c, player.getLocation())) {
                        rescueInFlight.remove(id, attempt); nextRescue.remove(id);
                        if (c.phase == Phase.RETIRED) clearAnchor(c, id);
                        return;
                    }
                } catch (RuntimeException unavailable) {
                    rescueInFlight.remove(id, attempt); nextRescue.put(id, System.currentTimeMillis() + 5000); return;
                }
                if (fallback == 0) { returnSafely(player, c, player.getWorld().getSpawnLocation(), 1); return; }
                rescueInFlight.remove(id, attempt); nextRescue.put(id, System.currentTimeMillis() + 5000);
            }));
    }
    private Location safeDestination(Location preferred) {
        return safeDestination(preferred, null);
    }
    private Location safeDestination(Location preferred, LivingEntity mob) {
        World world = preferred.getWorld();
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            int x = preferred.getBlockX() + dx, z = preferred.getBlockZ() + dz;
            if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
            int y = preferred.getBlockY();
            for (int dy = 0; dy <= 3; dy++) {
                Location candidate = new Location(world, x + .5, y + dy, z + .5, preferred.getYaw(), preferred.getPitch());
                if (at(candidate) != null || y + dy <= world.getMinHeight() || y + dy + 1 >= world.getMaxHeight()
                        || !world.getWorldBorder().isInside(candidate)) continue;
                Block feet = world.getBlockAt(x, y + dy, z), head = world.getBlockAt(x, y + dy + 1, z), floor = world.getBlockAt(x, y + dy - 1, z);
                if (feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid() && floor.getType().isSolid()
                        && !hazard(feet.getType()) && !hazard(head.getType()) && !hazard(floor.getType())
                        && !(feet.getBlockData() instanceof Waterlogged water && water.isWaterlogged())
                        && (mob == null || mobFits(mob, candidate))) return candidate;
            }
        }
        return null;
    }
    private static boolean hazard(Material type) {
        return switch(type) { case LAVA, WATER, FIRE, SOUL_FIRE, CACTUS, MAGMA_BLOCK, POWDER_SNOW, SWEET_BERRY_BUSH, CAMPFIRE, SOUL_CAMPFIRE -> true; default -> false; };
    }
    private boolean in(Chamber c, Location at) { return at != null && at.getWorld() != null && at.getWorld().getUID().equals(c.world)
        && c.bounds.contains(at.getX(), at.getY(), at.getZ()); }
    private void index(Chamber c) {
        for (int x = c.bounds.x() >> 4; x <= c.bounds.maxX() >> 4; x++) for (int z = c.bounds.z() >> 4; z <= c.bounds.maxZ() >> 4; z++)
            index.computeIfAbsent(new ChunkKey(c.world, x, z), ignored -> new HashSet<>()).add(c);
    }
    private void unindex(Chamber c) {
        if (c.bounds == null) return;
        for (int x = c.bounds.x() >> 4; x <= c.bounds.maxX() >> 4; x++) for (int z = c.bounds.z() >> 4; z <= c.bounds.maxZ() >> 4; z++) {
            ChunkKey key = new ChunkKey(c.world, x, z); Set<Chamber> cells = index.get(key);
            if (cells != null) { cells.remove(c); if (cells.isEmpty()) index.remove(key); }
        }
    }
    private void loadChunks(Chamber c) {
        if (closed || c.loading || c.loaded || System.currentTimeMillis() < c.retryAt) return;
        World world = c.world(); if (world == null) {
            c.retryAt = System.currentTimeMillis() + 5000;
            if (job == c && c.phase != Phase.SCANNING) job = null;
            return;
        }
        Set<ChunkKey> footprint = new HashSet<>(pins.keySet()); footprint.addAll(loadingPins.keySet());
        for (int x = c.bounds.x() >> 4; x <= c.bounds.maxX() >> 4; x++) for (int z = c.bounds.z() >> 4; z <= c.bounds.maxZ() >> 4; z++)
            footprint.add(new ChunkKey(c.world, x, z));
        if (footprint.size() > MoleChamberGeometry.MAX_CHUNK_TICKETS) {
            c.retryAt = System.currentTimeMillis() + 1000;
            if (job == c && c.phase != Phase.SCANNING) job = null;
            return;
        }
        c.loading = true; c.loadFailed = false; int generation = c.generation;
        for (int x = c.bounds.x() >> 4; x <= c.bounds.maxX() >> 4; x++) for (int z = c.bounds.z() >> 4; z <= c.bounds.maxZ() >> 4; z++) {
            ChunkKey key = new ChunkKey(c.world, x, z);
            if (c.loadingChunks.add(key)) loadingPins.merge(key, 1, Integer::sum);
        }
        List<CompletableFuture<Chunk>> loads = new ArrayList<>(MoleChamberGeometry.MAX_CHUNKS);
        try {
            for (int x = c.bounds.x() >> 4; x <= c.bounds.maxX() >> 4; x++) for (int z = c.bounds.z() >> 4; z <= c.bounds.maxZ() >> 4; z++)
                loads.add(world.getChunkAtAsync(x, z, true));
            CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).orTimeout(5, TimeUnit.SECONDS)
                .whenComplete((ignored, error) -> main(() -> {
                    if (generation != c.generation || !live.containsKey(c.id)) return;
                    c.loading = false; releaseLoading(c);
                    if (error != null || loads.stream().anyMatch(future -> future.getNow(null) == null)) { c.loadFailed = true; return; }
                    for (var load : loads) {
                        Chunk chunk = load.getNow(null); ChunkKey key = new ChunkKey(c.world, chunk.getX(), chunk.getZ());
                        if (!c.chunks.add(key)) continue;
                        Pin pin = pins.get(key);
                        if (pin == null) {
                            boolean owned = !chunk.getPluginChunkTickets().contains(plugin);
                            if (owned) chunk.addPluginChunkTicket(plugin);
                            pin = new Pin(chunk, owned); pins.put(key, pin);
                        }
                        pin.count++;
                    }
                    c.loaded = true;
                }));
        } catch (RuntimeException error) { c.loading = false; c.loadFailed = true; releaseLoading(c); }
    }
    private void releaseLoading(Chamber c) {
        for (ChunkKey key : c.loadingChunks) {
            Integer count = loadingPins.get(key);
            if (count != null) { if (count == 1) loadingPins.remove(key); else loadingPins.put(key, count - 1); }
        }
        c.loadingChunks.clear();
    }
    private void releasePins(Chamber c) {
        releaseLoading(c);
        for (ChunkKey key : c.chunks) {
            Pin pin = pins.get(key);
            if (pin != null && --pin.count == 0) { if (pin.owned) pin.chunk.removePluginChunkTicket(plugin); pins.remove(key); }
        }
        c.chunks.clear(); c.loaded = false;
    }
    private void main(Runnable task) {
        if (closed || !plugin.isEnabled()) return;
        if (plugin.getServer().isPrimaryThread()) task.run();
        else plugin.getServer().getScheduler().runTask(plugin, () -> { if (!closed) task.run(); });
    }

    private boolean ownMove(Entity entity, Location to) {
        Location expected = internalMoves.get(entity.getUniqueId());
        return expected != null && to != null && expected.getWorld() == to.getWorld() && expected.distanceSquared(to) < .01;
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void movement(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent || event.getTo() == null || !event.hasChangedBlock()) return;
        Chamber destination = at(event.getTo());
        if (destination == null || destination == at(event.getFrom())) return;
        if (locked(event.getTo())) { event.setTo(event.getFrom()); return; }
        if (!destination.anchors.containsKey(event.getPlayer().getUniqueId())) {
            event.setTo(event.getFrom()); remember(destination, event.getPlayer(), event.getFrom());
        } else if (destination.saving) event.setTo(event.getFrom());
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || ownMove(event.getPlayer(), event.getTo())) return;
        Chamber c = at(event.getTo()); if (c == null) return;
        if (locked(event.getTo())) { event.setCancelled(true); return; }
        if (!c.anchors.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true); remember(c, event.getPlayer(), event.getFrom());
            tell(event.getPlayer(), "retry-entry");
        } else if (c.saving) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mobTeleport(EntityTeleportEvent event) {
        if (event.getTo() != null && !ownMove(event.getEntity(), event.getTo()) && locked(event.getTo())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mobMovement(io.papermc.paper.event.entity.EntityMoveEvent event) {
        if (index.isEmpty() || !event.hasChangedBlock() || !(event.getEntity() instanceof Mob) || ownMove(event.getEntity(), event.getTo())) return;
        if (locked(event.getTo())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer(); nextRescue.put(player.getUniqueId(), 0L);
        applyCooldown(player);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer(); Chamber c = at(event.getRespawnLocation());
        if (c != null) remember(c, player, null);
        if (c != null || returnIndex.containsKey(player.getUniqueId())) nextRescue.put(player.getUniqueId(), 0L);
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer(); Chamber c = at(player.getLocation());
        if (c != null) remember(c, player, null);
        rescueInFlight.remove(player.getUniqueId()); nextRescue.remove(player.getUniqueId());
        Chamber preparing = pending.get(player.getUniqueId());
        if (preparing != null && preparing.phase == Phase.SCANNING) abandon(preparing, "interrupted");
        else if (preparing != null && (preparing.phase == Phase.BUILDING || preparing.phase == Phase.ENTERING)) cancelCast(preparing, "interrupted");
        feedback.remove(player.getUniqueId());
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void creatureSpawn(CreatureSpawnEvent event) { if (locked(event.getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player && locked(event.getEntity().getLocation())) { event.setCancelled(true); return; }
        if (event.getEntity() instanceof Player player && nextRescue.containsKey(player.getUniqueId())) {
            if (!loaded && healthy) { event.setCancelled(true); return; }
            Set<UUID> records = returnIndex.get(player.getUniqueId());
            if (records != null) for (UUID record : records) {
                Chamber c = live.get(record); if (c == null) c = retired.get(record);
                if (c != null && c.phase != Phase.ACTIVE && c.phase != Phase.AUDITING && in(c, player.getLocation())) {
                    event.setCancelled(true); return;
                }
            }
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (locked(event.getBlockPlaced().getLocation()) || event instanceof BlockMultiPlaceEvent multi
                && multi.getReplacedBlockStates().stream().anyMatch(block -> locked(block.getLocation()))) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void physics(BlockPhysicsEvent event) { if (lockedBlock(event.getBlock())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) { if (locked(event.getBlock().getLocation()) || locked(event.getToBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void change(EntityChangeBlockEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(EntityExplodeEvent event) { event.blockList().removeIf(block -> locked(block.getLocation())); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void explode(BlockExplodeEvent event) { event.blockList().removeIf(block -> locked(block.getLocation())); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void grow(BlockGrowEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void spread(BlockSpreadEvent event) { if (locked(event.getSource().getLocation()) || locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void burn(BlockBurnEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fade(BlockFadeEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void form(BlockFormEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void ignite(BlockIgniteEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fertilize(BlockFertilizeEvent event) {
        if (locked(event.getBlock().getLocation()) || event.getBlocks().stream().anyMatch(b -> locked(b.getLocation()))) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void tree(StructureGrowEvent event) {
        if (locked(event.getLocation()) || event.getBlocks().stream().anyMatch(b -> locked(b.getLocation()))) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void portal(PortalCreateEvent event) { if (event.getBlocks().stream().anyMatch(b -> locked(b.getLocation()))) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucket(PlayerBucketEmptyEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucket(PlayerBucketFillEvent event) { if (locked(event.getBlock().getLocation())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void piston(BlockPistonExtendEvent event) {
        if (locked(event.getBlock().getLocation()) || event.getBlocks().stream().anyMatch(b -> locked(b.getLocation())
                || locked(b.getRelative(event.getDirection()).getLocation()))) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void piston(BlockPistonRetractEvent event) {
        if (locked(event.getBlock().getLocation()) || event.getBlocks().stream().anyMatch(b -> locked(b.getLocation())
                || locked(b.getRelative(event.getDirection()).getLocation()))) event.setCancelled(true);
    }
    private boolean lockedHolder(InventoryHolder holder) {
        if (holder instanceof BlockState block) {
            return locked(block.getLocation());
        }
        if (holder instanceof DoubleChest chest) return lockedHolder(chest.getLeftSide()) || lockedHolder(chest.getRightSide());
        return false;
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopper(InventoryMoveItemEvent event) {
        if (lockedHolder(event.getSource().getHolder()) || lockedHolder(event.getDestination().getHolder())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopperPickup(org.bukkit.event.inventory.InventoryPickupItemEvent event) {
        if (lockedHolder(event.getInventory().getHolder())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void open(org.bukkit.event.inventory.InventoryOpenEvent event) { if (lockedHolder(event.getInventory().getHolder())) event.setCancelled(true); }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void click(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (lockedHolder(event.getView().getTopInventory().getHolder())) event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (lockedHolder(event.getView().getTopInventory().getHolder())) event.setCancelled(true);
    }

    @Override public void close() {
        if (closed) return; closed = true; task.cancel(); HandlerList.unregisterAll(this);
        for (Chamber c : live.values()) {
            endCast(c, true);
            c.cancelBuild.set(true);
            // The platform releases tickets on disable; do not unload chunks under FAWE's finishing queue flush.
            if (!c.editing) releasePins(c);
        }
        pending.clear(); rescueInFlight.clear(); nextRescue.clear(); feedback.clear(); builder.close(); journal.close();
    }
}
