package cerberooz.cerberooz.strafeSMPCore.combatbody;

import org.bukkit.*;
import org.bukkit.entity.Player;

public final class CombatBodyProtection {
    private CombatBodyProtection() {}

    public static boolean pvpAllowed(Player attacker, Location body) {
        var dependency = Bukkit.getPluginManager().getPlugin("WorldGuard");
        if (dependency == null) return true;
        if (!dependency.isEnabled()) return false;
        try {
            return Access.allowed(attacker, body);
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    private static final class Access {
        static boolean allowed(Player player, Location body) {
            var query =
                    com.sk89q.worldguard.WorldGuard.getInstance()
                            .getPlatform()
                            .getRegionContainer()
                            .createQuery();
            var source = com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(player.getLocation());
            var target = com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(body);
            var actor = com.sk89q.worldguard.bukkit.WorldGuardPlugin.inst().wrapPlayer(player);
            var flag = com.sk89q.worldguard.protection.flags.Flags.PVP;
            var denied = com.sk89q.worldguard.protection.flags.StateFlag.State.DENY;
            return query.queryState(source, actor, flag) != denied
                    && query.queryState(target, actor, flag) != denied;
        }
    }
}
