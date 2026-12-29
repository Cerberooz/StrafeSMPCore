package cerberooz.cerberooz.strafeSMPCore.team;

import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import com.sk89q.worldguard.protection.flags.registry.FlagConflictException;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.regions.GlobalProtectedRegion;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.function.BiPredicate;
import java.util.logging.Level;

/** Optional, narrowly scoped exemption from Core's permanent team/alliance protection. */
public final class FriendlyFireRegions {
    public static final String FLAG_NAME = "strafe-ignore-friendly-fire";
    private static final FriendlyFireRegions DISABLED = new FriendlyFireRegions((a, b) -> false);
    private final BiPredicate<Player, Player> policy;

    private FriendlyFireRegions(BiPredicate<Player, Player> policy) { this.policy = policy; }

    public static FriendlyFireRegions disabled() { return DISABLED; }

    /** Must run in onLoad, before WorldGuard locks its flag registry in onEnable. */
    public static FriendlyFireRegions register(JavaPlugin plugin) {
        Plugin dependency = Bukkit.getPluginManager().getPlugin("WorldGuard");
        if (dependency == null) return DISABLED;
        try {
            return WorldGuardAccess.register(plugin, dependency);
        } catch (RuntimeException | LinkageError error) {
            plugin.getLogger().log(Level.WARNING,
                "Could not register " + FLAG_NAME + "; team/ally protection remains active. Use a full server restart.", error);
            return DISABLED;
        }
    }

    public boolean allows(Player first, Player second) {
        return first != null && second != null && policy.test(first, second);
    }

    /** Combat-body equivalent: the offline owner has no Player entity to query. */
    public boolean allowsBody(Player attacker,Location body) {
        Plugin dependency=Bukkit.getPluginManager().getPlugin("WorldGuard");
        if(dependency==null||!dependency.isEnabled())return false;
        try{return WorldGuardAccess.allowsBody(attacker,body);}
        catch(RuntimeException|LinkageError unavailable){return false;}
    }

    // Isolated so servers without WorldGuard never load WorldGuard API classes.
    private static final class WorldGuardAccess {
        private final JavaPlugin plugin;
        private final Plugin dependency;
        private final StateFlag flag;
        private RegionQuery query;
        private boolean warned;

        private WorldGuardAccess(JavaPlugin plugin, Plugin dependency,
                                 StateFlag flag) {
            this.plugin = plugin; this.dependency = dependency; this.flag = flag;
        }

        static FriendlyFireRegions register(JavaPlugin plugin, Plugin dependency) {
            var registry = WorldGuard.getInstance().getFlagRegistry();
            StateFlag flag;
            try {
                flag = new StateFlag(FLAG_NAME, false);
                registry.register(flag);
            } catch (FlagConflictException conflict) {
                if (!(registry.get(FLAG_NAME) instanceof StateFlag existing))
                    throw new IllegalStateException("A non-state flag already uses " + FLAG_NAME, conflict);
                flag = existing;
            }
            WorldGuardAccess access = new WorldGuardAccess(plugin, dependency, flag);
            return new FriendlyFireRegions(access::allows);
        }

        static boolean allowsBody(Player attacker,Location body){
            if(body.getWorld()==null||!body.getWorld().equals(attacker.getWorld()))return false;
            var registered=WorldGuard.getInstance().getFlagRegistry().get(FLAG_NAME);
            if(!(registered instanceof StateFlag flag))return false;
            var query=WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
            var a=BukkitAdapter.adapt(attacker.getLocation());var b=BukkitAdapter.adapt(body);
            var first=query.getApplicableRegions(a);var second=query.getApplicableRegions(b);
            if(first.isVirtual()||second.isVirtual())return false;
            var actor=WorldGuardPlugin.inst().wrapPlayer(attacker);
            if(first.queryState(actor,flag)!=StateFlag.State.ALLOW||second.queryState(actor,flag)!=StateFlag.State.ALLOW)return false;
            for(var region:first.getRegions()){
                if(region instanceof GlobalProtectedRegion||!region.contains(b.toVector().toBlockPoint())||!second.getRegions().contains(region))continue;
                var inherited=region;while(inherited!=null&&inherited.getFlag(flag)==null)inherited=inherited.getParent();
                if(inherited!=null&&inherited.getFlag(flag)==StateFlag.State.ALLOW)return true;
            }
            return false;
        }

        boolean allows(Player first, Player second) {
            if (!plugin.isEnabled() || !dependency.isEnabled()) return false;
            Location a = first.getLocation(), b = second.getLocation();
            if (a.getWorld() == null || !a.getWorld().equals(b.getWorld())) return false;
            try {
                if (query == null) query = WorldGuard.getInstance()
                    .getPlatform().getRegionContainer().createQuery();
                var atA = BukkitAdapter.adapt(a);
                var atB = BukkitAdapter.adapt(b);
                var regionsA = query.getApplicableRegions(atA);
                var regionsB = query.getApplicableRegions(atB);
                // Virtual sets mean disabled/unavailable region data, never permission to bypass.
                if (regionsA.isVirtual() || regionsB.isVirtual()) return false;
                var guard = (WorldGuardPlugin) dependency;
                var allow = StateFlag.State.ALLOW;
                if (regionsA.queryState(guard.wrapPlayer(first), flag) != allow
                    || regionsB.queryState(guard.wrapPlayer(second), flag) != allow) return false;
                // Both effective flags must allow AND both must physically share a flagged region.
                // A global flag alone or two disconnected arenas cannot enable cross-boundary hits.
                var blockA = atA.toVector().toBlockPoint();
                var blockB = atB.toVector().toBlockPoint();
                for (var region : regionsA.getRegions()) {
                    if (region instanceof GlobalProtectedRegion
                        || !region.contains(blockA) || !region.contains(blockB)
                        || !regionsB.getRegions().contains(region)) continue;
                    var inherited = region;
                    while (inherited != null && inherited.getFlag(flag) == null) inherited = inherited.getParent();
                    if (inherited != null && inherited.getFlag(flag) == allow) return true;
                }
            } catch (RuntimeException | LinkageError error) {
                if (!warned) {
                    warned = true;
                    plugin.getLogger().log(Level.WARNING,
                        "Could not query " + FLAG_NAME + "; team/ally protection remains active.", error);
                }
            }
            return false;
        }
    }
}
