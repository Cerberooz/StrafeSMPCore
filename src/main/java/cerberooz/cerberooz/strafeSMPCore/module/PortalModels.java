package cerberooz.cerberooz.strafeSMPCore.module;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Exports portal models and only exposes a mesh to clients that loaded a pack containing it. */
final class PortalModels implements Listener {
    private static final String ASSETS = "assets/strafesmpcore/";
    private static final String ITEMS = "items/portal/";
    private static final String MODELS = "models/item/portal/";
    private static final String JSON = ".json";
    private final JavaPlugin plugin;
    private final Runnable refresh;
    private final Map<UUID, LinkedHashSet<UUID>> loaded = new HashMap<>();
    private final Map<UUID, Set<String>> uploaded = new LinkedHashMap<>();
    private Plugin registeredOraxen;
    private boolean exporting;
    private int archiveReads;

    PortalModels(JavaPlugin plugin, Runnable refresh) {
        this.plugin = plugin;
        this.refresh = refresh;
        attachUploadListener();
    }

    boolean hasModel(Player player, String model) {
        var packs = loaded.get(player.getUniqueId());
        if (packs == null) return false;
        for (UUID pack : packs) if (uploaded.getOrDefault(pack, Set.of()).contains(model)) return true;
        return false;
    }

    boolean updateStatus(UUID player, UUID pack, Status status) {
        if (status == Status.SUCCESSFULLY_LOADED) {
            var packs = loaded.computeIfAbsent(player, ignored -> new LinkedHashSet<>());
            if (!packs.add(pack)) return false;
            while (packs.size() > 8) packs.removeFirst();
            return true;
        }
        if (status == Status.ACCEPTED || status == Status.DOWNLOADED) return false;
        var packs = loaded.get(player);
        if (packs == null || !packs.remove(pack)) return false;
        if (packs.isEmpty()) loaded.remove(player);
        return true;
    }

    void quit(UUID player) { loaded.remove(player); }

