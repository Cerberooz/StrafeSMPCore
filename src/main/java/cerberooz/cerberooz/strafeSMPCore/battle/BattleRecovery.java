package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/** Stores emergency return locations so a restart cannot strand players in the arena world. */
public final class BattleRecovery {
    private final File file;
    private final YamlConfiguration data;

    public BattleRecovery(JavaPlugin plugin) {
        file = new File(plugin.getDataFolder(), "battle-recovery.yml");
        data = YamlConfiguration.loadConfiguration(file);
    }

    public void save(UUID player, Location location) {
        String path = player.toString();
        data.set(path + ".world", location.getWorld().getUID().toString());
        data.set(path + ".x", location.getX()); data.set(path + ".y", location.getY()); data.set(path + ".z", location.getZ());
        data.set(path + ".yaw", location.getYaw()); data.set(path + ".pitch", location.getPitch());
        flush();
    }

    public Location peek(UUID player) {
        String path = player.toString();
        String worldId = data.getString(path + ".world");
        if (worldId == null) return null;
        World world;
        try { world = Bukkit.getWorld(UUID.fromString(worldId)); } catch (IllegalArgumentException exception) { world = null; }
        if (world == null) return null;
        return new Location(world, data.getDouble(path + ".x"), data.getDouble(path + ".y"), data.getDouble(path + ".z"),
            (float) data.getDouble(path + ".yaw"), (float) data.getDouble(path + ".pitch"));
    }

    public void clear(UUID player) { data.set(player.toString(), null); flush(); }

    private void flush() {
        try { data.save(file); } catch (IOException exception) { throw new IllegalStateException("Could not save battle recovery location", exception); }
    }
}
