package cerberooz.cerberooz.strafeSMPCore.module;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class DeathEffectModule implements Listener {
    private final JavaPlugin plugin;

    public DeathEffectModule(JavaPlugin plugin) { this.plugin = plugin; }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (!plugin.getConfig().getBoolean("modules.death-effect.enabled", true)) return;
        String soundKey = plugin.getConfig().getString("modules.death-effect.sound-effect", "minecraft:entity.wither.spawn");
        NamespacedKey key = NamespacedKey.fromString(soundKey);
        Sound sound = key == null ? null : Registry.SOUNDS.get(key);
        int radius = plugin.getConfig().getInt("modules.death-effect.sound-distance", 32);
        if (sound != null) {
            if (plugin.getConfig().getBoolean("modules.death-effect.replace-default-sound", true)) {
                event.setShouldPlayDeathSound(false);
            }
            for (Player listener : event.getEntity().getWorld().getPlayers()) {
                if (radius < 0 || listener.equals(event.getEntity()) || listener.getLocation().distanceSquared(event.getEntity().getLocation()) <= (double) radius * radius) {
                    listener.playSound(event.getEntity().getLocation(), sound, 1.0f, 1.0f);
                }
            }
        } else {
            plugin.getLogger().warning("Invalid death-effect sound key: " + soundKey);
        }
        if (plugin.getConfig().getBoolean("modules.death-effect.lightning-strike", false)) {
            event.getEntity().getWorld().strikeLightningEffect(event.getEntity().getLocation());
        }
    }
}
