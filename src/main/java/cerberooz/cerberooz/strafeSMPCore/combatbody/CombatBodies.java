package cerberooz.cerberooz.strafeSMPCore.combatbody;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;

import com.destroystokyo.paper.profile.ProfileProperty;

import io.papermc.paper.datacomponent.item.ResolvableProfile;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.*;
import org.bukkit.scheduler.BukkitTask;

import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/**
 * One native non-AI humanoid per disconnected fighter. Entity reads/writes are main-thread only.
 */
public final class CombatBodies implements Listener, AutoCloseable {
    private static final int TIMER_SEGMENTS = 20;
    private static final List<Component> TIMER_BARS = timerBars();

    private final StrafeSMPCore plugin;
    private final CombatBodyStore store;
    private final CombatBodySpawnBypass spawnBypass;
    private final NamespacedKey ownerKey, generationKey, settledKey;
    private final Map<UUID, CombatBodyRecord> records = new HashMap<>();
    private final Map<UUID, Live> active = new HashMap<>();
    private final Map<UUID, UUID> entityOwners = new HashMap<>();
    private final Map<Chunk, ChunkPin> chunkPins = new HashMap<>();
    private final Map<UUID, Player> restoring = new HashMap<>();
    private final Set<UUID> suppressDeaths = new HashSet<>();
    private final Map<UUID, Player> waiting = new HashMap<>();
    private CombatTagAccess tags;
    private BukkitTask ticker;
    private boolean ready, closed, failed;
    private long nextStoreWarning;
    private long nextLogoutWarning;
    private String lastDeclineReason = "unknown";
    private final Map<UUID, Player> departing = new HashMap<>();

    private static final class ChunkPin {
        final boolean owned;
        int users = 1;

        ChunkPin(boolean owned) {
            this.owned = owned;
        }
    }

    private static final class Live {
        final CombatBodyRecord record;
        final Mannequin entity;
        boolean durable, writing, deathPending;
        int timerSegments;
        Chunk chunk;
        ItemStack[] lastGear;

        Live(CombatBodyRecord record, Mannequin entity) {
            this.record = record;
            this.entity = entity;
        }
    }