    void export(Map<String, PortalSurface> surfaces, Consumer<String> reply) {
        Plugin oraxen = oraxen();
        if (oraxen == null) {
            reply.accept("Oraxen is required to build cropped portal models.");
            return;
        }
        attachUploadListener();
        if (exporting) {
            reply.accept("Portal models are already being exported.");
            return;
        }
        exporting = true;
        Path assets = oraxen.getDataFolder().toPath().resolve("pack").resolve(ASSETS);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Exception failure = null;
            try {
                writeAssets(assets, surfaces);
            } catch (IOException | RuntimeException error) {
                failure = error;
            }
            Exception result = failure;
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                exporting = false;
                if (result != null) {
                    plugin.getLogger().warning("Could not export portal models: " + result.getMessage());
                    reply.accept("Portal model export failed. See the console.");
                } else if (!oraxen.isEnabled()) {
                    reply.accept("Models saved. Enable Oraxen and reload its pack.");
                } else {
                    reply.accept("Portal models saved. Rebuilding the Oraxen pack.");
                    if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "oraxen reload pack")) {
                        reply.accept("Run /oraxen reload pack to publish the models.");
                    }
                }
            });
        });
    }

    static void writeAssets(Path assets, Map<String, PortalSurface> surfaces) throws IOException {
        Path items = assets.resolve(ITEMS), models = assets.resolve(MODELS);
        Files.createDirectories(items);
        Files.createDirectories(models);
        writeNetherTintSprite(assets);
        for (var entry : surfaces.entrySet()) {
            String model = entry.getKey();
            write(models.resolve(model + JSON), entry.getValue().meshJson());
            write(items.resolve(model + JSON), entry.getValue().itemJson());
        }
        prune(items, surfaces.keySet());
        prune(models, surfaces.keySet());
    }

    private static void writeNetherTintSprite(Path assets) throws IOException {
        Path texture = assets.resolve("textures/block/nether_portal_neutral.png");
        Files.createDirectories(texture.getParent());
        try (var stream = PortalModels.class.getResourceAsStream("/portal/nether_portal.png")) {
            if (stream == null) throw new IOException("Missing Nether portal source texture");
            var original = javax.imageio.ImageIO.read(stream);
            if (original == null) throw new IOException("Invalid Nether portal source texture");
            // Vanilla PNGs may be palette-indexed. Reusing that palette would quantize grey back to purple.
            var image = new java.awt.image.BufferedImage(original.getWidth(), original.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < original.getHeight(); y++) {
                for (int x = 0; x < original.getWidth(); x++) {
                    int pixel = original.getRGB(x, y);
                    int light = Math.max(pixel >> 16 & 255, Math.max(pixel >> 8 & 255, pixel & 255));
                    image.setRGB(x, y, (pixel & 0xff000000) | light << 16 | light << 8 | light);
                }
            }
            Path temporary = Files.createTempFile(texture.getParent(), "portal-tint-", ".tmp");
            try {
                javax.imageio.ImageIO.write(image, "png", temporary.toFile());
                Files.move(temporary, texture, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        }
        try (var metadata = PortalModels.class.getResourceAsStream("/portal/nether_portal.png.mcmeta")) {
            if (metadata == null) throw new IOException("Missing Nether portal animation metadata");
            Files.copy(metadata, texture.resolveSibling("nether_portal_neutral.png.mcmeta"), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void write(Path file, String content) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "portal-", ".tmp");
        try {
            Files.writeString(temporary, content, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void prune(Path folder, Set<String> desired) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.json")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String model = name.substring(0, name.length() - JSON.length());
                if (isModelId(model) && !desired.contains(model)) Files.deleteIfExists(file);
            }
        }
    }

    private static boolean isModelId(String value) {
        try { return UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private void attachUploadListener() {
        Plugin oraxen = oraxen();
        if (oraxen == null || registeredOraxen == oraxen) return;
        try {
            ClassLoader loader = oraxen.getClass().getClassLoader();
            Class<? extends Event> event = Class.forName("io.th0rgal.oraxen.api.events.OraxenPackUploadEvent", true, loader)
                .asSubclass(Event.class);
            Method provider = event.getMethod("getHostingProvider");
            Class<?> type = provider.getReturnType();
            Method id = type.getMethod("getPackUUID"), sha = type.getMethod("getSHA1");
            Bukkit.getPluginManager().registerEvent(event, this, EventPriority.MONITOR, (listener, uploadedEvent) -> {
                try {
                    Object host = provider.invoke(uploadedEvent);
                    UUID pack = (UUID) id.invoke(host);
                    byte[] hash = (byte[]) sha.invoke(host);
                    if (pack != null && hash != null && hash.length == 20) {
                        inspectArchive(pack, hash.clone(), archive(oraxen, pack));
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    plugin.getLogger().warning("Could not identify uploaded Oraxen portal models: " + error.getMessage());
                }
            }, plugin);
            registeredOraxen = oraxen;
        } catch (ReflectiveOperationException | LinkageError error) {
            plugin.getLogger().warning("This Oraxen version does not expose its pack upload event. Portal fallback visuals remain available.");
        }
    }

    private static File archive(Plugin oraxen, UUID pack) throws ReflectiveOperationException {
        Object multi = oraxen.getClass().getMethod("getMultiVersionUploadManager").invoke(oraxen);
        if (multi != null) {
            Object versions = multi.getClass().getMethod("getVersionManager").invoke(multi);
            if (versions != null) {
                var available = (Collection<?>) versions.getClass().getMethod("getAllVersions").invoke(versions);
                for (Object version : available) {
                    if (pack.equals(version.getClass().getMethod("getPackUUID").invoke(version))) {
                        return (File) version.getClass().getMethod("getPackFile").invoke(version);
                    }
                }
            }
        }
        Object resourcePack = oraxen.getClass().getMethod("getResourcePack").invoke(oraxen);
        return (File) resourcePack.getClass().getMethod("getFile").invoke(resourcePack);
    }

    private void inspectArchive(UUID pack, byte[] expectedHash, File archive) {
        if (archive == null || uploaded.containsKey(pack) || archiveReads >= 4) return;
        archiveReads++;
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            Set<String> models = Set.of();
            try {
                models = packModels(archive, expectedHash);
            } catch (Exception error) {
                plugin.getLogger().warning("Could not verify Oraxen portal assets: " + error.getMessage());
            }
            Set<String> verified = models;
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                archiveReads--;
                if (verified.isEmpty()) return;
                uploaded.put(pack, verified);
                while (uploaded.size() > 16) uploaded.remove(uploaded.keySet().iterator().next());
                refresh.run();
            });
        });
    }

    static Set<String> packModels(File file, byte[] expectedHash) throws Exception {
        try (ZipFile zip = new ZipFile(file)) {
            Set<String> result = new HashSet<>();
            String prefix = ASSETS + ITEMS;
            zip.stream().filter(entry -> !entry.isDirectory()).map(entry -> entry.getName())
                .filter(name -> name.startsWith(prefix) && name.endsWith(JSON))
                .map(name -> name.substring(prefix.length(), name.length() - JSON.length()))
                .filter(PortalModels::isModelId)
                .filter(model -> zip.getEntry(ASSETS + MODELS + model + JSON) != null)
                .forEach(result::add);
            if (result.isEmpty()) return Set.of();
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            try (var input = Files.newInputStream(file.toPath());
                 var hashed = new java.security.DigestInputStream(input, digest)) {
                hashed.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return MessageDigest.isEqual(expectedHash, digest.digest()) ? Set.copyOf(result) : Set.of();
        }
    }

    private static Plugin oraxen() {
        Plugin plugin = Bukkit.getPluginManager().getPlugin("Oraxen");
        return plugin != null && plugin.isEnabled() ? plugin : null;
    }
}
