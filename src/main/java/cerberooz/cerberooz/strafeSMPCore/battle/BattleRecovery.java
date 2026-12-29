package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Durable return state; completed records retain an anchor for delayed arena teleports. */
public final class BattleRecovery implements AutoCloseable {
    private final JavaPlugin plugin;
    private final Path directory;
    private final NamespacedKey spectatorReturnMode;
    private final Map<UUID, SavedState> records = new ConcurrentHashMap<>();
    private final Set<UUID> damagedRecords = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(1024), runnable -> {
            Thread thread = new Thread(runnable, "strafe-battle-recovery");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());

    public BattleRecovery(JavaPlugin plugin) {
        this.plugin = plugin;
        spectatorReturnMode = new NamespacedKey(plugin, "battle-spectator-return-mode");
        directory = plugin.getDataFolder().toPath().resolve("battle-recovery");
        try {
            Files.createDirectories(directory);
            try (var files = Files.newDirectoryStream(directory, "*.yml")) {
                for (Path file : files) {
                    UUID id;
                    try { id = UUID.fromString(file.getFileName().toString().replace(".yml", "")); }
                    catch (IllegalArgumentException ignored) { continue; }
                    try {
                        YamlConfiguration yaml = new YamlConfiguration();
                        yaml.load(file.toFile());
                        records.put(id, read(yaml, ""));
                    } catch (Exception exception) {
                        damagedRecords.add(id);
                        plugin.getLogger().severe("Invalid battle recovery record " + file + "; preserved for repair: " + exception.getMessage());
                    }
                }
            }
            // Legacy location-only records remain as a backup. Per-player records take precedence.
            File legacy = new File(plugin.getDataFolder(), "battle-recovery.yml");
            if (legacy.exists()) {
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.load(legacy);
                for (String key : yaml.getKeys(false)) {
                    try {
                        UUID id = UUID.fromString(key);
                        if (!damagedRecords.contains(id) && !records.containsKey(id)) records.put(id, read(yaml, key + "."));
                    } catch (IllegalArgumentException exception) {
                        plugin.getLogger().warning("Invalid legacy battle recovery entry " + key + "; entry preserved.");
                    }
                }
            }
        } catch (Exception exception) { throw new IllegalStateException("Could not load battle recovery records", exception); }
    }

    /** Bukkit state is captured on the server thread; disk work uses a bounded dedicated writer. */
    public CompletableFuture<Void> saveAsync(Player player) { return persist(player.getUniqueId(), capture(player)); }

    public boolean hasPending(UUID player) {
        SavedState state = records.get(player);
        return state != null && state.pending;
    }
    /** An immutable identity used to reject callbacks from older sessions. */
    public Object snapshotToken(UUID player) { return records.get(player); }
    public Location peek(UUID player) { return hasPending(player) ? previousLocation(player) : null; }
    public Location previousLocation(UUID player) {
        SavedState state = records.get(player);
        if (state == null) return null;
        World world = Bukkit.getWorld(state.world);
        return world == null ? null : new Location(world, state.x, state.y, state.z, state.yaw, state.pitch);
    }

    boolean markSpectatorEntry(Player player) {
        SavedState state = records.get(player.getUniqueId());
        if (state == null || !state.pending || state.mode != player.getGameMode()) return false;
        // Paper saves this marker together with the game mode in playerdata.
        if (state.mode != GameMode.SPECTATOR)
            player.getPersistentDataContainer().set(spectatorReturnMode, PersistentDataType.STRING, state.mode.name());
        return true;
    }

    boolean hasSpectatorReturn(Player player) {
        return markedReturnMode(player) != null;
    }