    public CombatBodies(StrafeSMPCore plugin) {
        this.plugin = plugin;
        ownerKey = new NamespacedKey(plugin, "combat_body_owner");
        generationKey = new NamespacedKey(plugin, "combat_body_generation");
        settledKey = new NamespacedKey(plugin, "combat_body_settled");
        store = new CombatBodyStore(plugin.getDataFolder().toPath().resolve("combat-bodies.db"));
        spawnBypass = new CombatBodySpawnBypass(plugin);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        var pvp = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (pvp != null && pvp.isEnabled())
            try {
                tags = new CombatTagAccess(pvp);
                @SuppressWarnings("unchecked")
                Class<? extends Event> event =
                        (Class<? extends Event>)
                                Class.forName(
                                        "me.chancesd.pvpmanager.event.PlayerCombatLogEvent",
                                        true,
                                        pvp.getClass().getClassLoader());
                var logoutPlayer = event.getMethod("getPlayer");
                Bukkit.getPluginManager()
                        .registerEvent(
                                event,
                                this,
                                EventPriority.HIGHEST,
                                (listener, e) -> {
                                    if (closed
                                            || !ready
                                            || !enabled()
                                            || !(e instanceof Cancellable cancel)
                                            || cancel.isCancelled()) return;
                                    try {
                                        Player player = (Player) logoutPlayer.invoke(e);
                                        combatLogged(player, cancel);
                                    } catch (ReflectiveOperationException error) {
                                        plugin.getLogger()
                                                .log(
                                                        Level.WARNING,
                                                        "Combat logout event adapter failed",
                                                        error);
                                    }
                                },
                                plugin,
                                true);
            } catch (ReflectiveOperationException | LinkageError error) {
                tags = null;
                plugin.getLogger()
                        .log(
                                Level.WARNING,
                                "Combat bodies could not attach to PvPManager; normal logout rules"
                                        + " remain active.",
                                error);
            }
        store.open()
                .whenComplete(
                        (loaded, error) ->
                                main(
                                        () -> {
                                            if (error != null) {
                                                failed = true;
                                                plugin.getLogger()
                                                        .log(
                                                                Level.SEVERE,
                                                                "Combat body journal unavailable;"
                                                                    + " restore combat-bodies.db"
                                                                    + " before admitting"
                                                                    + " reconnects.",
                                                                error);
                                                for (Player player :
                                                        new ArrayList<>(waiting.values()))
                                                    player.kick(
                                                            Component.text(
                                                                    "Combat recovery unavailable."
                                                                            + " Contact staff."));
                                                waiting.clear();
                                                return;
                                            }
                                            for (CombatBodyRecord record : loaded) {
                                                records.put(record.player, record);
                                            }
                                            ready = true;
                                            for (CombatBodyRecord record :
                                                    new ArrayList<>(records.values())) {
                                                if (record.phase.equals("ACTIVE")) {
                                                    long now = System.currentTimeMillis();
                                                    elapseEffects(
                                                            record,
                                                            Math.min(now, record.expiresAt));
                                                    if (record.items == null) {
                                                        record.phase = "REVIEW";
                                                        persist(record);
                                                    } else if (record.match == null
                                                            && record.expiresAt > now
                                                            && enabled()
                                                            && tags != null) restoreBody(record);
                                                    else expireRecord(record);
                                                } else if (record.phase.equals("DROP_STARTED")) {
                                                    record.phase = "REVIEW";
                                                    persist(record);
                                                }
                                            }
                                            for (Player player : Bukkit.getOnlinePlayers())
                                                restorePlayer(player);
                                        }));
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20, 20);
    }

    private void storageWarning(String message, Throwable error) {
        long now = System.currentTimeMillis();
        if (now < nextStoreWarning) return;
        nextStoreWarning = now + 5000;
        plugin.getLogger().log(Level.SEVERE, message, error);
    }

    private boolean enabled() {
        return plugin.getConfig().getBoolean("modules.combat-bodies.enabled", true);
    }

    public boolean restorePending(UUID id) {
        return restoring.containsKey(id) || waiting.containsKey(id);
    }

    public long remainingMillis(UUID id) {
        Live body = active.get(id);
        return body == null ? 0 : Math.max(0, body.record.expiresAt - System.currentTimeMillis());
    }

    public boolean ownsDisconnect(UUID id) {
        return active.containsKey(id);
    }

    public boolean pendingLoot(UUID match) {
        return active.values().stream()
                .anyMatch(v -> v.deathPending && Objects.equals(v.record.match, match));
    }

    public boolean isBody(Entity entity) {
        return entityOwners.containsKey(entity.getUniqueId());
    }

    private void main(Runnable action) {
        if (closed || !plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run();
        else
            try {
                Bukkit.getScheduler()
                        .runTask(
                                plugin,
                                () -> {
                                    if (!closed) action.run();
                                });
            } catch (RuntimeException ignored) {
            }
    }

    private boolean current(CombatBodyRecord record) {
        return records.get(record.player) == record;
    }

    private CompletableFuture<Void> persist(CombatBodyRecord record) {
        return store.save(record);
    }

    private boolean create(Player player, boolean matchFallback) {
        UUID id = player.getUniqueId();
        // A second logout hook must honor an existing handoff even if the journal queue
        // filled after spawn. Punishing this player as well would duplicate their death.
        if (!closed && active.containsKey(id)) return true;
        if (!enabled()) return declined("module-disabled");
        if (!ready) return declined("journal-not-ready");
        if (closed) return declined("shutting-down");
        if (tags == null) return declined("pvpmanager-adapter-unavailable");
        // A removed disconnecting entity can report isDead even with positive health.
        // Health is the authoritative check before capturing its still-live inventory.
        if (player.getHealth() <= 0) return declined("already-zero-health");
        if (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.ADVENTURE)
            return declined("unsupported-game-mode");
        CombatBodyRecord previous = records.get(id);
        if (previous != null
                && !previous.generation
                        .toString()
                        .equals(
                                player.getPersistentDataContainer()
                                        .get(settledKey, PersistentDataType.STRING))) return true;
        long remaining = tags.remaining(player);
        UUID match = plugin.getBattles().combatBodyMatch(id);
        if (remaining <= 0 && (!matchFallback || match == null)) return declined("no-remaining-tag");
        if (!plugin.getBattles().canLeaveCombatBody(player, match)) return declined("battle-or-recovery-restriction");
        if (!store.hasCapacity()) return declined("journal-queue-full");
        if (active.size()
                >= Math.clamp(
                        plugin.getConfig().getInt("modules.combat-bodies.max-bodies", 300),
                        1,
                        1000)) return declined("body-limit-reached");
        try {
            ItemStack[] items = cloneItems(player.getInventory().getContents());
            byte[] bytes = ItemStack.serializeItemsAsBytes(items);
            if (bytes.length > 1048576) return declined("inventory-snapshot-too-large");
            CombatBodyRecord record = new CombatBodyRecord();
            record.player = id;
            record.generation = UUID.randomUUID();
            record.name = player.getName();
            record.match = match;
            record.enemy = tags.enemyId(player);
            record.heldSlot = player.getInventory().getHeldItemSlot();
            record.originalFingerprint = fingerprint(bytes);
            record.items = Base64.getEncoder().encodeToString(bytes);
            record.originalItems = record.items;
            record.gear = encode(gear(items, record.heldSlot));
            record.maxHealth = player.getAttribute(Attribute.MAX_HEALTH).getValue();
            record.health = player.getHealth();
            record.absorption = player.getAbsorptionAmount();
            record.experience = Math.min(100, player.getLevel() * 7);
            record.fullTagMillis = tags.full();
            record.expiresAt =
                    System.currentTimeMillis() + (remaining > 0 ? remaining : record.fullTagMillis);
            at(record, player.getLocation());
            record.effects = effects(player);
            record.fireTicks = player.getFireTicks();
            record.savedAt = System.currentTimeMillis();
            for (ProfileProperty property : player.getPlayerProfile().getProperties())
                if (property.getName().equals("textures")) {
                    record.texture = property.getValue();
                    record.signature = property.getSignature();
                    break;
                }
            records.put(id, record);
            spawn(record, player.getLocation());
            player.getPersistentDataContainer()
                    .set(generationKey, PersistentDataType.STRING, record.generation.toString());
            return true;
        } catch (RuntimeException error) {
            Live body = active.get(id);
            if (body != null) remove(body);
            if (previous == null) records.remove(id);
            else records.put(id, previous);
            plugin.getLogger()
                    .log(
                            Level.WARNING,
                            "Combat body could not spawn; normal logout rules remain active.",
                            error);
            return declined("spawn-or-snapshot-failed");
        }
    }

    private boolean declined(String reason) { lastDeclineReason = reason; return false; }

    private void spawn(CombatBodyRecord record, Location at) {
        int timerSegments = timerSegments(record.expiresAt - System.currentTimeMillis(), record.fullTagMillis);
        Mannequin entity;
        try (var scope = spawnBypass.begin()) {
            entity =
                    at.getWorld()
                            .spawn(
                                    at,
                                    Mannequin.class,
                                    body -> {
                                        scope.track(body);
                                        body.setPersistent(false);
                                        body.setInvulnerable(true);
                                        body.setImmovable(false);
                                        body.setDescription(TIMER_BARS.get(timerSegments));
                                        body.customName(
                                                Component.text(
                                                        "[Disconnected] " + record.name,
                                                        NamedTextColor.RED));
                                        body.setCustomNameVisible(true);
                                        body.setMetadata("NPC", new FixedMetadataValue(plugin, true));
                                        body.setMetadata(
                                                "combat_log_npc",
                                                new FixedMetadataValue(plugin, record.player));
                                        body.getPersistentDataContainer()
                                                .set(
                                                        ownerKey,
                                                        PersistentDataType.STRING,
                                                        record.player.toString());
                                        body.getPersistentDataContainer()
                                                .set(
                                                        generationKey,
                                                        PersistentDataType.STRING,
                                                        record.generation.toString());
                                        if (record.texture != null) {
                                            var builder = ResolvableProfile.resolvableProfile();
                                            builder.addProperty(
                                                    new ProfileProperty(
                                                            "textures",
                                                            record.texture,
                                                            record.signature));
                                            body.setProfile(builder.build());
                                        }
                                        for (var effect : record.effects) {
                                            PotionEffect value = effect(effect);
                                            if (value != null) body.addPotionEffect(value);
                                        }
                                        double boost =
                                                body.hasPotionEffect(PotionEffectType.HEALTH_BOOST)
                                                        ? 4
                                                                * (body.getPotionEffect(
                                                                                        PotionEffectType
                                                                                                .HEALTH_BOOST)
                                                                                .getAmplifier()
                                                                        + 1)
                                                        : 0;
                                        body.getAttribute(Attribute.MAX_HEALTH)
                                                .setBaseValue(Math.max(1, record.maxHealth - boost));
                                        ItemStack[] gear = decode(record.gear);
                                        body.getEquipment()
                                                .setArmorContents(Arrays.copyOfRange(gear, 0, 4));
                                        body.getEquipment().setItemInMainHand(gear[4]);
                                        body.getEquipment().setItemInOffHand(gear[5]);
                                        for (var slot : org.bukkit.inventory.EquipmentSlot.values())
                                            try {
                                                body.getEquipment().setDropChance(slot, 0);
                                            } catch (IllegalArgumentException ignored) {
                                            }
                                        body.setHealth(
                                                Math.min(
                                                        record.health,
                                                        body.getAttribute(Attribute.MAX_HEALTH)
                                                                .getValue()));
                                        body.setAbsorptionAmount(record.absorption);
                                        body.setFireTicks(record.fireTicks);
                                    });
        }
        if (!entity.isValid()) {
            entity.remove();
            throw new IllegalStateException("Combat mannequin spawn was blocked or the entity was removed during spawn");
        }
        Live live = new Live(record, entity);
        live.timerSegments = timerSegments;
        live.lastGear = decode(record.gear);
        active.put(record.player, live);
        entityOwners.put(entity.getUniqueId(), record.player);
        ticket(live);
        persist(record)
                .whenComplete(
                        (v, error) ->
                                main(
                                        () -> {
                                            if (!current(record)
                                                    || active.get(record.player) != live) return;
                                            if (error != null) {
                                                storageWarning(
                                                        "Combat body snapshot could not be saved;"
                                                                + " body remains protected pending"
                                                                + " recovery.",
                                                        error);
                                                return;
                                            }
                                            live.durable = true;
                                            if (record.phase.equals("ACTIVE"))
                                                entity.setInvulnerable(false);
                                            Player waitingPlayer = waiting.remove(record.player);
                                            if (waitingPlayer != null) restorePlayer(waitingPlayer);
                                        }));
    }

    private void elapseEffects(CombatBodyRecord record, long until) {
        long elapsed = Math.max(0, until - record.savedAt) / 50;
        record.effects =
                record.effects.stream()
                        .map(
                                effect ->
                                        new CombatBodyRecord.Effect(
                                                effect.key(),
                                                effect.duration() < 0
                                                        ? effect.duration()
                                                        : (int)
                                                                Math.max(
                                                                        0,
                                                                        effect.duration()
                                                                                - elapsed),
                                                effect.amplifier(),
                                                effect.ambient(),
                                                effect.particles(),
                                                effect.icon()))
                        .filter(effect -> effect.duration() != 0)
                        .toList();
        record.savedAt = until;
    }

    private void expireRecord(CombatBodyRecord record) {
        record.phase = "EXPIRED";
        record.items = null;
        persist(record)
                .exceptionally(
                        error -> {
                            main(
                                    () ->
                                            storageWarning(
                                                    "Combat body expiry could not be saved",
                                                    error));
                            return null;
                        });
    }

    private void restoreBody(CombatBodyRecord record) {
        World world = Bukkit.getWorld(record.world);
        if (world == null) {
            expireRecord(record);
            return;
        }
        world.getChunkAtAsync(
                        ((int) Math.floor(record.x)) >> 4, ((int) Math.floor(record.z)) >> 4, false)
                .whenComplete(
                        (chunk, error) ->
                                main(
                                        () -> {
                                            if (!current(record)
                                                    || !record.phase.equals("ACTIVE")
                                                    || active.containsKey(record.player)
                                                    || restoring.containsKey(record.player)) return;
                                            long now = System.currentTimeMillis();
                                            elapseEffects(record, Math.min(now, record.expiresAt));
                                            if (error != null
                                                    || chunk == null
                                                    || record.expiresAt <= now) {
                                                expireRecord(record);
                                                return;
                                            }
                                            try {
                                                spawn(record, location(record));
                                            } catch (RuntimeException failure) {
                                                Live live = active.get(record.player);
                                                if (live != null) remove(live);
                                                expireRecord(record);
                                                storageWarning(
                                                        "Combat body could not be restored",
                                                        failure);
                                            }
                                        }));
    }

    private void ticket(Live live) {
        // Match leases already pin their entire arena.
        if (live.record.match != null) return;
        Chunk chunk = live.entity.getChunk();
        if (chunk.equals(live.chunk)) return;
        if (live.chunk != null) releaseTicket(live.chunk);
        ChunkPin pin = chunkPins.get(chunk);
        if (pin == null) chunkPins.put(chunk, new ChunkPin(chunk.addPluginChunkTicket(plugin)));
        else pin.users++;
        live.chunk = chunk;
    }

    private void releaseTicket(Chunk chunk) {
        ChunkPin pin = chunkPins.get(chunk);
        if (pin == null || --pin.users != 0) return;
        chunkPins.remove(chunk);
        if (pin.owned) chunk.removePluginChunkTicket(plugin);
    }

    private void remove(Live live) {
        active.remove(live.record.player, live);
        entityOwners.remove(live.entity.getUniqueId());
        live.entity.remove();
        if (live.chunk != null) {
            releaseTicket(live.chunk);
            live.chunk = null;
        }
    }

    private void capture(Live live) {
        CombatBodyRecord record = live.record;
        Mannequin entity = live.entity;
        record.health = Math.max(0, entity.getHealth());
        record.maxHealth = entity.getAttribute(Attribute.MAX_HEALTH).getValue();
        record.absorption = entity.getAbsorptionAmount();
        record.fireTicks = entity.getFireTicks();
        record.effects = effects(entity);
        record.savedAt = System.currentTimeMillis();
        at(record, entity.getLocation());
        ItemStack[] gear = entity.getEquipment().getArmorContents();
        ItemStack[] all = Arrays.copyOf(gear, 6);
        all[4] = entity.getEquipment().getItemInMainHand();
        all[5] = entity.getEquipment().getItemInOffHand();
        if (!Arrays.equals(all, live.lastGear)) {
            record.gear = encode(all);
            live.lastGear = cloneItems(all);
        }
    }

    private static List<Component> timerBars() {
        List<Component> bars = new ArrayList<>(TIMER_SEGMENTS + 1);
        for (int filled = 0; filled <= TIMER_SEGMENTS; filled++) {
            bars.add(Component.text("|".repeat(filled), NamedTextColor.RED)
                    .append(Component.text("|".repeat(TIMER_SEGMENTS - filled), NamedTextColor.DARK_GRAY)));
        }
        return List.copyOf(bars);
    }

    static int timerSegments(long remainingMillis, long fullMillis) {
        if (remainingMillis <= 0 || fullMillis <= 0) return 0;
        if (remainingMillis >= fullMillis) return TIMER_SEGMENTS;
        return (int) Math.ceil(TIMER_SEGMENTS * (double) remainingMillis / fullMillis);
    }

    private void updateTimerBar(Live body, long now) {
        int segments = timerSegments(body.record.expiresAt - now, body.record.fullTagMillis);
        if (segments != body.timerSegments) {
            body.entity.setDescription(TIMER_BARS.get(segments));
            body.timerSegments = segments;
        }
    }

    private void tick() {
        if (!ready || closed) return;
        long now = System.currentTimeMillis();
        List<Live> checkpoints = new ArrayList<>();
        for (Live body : new ArrayList<>(active.values())) {
            if (!body.record.phase.equals("ACTIVE")) continue;
            if (!body.entity.isValid() || !enabled() || body.record.expiresAt <= now) {
                expire(body);
                continue;
            }
            if (body.durable) {
                plugin.getBattles().tickCombatBodyBorder(body.record.player, body.entity);
                if (!body.record.phase.equals("ACTIVE")) continue;
            }
            updateTimerBar(body, now);
            ticket(body);
            if (body.writing) continue;
            capture(body);
            body.writing = true;
            checkpoints.add(body);
        }
        if (!checkpoints.isEmpty()) {
            store.saveAll(checkpoints.stream().map(body -> body.record).toList())
                    .whenComplete(
                            (ignored, error) ->
                                    main(
                                            () -> {
                                                for (Live body : checkpoints) {
                                                    body.writing = false;
                                                    if (error == null
                                                            && active.get(body.record.player)
                                                                    == body
                                                            && !body.durable) {
                                                        body.durable = true;
                                                        if (body.record.phase.equals("ACTIVE"))
                                                            body.entity.setInvulnerable(false);
                                                    }
                                                }
                                                if (error != null)
                                                    storageWarning(
                                                            "Combat body checkpoint failed", error);
                                            }));
        }
        for (Player player : new ArrayList<>(waiting.values())) {
            if (online(player)) restorePlayer(player);
            else waiting.remove(player.getUniqueId(), player);
        }
    }

    private void expire(Live live) {
        if (!current(live.record) || !live.record.phase.equals("ACTIVE")) return;
        if (live.entity.isValid()) capture(live);
        live.record.phase = "EXPIRED";
        live.entity.remove();
        persist(live.record)
                .whenComplete(
                        (ignored, error) ->
                                main(
                                        () -> {
                                            if (!current(live.record)) return;
                                            if (error != null) {
                                                live.record.phase = "ACTIVE";
                                                storageWarning(
                                                        "Combat body expiry could not be saved",
                                                        error);
                                                return;
                                            }
                                            live.record.items = null;
                                            remove(live);
                                            resumeWaiting(live.record.player);
                                        }));
    }

    public void endMatch(UUID match, Collection<UUID> participants) {
        for (UUID id : participants) {
            Live live = active.get(id);
            if (live != null && match.equals(live.record.match)) expire(live);
        }
    }

    private void resumeWaiting(UUID id) {
        Player player = waiting.remove(id);
        if (player != null && online(player)) restorePlayer(player);
    }

    private boolean online(Player player) {
        return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player;
    }

    private boolean sameInventory(Player player, CombatBodyRecord record) {
        ItemStack[] contents = player.getInventory().getContents();
        if (record.originalItems != null) return sameItems(contents, decode(record.originalItems));
        // Older journals may still contain the original snapshot. A death-loot snapshot
        // can differ, so only use it when its bytes match the original fingerprint.
        if (record.items != null) {
            byte[] saved = Base64.getDecoder().decode(record.items);
            if (record.originalFingerprint.equals(fingerprint(saved)))
                return sameItems(contents, ItemStack.deserializeItemsFromBytes(saved));
        }
        return record.originalFingerprint.equals(fingerprint(ItemStack.serializeItemsAsBytes(contents)));
    }

    private static boolean sameItems(ItemStack[] contents, ItemStack[] original) {
        if (contents.length != original.length) return false;
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack current = contents[slot], saved = original[slot];
            if (current == null || current.isEmpty()) {
                if (saved != null && !saved.isEmpty()) return false;
            } else if (!current.equals(saved)) return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void joined(PlayerJoinEvent event) {
        departing.remove(event.getPlayer().getUniqueId());
        restorePlayer(event.getPlayer());
    }

    private void restorePlayer(Player player) {
        UUID id = player.getUniqueId();
        if (!ready) {
            if (failed) player.kick(Component.text("Combat recovery unavailable. Contact staff."));
            else waiting.put(id, player);
            return;
        }
        if (restoring.containsKey(id)) {
            waiting.put(id, player);
            return;
        }
        CombatBodyRecord record = records.get(id);
        var data = player.getPersistentDataContainer();
        String pending = data.get(generationKey, PersistentDataType.STRING);
        String settled = data.get(settledKey, PersistentDataType.STRING);
        if (record == null) {
            if (pending != null && !pending.equals(settled)) {
                player.kick(Component.text("Your combat state needs staff review."));
                return;
            }
            if (waiting.remove(id) != null) plugin.resumeAfterCombatRecovery(player);
            return;
        }
        if (record.generation.toString().equals(settled)) {
            record.phase = "COMPLETE";
            persist(record);
            records.remove(id, record);
            if (waiting.remove(id) != null) plugin.resumeAfterCombatRecovery(player);
            return;
        }
        Live live = active.get(id);
        if (live != null && (!live.durable || !record.phase.equals("ACTIVE"))) {
            waiting.put(id, player);
            return;
        }
        if (record.phase.equals("REVIEW")
                || record.phase.equals("DROP_STARTED")
                || pending != null
                        && !pending.equals(settled)
                        && !pending.equals(record.generation.toString())) {
            player.kick(Component.text("Your combat state needs staff review."));
            return;
        }
        if (live != null && record.expiresAt <= System.currentTimeMillis()) {
            waiting.put(id, player);
            expire(live);
            return;
        }
        if (live != null) capture(live);
        boolean dead = record.phase.equals("DEAD") || record.phase.equals("APPLIED_DEAD");
        boolean needsLocation = !dead && returnToBody(record);
        World targetWorld = Bukkit.getWorld(record.world);
        int cx = ((int) Math.floor(record.x)) >> 4, cz = ((int) Math.floor(record.z)) >> 4;
        if (needsLocation && targetWorld != null && !targetWorld.isChunkLoaded(cx, cz)) {
            restoring.put(id, player);
            waiting.remove(id);
            targetWorld
                    .getChunkAtAsync(cx, cz, false)
                    .orTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .whenComplete(
                            (chunk, error) ->
                                    main(
                                            () -> {
                                                restoring.remove(id, player);
                                                if (!online(player)) {
                                                    resumeWaiting(id);
                                                    return;
                                                }
                                                if (error != null || chunk == null)
                                                    player.kick(
                                                            Component.text(
                                                                    "Your combat location needs"
                                                                            + " staff review."));
                                                else restorePlayer(player);
                                            }));
            return;
        }
        // A confirmed body death already delivered its loot. Reconnect consumes the
        // player's remaining inventory, so it need not match the pre-logout snapshot.
        // Surviving bodies still require ownership of that snapshot before restoring gear.
        if (!dead && !sameInventory(player, record)) {
            player.kick(Component.text("Your combat inventory needs staff review."));
            return;
        }
        if (live != null) live.entity.setInvulnerable(true);
        restoring.put(id, player);
        waiting.remove(id);
        String priorPhase = record.phase;
        record.phase = dead ? "APPLIED_DEAD" : "APPLIED_ALIVE";
        persist(record)
                .whenComplete(
                        (ignored, error) ->
                                main(
                                        () -> {
                                            if (!current(record)) {
                                                restoring.remove(id, player);
                                                resumeWaiting(id);
                                                return;
                                            }
                                            if (error != null) {
                                                record.phase = priorPhase;
                                                if (live != null)
                                                    live.entity.setInvulnerable(!live.durable);
                                                restoring.remove(id, player);
                                                if (online(player)) waiting.putIfAbsent(id, player);
                                                storageWarning(
                                                        "Combat body reconnect checkpoint failed",
                                                        error);
                                                return;
                                            }
                                            if (!online(player)) {
                                                if (live != null) {
                                                    record.phase = "ACTIVE";
                                                    live.entity.setInvulnerable(false);
                                                    persist(record);
                                                    if (!returnToBody(record)) expire(live);
                                                }
                                                restoring.remove(id, player);
                                                resumeWaiting(id);
                                                return;
                                            }
                                            if (!dead && !sameInventory(player, record)) {
                                                if (live != null) {
                                                    record.phase = "ACTIVE";
                                                    live.entity.setInvulnerable(false);
                                                    persist(record);
                                                }
                                                player.kick(
                                                        Component.text(
                                                                "Your combat inventory needs staff"
                                                                        + " review."));
                                                restoring.remove(id, player);
                                                return;
                                            }
                                            try {
                                                if (live != null) {
                                                    if (!dead)
                                                        plugin.getBattles()
                                                                .combatBodyReconnected(
                                                                        id, record.match);
                                                    remove(live);
                                                }
                                                record.items = null;
                                                if (dead) applyDeath(player);
                                                else applySurvival(player, record);
                                                data.set(
                                                        settledKey,
                                                        PersistentDataType.STRING,
                                                        record.generation.toString());
                                            } catch (RuntimeException failure) {
                                                record.phase = "REVIEW";
                                                persist(record);
                                                plugin.getLogger()
                                                        .log(
                                                                Level.SEVERE,
                                                                "Combat reconnect requires staff"
                                                                        + " review for "
                                                                        + id,
                                                                failure);
                                                player.kick(
                                                        Component.text(
                                                                "Your combat state needs staff"
                                                                        + " review."));
                                            } finally {
                                                restoring.remove(id, player);
                                            }
                                            if (online(player))
                                                plugin.resumeAfterCombatRecovery(player);
                                        }));
    }

    private boolean returnToBody(CombatBodyRecord record) {
        return record.match == null
                || Objects.equals(record.match, plugin.getBattles().combatBodyMatch(record.player));
    }

    private void applyDeath(Player player) {
        player.getInventory().clear();
        player.setLevel(0);
        player.setExp(0);
        player.setTotalExperience(0);
        UUID id = player.getUniqueId();
        suppressDeaths.add(id);
        try {
            player.setHealth(0);
        } finally {
            suppressDeaths.remove(id);
        }
    }

    public boolean isApplyingDeath(UUID playerId) {
        return suppressDeaths.contains(playerId);
    }

    /** Available during the confirmed death event, before asynchronous loot settlement. */
    public String dyingBodyOwner(LivingEntity entity) {
        UUID owner = entityOwners.get(entity.getUniqueId());
        Live live = owner == null ? null : active.get(owner);
        return live != null && live.deathPending ? live.record.name : null;
    }

    private void applySurvival(Player player, CombatBodyRecord record) {
        Location target = location(record);
        if (returnToBody(record)
                && target.getWorld() != null
                && !player.getLocation().equals(target)) {
            if (!target.getWorld().isChunkLoaded(target.getBlockX() >> 4, target.getBlockZ() >> 4)
                    || !player.teleport(target))
                throw new IllegalStateException("Combat location teleport was unavailable");
        }
        ItemStack[] gear = decode(record.gear);
        var inventory = player.getInventory();
        inventory.setArmorContents(Arrays.copyOfRange(gear, 0, 4));
        inventory.setItem(record.heldSlot, gear[4]);
        inventory.setItemInOffHand(gear[5]);
        inventory.setHeldItemSlot(record.heldSlot);
        player.clearActivePotionEffects();
        for (var effect : record.effects) {
            PotionEffect value = effect(effect);
            if (value != null) player.addPotionEffect(value);
        }
        player.setAbsorptionAmount(record.absorption);
        player.setHealth(
                Math.max(
                        .01,
                        Math.min(
                                record.health,
                                player.getAttribute(Attribute.MAX_HEALTH).getValue())));
        player.setFireTicks(record.fireTicks);
        if (tags != null && returnToBody(record) && record.expiresAt > System.currentTimeMillis())
            tags.restore(
                    player,
                    record.enemy == null ? null : Bukkit.getPlayer(record.enemy),
                    record.expiresAt - System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        waiting.remove(id, player);
        // Bukkit saves playerdata after PlayerQuitEvent. Keep the receipt until a later
        // join reads the settled marker from disk.
        if (!closed && enabled()) {
            // Capture before PvPManager's NORMAL quit listener can punish the owner.
            // Match fallback still creates a body for participants without a live tag.
            if (create(player, true)) finishLogout(player);
            else if (ready && tags != null && !tags.finishExpiredLogout(player) && tags.remaining(player) > 0)
                warnDeclined(player);
        }
    }

    private void combatLogged(Player player, Cancellable event) {
        if (create(player, false)) {
            event.setCancelled(true);
            finishLogout(player);
        } else if (tags.finishExpiredLogout(player)) {
            event.setCancelled(true);
        } else {
            warnDeclined(player);
        }
    }

    private void warnDeclined(Player player) {
        logoutWarning("Combat body handoff declined for " + player.getName() + " (reason=" + lastDeclineReason
                + ", remaining-ms=" + tags.remaining(player) + ", health=" + player.getHealth()
                + ", mode=" + player.getGameMode() + "). PvPManager logout punishment may still apply.");
    }

    private void finishLogout(Player player) {
        UUID id = player.getUniqueId();
        if (departing.put(id, player) != player) {
            try { Bukkit.getScheduler().runTask(plugin, () -> departing.remove(id, player)); }
            catch (RuntimeException stopped) { departing.remove(id, player); }
        }
        if (!tags.finishLogout(player))
            logoutWarning("Could not detach PvPManager logout tag for " + player.getName()
                    + "; combat logout event cancellation remains active.");
    }

    private void logoutWarning(String message) {
        long now = System.currentTimeMillis();
        if (now < nextLogoutWarning) return;
        nextLogoutWarning = now + 5000;
        plugin.getLogger().warning(message);
    }

    private CombatBodyRecord departingRecord(Player player) {
        UUID id = player.getUniqueId();
        if (departing.get(id) != player || isApplyingDeath(id)) return null;
        CombatBodyRecord record = records.get(id);
        Live live = active.get(id);
        return record != null ? record : live == null ? null : live.record;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void departingDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player && departingRecord(player) != null)
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void departingDeath(PlayerDeathEvent event) {
        CombatBodyRecord record = departingRecord(event.getEntity());
        if (record == null) return;
        event.setCancelled(true);
        var maximum = event.getEntity().getAttribute(Attribute.MAX_HEALTH);
        event.setReviveHealth(Math.max(.01, Math.min(record.health,
                maximum == null ? Math.max(1, record.maxHealth) : maximum.getValue())));
        event.deathMessage(null);
        event.setShouldPlayDeathSound(false);
        logoutWarning("Blocked a duplicate logout death for " + event.getEntity().getName()
                + "; combat recovery already owns this player's state.");
    }

    private boolean vulnerable(Live body) {
        return body.durable
                && body.record.phase.equals("ACTIVE")
                && body.record.expiresAt > System.currentTimeMillis();
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void anyDamage(EntityDamageEvent event) {
        UUID owner = entityOwners.get(event.getEntity().getUniqueId());
        Live live = owner == null ? null : active.get(owner);
        if (live != null && !vulnerable(live)) event.setCancelled(true);
        if (event.getEntity() instanceof Player player && restorePending(player.getUniqueId()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damaged(EntityDamageByEntityEvent event) {
        UUID id = entityOwners.get(event.getEntity().getUniqueId());
        if (id == null) {
            if (event.getDamageSource().getCausingEntity() instanceof Player player
                    && restorePending(player.getUniqueId())) event.setCancelled(true);
            return;
        }
        Live live = active.get(id);
        UUID attackerId = damageOwner(event);
        Player attacker = attackerId == null ? null : Bukkit.getPlayer(attackerId);
        if (live == null
                || !vulnerable(live)
                || attackerId != null && (attacker == null || !canAttack(live, attacker)))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void attacked(EntityDamageByEntityEvent event) {
        UUID id = entityOwners.get(event.getEntity().getUniqueId());
        Live live = id == null ? null : active.get(id);
        if (live == null || !vulnerable(live) || event.getDamage() <= 0) return;
        UUID attacker = damageOwner(event);
        if (attacker != null) refresh(live, attacker);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void died(EntityDeathEvent event) {
        UUID id = entityOwners.get(event.getEntity().getUniqueId());
        Live live = id == null ? null : active.get(id);
        if (live == null) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        if (!vulnerable(live)) {
            event.setCancelled(true);
            event.setReviveHealth(Math.max(.01, live.record.health));
            return;
        }
        live.deathPending = true;
        Location at = live.entity.getLocation();
        try {
            capture(live);
            live.record.health = 0;
            ItemStack[] drops = decode(live.record.items), gear = decode(live.record.gear);
            for (int i = 0; i < 4; i++) drops[36 + i] = gear[i];
            drops[live.record.heldSlot] = gear[4];
            drops[40] = gear[5];
            live.record.phase = "DROP_STARTED";
            String original = live.record.items;
            live.record.items = encode(drops);
            CompletableFuture<Void> journaled = persist(live.record);
            live.record.items = original;
            journaled.whenComplete(
                    (ignored, error) -> main(() -> deliverDrops(live, event, at, drops, error)));
        } catch (RuntimeException failure) {
            deathNeedsReview(live, failure);
            finishDeath(live);
        }
    }

    private void deliverDrops(
            Live live, EntityDeathEvent event, Location at, ItemStack[] drops, Throwable error) {
        if (!current(live.record)) return;
        if (event.isCancelled()) {
            live.deathPending = false;
            live.record.phase = "ACTIVE";
            if (live.entity.isValid()) capture(live);
            persist(live.record);
            return;
        }
        if (error != null) {
            deathNeedsReview(live, error);
            finishDeath(live);
            return;
        }
        try {
            for (ItemStack item : drops) {
                if (item != null
                        && !item.isEmpty()
                        && !item.containsEnchantment(
                                org.bukkit.enchantments.Enchantment.VANISHING_CURSE))
                    at.getWorld().dropItemNaturally(at, item);
            }
            if (live.record.experience > 0)
                at.getWorld()
                        .spawn(
                                at,
                                ExperienceOrb.class,
                                orb -> orb.setExperience(live.record.experience));
        } catch (RuntimeException failure) {
            deathNeedsReview(live, failure);
            finishDeath(live);
            return;
        }
        live.record.phase = "DEAD";
        persist(live.record)
                .whenComplete(
                        (ignored, failure) ->
                                main(
                                        () -> {
                                            if (failure != null) deathNeedsReview(live, failure);
                                            finishDeath(live);
                                        }));
    }

    private void deathNeedsReview(Live live, Throwable failure) {
        live.record.phase = "REVIEW";
        persist(live.record);
        plugin.getLogger()
                .log(
                        Level.SEVERE,
                        "Combat body loot requires staff review for " + live.record.player,
                        failure);
    }

    private void finishDeath(Live live) {
        live.record.items = null;
        remove(live);
        plugin.getBattles().combatBodyDied(live.record.player, live.record.match);
        resumeWaiting(live.record.player);
    }

    private boolean harmful(Collection<PotionEffect> effects) {
        boolean turtle =
                effects.stream().anyMatch(e -> e.getType().equals(PotionEffectType.RESISTANCE));
        return effects.stream()
                .anyMatch(
                        e ->
                                e.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL
                                        && !(turtle
                                                && e.getType().equals(PotionEffectType.SLOWNESS)));
    }

    private boolean potionAllowed(Live body, Player source, boolean harmful) {
        if (!vulnerable(body)) return false;
        if (source == null) return true;
        return harmful
                ? canAttack(body, source)
                : plugin.getBattles()
                        .canAidCombatBody(body.record.player, source, body.entity.getLocation());
    }

    private boolean canAttack(Live body, Player attacker) {
        return !restorePending(attacker.getUniqueId())
                && (tags == null || tags.canAttack(attacker))
                && plugin.getBattles()
                        .canAttackCombatBody(
                                body.record.player, attacker, body.entity.getLocation());
    }

    private UUID damageOwner(EntityDamageByEntityEvent event) {
        var battles = plugin.getBattles();
        UUID owner = battles.combatOwner(event.getDamager());
        return owner != null
                ? owner
                : battles.combatOwner(event.getDamageSource().getCausingEntity());
    }

    private void refresh(Live body, UUID attacker) {
        long now = System.currentTimeMillis();
        body.record.expiresAt = now + body.record.fullTagMillis;
        body.record.enemy = attacker;
        updateTimerBar(body, now);
        Player player = Bukkit.getPlayer(attacker);
        if (player != null && tags != null && !tags.attackBody(player, body.record.player, body.record.fullTagMillis))
            logoutWarning("Could not refresh PvPManager combat tag for " + player.getName()
                    + " after a combat-body attack.");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void splash(PotionSplashEvent event) {
        Player source = event.getPotion().getShooter() instanceof Player p ? p : null;
        boolean hostile = harmful(event.getPotion().getEffects());
        for (LivingEntity target : event.getAffectedEntities()) {
            UUID owner = entityOwners.get(target.getUniqueId());
            Live body = owner == null ? null : active.get(owner);
            if (body == null) continue;
            if (!potionAllowed(body, source, hostile)) event.setIntensity(target, 0);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void splashApplied(PotionSplashEvent event) {
        if (!(event.getPotion().getShooter() instanceof Player source)
                || !harmful(event.getPotion().getEffects())) return;
        for (LivingEntity target : event.getAffectedEntities()) {
            UUID owner = entityOwners.get(target.getUniqueId());
            Live body = owner == null ? null : active.get(owner);
            if (body != null && event.getIntensity(target) > 0 && potionAllowed(body, source, true))
                refresh(body, source.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void cloud(AreaEffectCloudApplyEvent event) {
        var cloud = event.getEntity();
        Player source = cloud.getSource() instanceof Player p ? p : null;
        List<PotionEffect> effects = new ArrayList<>(cloud.getCustomEffects());
        if (cloud.getBasePotionType() != null)
            effects.addAll(cloud.getBasePotionType().getPotionEffects());
        boolean hostile = harmful(effects);
        event.getAffectedEntities()
                .removeIf(
                        target -> {
                            UUID owner = entityOwners.get(target.getUniqueId());
                            Live body = owner == null ? null : active.get(owner);
                            return body != null && !potionAllowed(body, source, hostile);
                        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void cloudApplied(AreaEffectCloudApplyEvent event) {
        var cloud = event.getEntity();
        if (!(cloud.getSource() instanceof Player source)) return;
        List<PotionEffect> effects = new ArrayList<>(cloud.getCustomEffects());
        if (cloud.getBasePotionType() != null)
            effects.addAll(cloud.getBasePotionType().getPotionEffects());
        if (!harmful(effects)) return;
        for (LivingEntity target : event.getAffectedEntities()) {
            UUID owner = entityOwners.get(target.getUniqueId());
            Live body = owner == null ? null : active.get(owner);
            if (body != null && potionAllowed(body, source, true))
                refresh(body, source.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void playerDied(PlayerDeathEvent event) {
        if (isApplyingDeath(event.getEntity().getUniqueId())) {
            event.getDrops().clear();
            event.getItemsToKeep().clear();
            event.setDroppedExp(0);
            event.deathMessage(null);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void dispenseArmor(org.bukkit.event.block.BlockDispenseArmorEvent event) {
        if (isBody(event.getTargetEntity())
                || event.getTargetEntity() instanceof Player player
                        && restorePending(player.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interacted(PlayerInteractEntityEvent event) {
        if (isBody(event.getRightClicked()) || restorePending(event.getPlayer().getUniqueId()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interactedAt(PlayerInteractAtEntityEvent event) {
        interacted(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleported(EntityTeleportEvent event) {
        if (isBody(event.getEntity()) && (plugin.getBattles() == null
                || !plugin.getBattles().isReturningCombatBodyToSurface(event.getEntity()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (isBody(event.getEntity())
                || event.getEntity() instanceof Player p && restorePending(p.getUniqueId()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (restorePending(event.getPlayer().getUniqueId()) && event.hasChangedPosition())
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        if (restorePending(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void inventory(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && restorePending(player.getUniqueId()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && restorePending(player.getUniqueId()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (restorePending(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        if (restorePending(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent event) {
        if (restorePending(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    private static void at(CombatBodyRecord record, Location at) {
        record.world = at.getWorld().getUID();
        record.x = at.getX();
        record.y = at.getY();
        record.z = at.getZ();
        record.yaw = at.getYaw();
        record.pitch = at.getPitch();
    }

    private static Location location(CombatBodyRecord record) {
        return new Location(
                Bukkit.getWorld(record.world),
                record.x,
                record.y,
                record.z,
                record.yaw,
                record.pitch);
    }

    private static List<CombatBodyRecord.Effect> effects(LivingEntity entity) {
        return entity.getActivePotionEffects().stream()
                .map(
                        e ->
                                new CombatBodyRecord.Effect(
                                        e.getType().getKey().toString(),
                                        e.getDuration(),
                                        e.getAmplifier(),
                                        e.isAmbient(),
                                        e.hasParticles(),
                                        e.hasIcon()))
                .toList();
    }

    private static PotionEffect effect(CombatBodyRecord.Effect effect) {
        PotionEffectType type = Registry.MOB_EFFECT.get(NamespacedKey.fromString(effect.key()));
        return type == null
                ? null
                : new PotionEffect(
                        type,
                        effect.duration(),
                        effect.amplifier(),
                        effect.ambient(),
                        effect.particles(),
                        effect.icon());
    }

    private static ItemStack[] cloneItems(ItemStack[] items) {
        ItemStack[] copy = new ItemStack[items.length];
        for (int i = 0; i < items.length; i++) if (items[i] != null) copy[i] = items[i].clone();
        return copy;
    }

    private static ItemStack[] gear(ItemStack[] items, int slot) {
        return new ItemStack[] {items[36], items[37], items[38], items[39], items[slot], items[40]};
    }

    private static String encode(ItemStack[] items) {
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(items));
    }

    private static ItemStack[] decode(String items) {
        return ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(items));
    }

    private static String fingerprint(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public void close() {
        closed = true;
        if (spawnBypass != null) spawnBypass.close();
        if (ticker != null) ticker.cancel();
        HandlerList.unregisterAll(this);
        List<CombatBodyRecord> finalStates = new ArrayList<>();
        for (Live live : new ArrayList<>(active.values())) {
            if (live.entity.isValid() && live.record.phase.equals("ACTIVE")) {
                capture(live);
                live.record.phase = "EXPIRED";
                live.record.items = null;
                finalStates.add(live.record);
            }
            remove(live);
        }
        if (!finalStates.isEmpty()) store.saveAll(finalStates);
        waiting.clear();
        restoring.clear();
        departing.clear();
        store.close();
    }
}
