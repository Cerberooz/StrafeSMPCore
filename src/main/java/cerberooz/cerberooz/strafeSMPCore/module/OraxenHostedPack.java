package cerberooz.cerberooz.strafeSMPCore.module;

import java.net.URI;
import java.util.HexFormat;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Reads the published pack metadata without invoking Oraxen's automatic sender. */
final class OraxenHostedPack {
    private static final String DISPATCH = "io.th0rgal.oraxen.pack.dispatch.";
    private final JavaPlugin plugin;
    private boolean reportedFailure;

    OraxenHostedPack(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    Integer protocol(Player player) {
        Plugin oraxen = oraxen();
        if (oraxen == null) return null;
        try {
            return (Integer) invokeDispatch(oraxen, "PlayerVersionDetector", "getPlayerProtocolVersion", player);
        } catch (ReflectiveOperationException | LinkageError exception) {
            return null;
        }
    }

    boolean canSend(Player player) {
        Plugin oraxen = oraxen();
        if (oraxen == null) return true;
        try {
            return Boolean.TRUE.equals(invokeDispatch(oraxen, "PackDispatchFilter", "canSendPack", player));
        } catch (ClassNotFoundException | NoSuchMethodException exception) {
            // Older Oraxen releases may host a pack without exposing client-version rules.
            return true;
        } catch (ReflectiveOperationException | LinkageError exception) {
            reportFailure(exception);
            return false;
        }
    }

    ResourcePackInfo resolve(Integer protocol) {
        Plugin oraxen = oraxen();
        if (oraxen == null) return null;
        try {
            Object multi = null;
            try {
                multi = invoke(oraxen, "getMultiVersionUploadManager");
            } catch (NoSuchMethodException ignored) {
                // Older Oraxen releases only publish one version.
            }
            if (multi != null) {
                Object versions = invoke(multi, "getVersionManager");
                if (versions == null) return null;
                Object version = protocol == null ? invoke(versions, "getServerPackVersion")
                        : versions.getClass().getMethod("findBestVersionForProtocol", int.class).invoke(versions, protocol);
                return pack(version, "getPackSHA1");
            }
            Object manager = invoke(oraxen, "getUploadManager");
            return pack(manager == null ? null : invoke(manager, "getHostingProvider"), "getSHA1");
        } catch (ReflectiveOperationException | LinkageError | IllegalArgumentException exception) {
            reportFailure(exception);
            return null;
        }
    }

    Component prompt(Component fallback) {
        Plugin oraxen = oraxen();
        if (oraxen == null) return fallback;
        try {
            Object manager = invoke(oraxen, "getConfigsManager");
            if (manager != null && invoke(manager, "getSettings") instanceof ConfigurationSection settings) {
                String prompt = settings.getString("Pack.dispatch.prompt", "");
                if (!prompt.isBlank()) return MiniMessage.miniMessage().deserialize(prompt);
            }
        } catch (ReflectiveOperationException | LinkageError | IllegalArgumentException exception) {
            reportFailure(exception);
        }
        return fallback;
    }

    private static ResourcePackInfo pack(Object metadata, String hashGetter) throws ReflectiveOperationException {
        if (metadata == null || !(invoke(metadata, "getPackUUID") instanceof UUID id)
                || !(invoke(metadata, "getPackURL") instanceof String url) || url.isBlank()
                || !(invoke(metadata, hashGetter) instanceof byte[] hash) || hash.length != 20) return null;
        URI uri = URI.create(url);
        if (uri.getHost() == null || uri.getUserInfo() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return null;
        return ResourcePackInfo.resourcePackInfo(id, uri, HexFormat.of().formatHex(hash));
    }

    private static Object invoke(Object target, String name) throws ReflectiveOperationException {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Object invokeDispatch(Plugin oraxen, String type, String name, Player player)
            throws ReflectiveOperationException {
        return oraxen.getClass().getClassLoader().loadClass(DISPATCH + type).getMethod(name, Player.class).invoke(null, player);
    }

    private static Plugin oraxen() {
        Plugin found = Bukkit.getPluginManager().getPlugin("Oraxen");
        return found != null && found.isEnabled() ? found : null;
    }

    private void reportFailure(Throwable error) {
        if (reportedFailure) return;
        reportedFailure = true;
        plugin.getLogger().log(Level.WARNING, "Could not read Oraxen pack metadata.", error);
    }

}