    private GameMode markedReturnMode(Player player) {
        String mode = player.getPersistentDataContainer().get(spectatorReturnMode, PersistentDataType.STRING);
        if (mode == null) return null;
        try {
            return GameMode.valueOf(mode);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Completed anchors may only restore a spectator mode change still marked in playerdata. */
    public void restoreState(Player player) {
        SavedState state = records.get(player.getUniqueId());
        boolean pending = state != null && state.pending;
        GameMode markedMode = markedReturnMode(player);
        if (!pending && markedMode == null) return;
        GameMode mode = pending ? state.mode : player.getGameMode() == GameMode.SPECTATOR ? markedMode : null;
        if (player.getGameMode() == GameMode.SPECTATOR) player.setSpectatorTarget(null);
        if (mode != null) {
            player.setGameMode(mode);
            if (player.getGameMode() != mode) throw new IllegalStateException("Game mode restoration was cancelled for " + player.getName());
        }
        if (pending) {
            if (state.mode != null) {
                player.setAllowFlight(state.allowFlight);
                player.setFlying(state.allowFlight && state.flying);
            }
            player.setWorldBorder(state.border == null ? null : state.border.restore());
            player.setGlowing(state.glowing);
        }
        player.setFallDistance(0);
        player.getPersistentDataContainer().remove(spectatorReturnMode);
    }

    /** Completion is durable, while the previous location remains available for late PvPManager returns. */
    public CompletableFuture<Void> clearAsync(UUID player) {
        // Resolve after earlier queued saves, so cancelling an entry before its write finishes is safe.
        return persist(player, () -> {
            SavedState state = records.get(player);
            return state == null || !state.pending ? state : state.completed();
        });
    }

    private CompletableFuture<Void> persist(UUID player, SavedState state) {
        return persist(player, () -> state);
    }

    private CompletableFuture<Void> persist(UUID player, Supplier<SavedState> snapshot) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        if (damagedRecords.contains(player)) {
            result.completeExceptionally(new IllegalStateException("Repair the damaged recovery record for " + player + " before entering a match"));
            return result;
        }
        try {
            writer.execute(() -> {
                Path temporary = directory.resolve(player + ".tmp");
                Path target = directory.resolve(player + ".yml");
                try {
                    SavedState state = snapshot.get();
                    if (state == null || state == records.get(player)) { result.complete(null); return; }
                    byte[] bytes = state.yaml().saveToString().getBytes(StandardCharsets.UTF_8);
                    try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                        ByteBuffer buffer = ByteBuffer.wrap(bytes);
                        while (buffer.hasRemaining()) channel.write(buffer);
                        channel.force(true);
                    }
                    try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                    catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
                    // Linux supports syncing the rename as well. Windows does not expose directory channels.
                    if (File.separatorChar != '\\') {
                        try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) { parent.force(true); }
                    }
                    records.put(player, state);
                    result.complete(null);
                } catch (Exception exception) {
                    result.completeExceptionally(new IllegalStateException("Could not save battle recovery state for " + player, exception));
                }
            });
        } catch (RuntimeException exception) { result.completeExceptionally(exception); }
        return result;
    }

    private SavedState capture(Player player) {
        Location location = player.getLocation();
        WorldBorder border = player.getWorldBorder();
        return new SavedState(location.getWorld().getUID(), location.getX(), location.getY(), location.getZ(),
            location.getYaw(), location.getPitch(), true, player.getGameMode(), player.getAllowFlight(),
            player.isFlying(), player.isGlowing(), border == null ? null : BorderState.capture(border));
    }
    private static SavedState read(YamlConfiguration yaml, String p) {
        UUID world = UUID.fromString(yaml.getString(p + "world", ""));
        double x = yaml.getDouble(p + "x"), y = yaml.getDouble(p + "y"), z = yaml.getDouble(p + "z");
        float yaw = (float) yaml.getDouble(p + "yaw"), pitch = (float) yaml.getDouble(p + "pitch");
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || !Float.isFinite(yaw) || !Float.isFinite(pitch))
            throw new IllegalArgumentException("Non-finite recovery location");
        String mode = yaml.getString(p + "mode");
        return new SavedState(world, x, y, z, yaw, pitch, yaml.getBoolean(p + "pending", true),
            mode == null ? null : GameMode.valueOf(mode), yaml.getBoolean(p + "allow-flight"),
            yaml.getBoolean(p + "flying"), yaml.getBoolean(p + "glowing"),
            yaml.isConfigurationSection(p + "border") ? BorderState.read(yaml, p + "border.") : null);
    }
    private record SavedState(UUID world, double x, double y, double z, float yaw, float pitch,
                              boolean pending, GameMode mode, boolean allowFlight, boolean flying,
                              boolean glowing, BorderState border) {
        SavedState completed() { return new SavedState(world, x, y, z, yaw, pitch, false, mode, allowFlight, flying, glowing, border); }
        YamlConfiguration yaml() {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("world", world.toString());
            yaml.set("x", x); yaml.set("y", y); yaml.set("z", z); yaml.set("yaw", yaw); yaml.set("pitch", pitch);
            yaml.set("pending", pending); yaml.set("mode", mode == null ? null : mode.name());
            yaml.set("allow-flight", allowFlight); yaml.set("flying", flying); yaml.set("glowing", glowing);
            if (border != null) border.write(yaml);
            return yaml;
        }
    }
    private record BorderState(double x, double z, double size, double damage, double buffer, int warningDistance, int warningTicks) {
        static BorderState capture(WorldBorder border) {
            return new BorderState(border.getCenter().getX(), border.getCenter().getZ(), border.getSize(),
                border.getDamageAmount(), border.getDamageBuffer(), border.getWarningDistance(), border.getWarningTimeTicks());
        }
        static BorderState read(YamlConfiguration yaml, String p) {
            BorderState state = new BorderState(yaml.getDouble(p + "x"), yaml.getDouble(p + "z"), yaml.getDouble(p + "size"),
                yaml.getDouble(p + "damage"), yaml.getDouble(p + "buffer"), yaml.getInt(p + "warning-distance"), yaml.getInt(p + "warning-time-ticks"));
            if (!Double.isFinite(state.x) || !Double.isFinite(state.z) || !Double.isFinite(state.size)
                || state.size < 1 || state.size > 59999968 || !Double.isFinite(state.damage) || state.damage < 0
                || !Double.isFinite(state.buffer) || state.buffer < 0 || state.warningDistance < 0 || state.warningTicks < 0)
                throw new IllegalArgumentException("Invalid recovery border");
            return state;
        }
        void write(YamlConfiguration yaml) {
            yaml.set("border.x", x); yaml.set("border.z", z); yaml.set("border.size", size);
            yaml.set("border.damage", damage); yaml.set("border.buffer", buffer);
            yaml.set("border.warning-distance", warningDistance); yaml.set("border.warning-time-ticks", warningTicks);
        }
        WorldBorder restore() {
            WorldBorder border = Bukkit.createWorldBorder();
            border.setCenter(x, z); border.setSize(size); border.setDamageAmount(damage); border.setDamageBuffer(buffer);
            border.setWarningDistance(warningDistance); border.setWarningTimeTicks(warningTicks);
            return border;
        }
    }
    @Override public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) plugin.getLogger().severe("Battle recovery writes are still pending during shutdown.");
        } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
    }
}
