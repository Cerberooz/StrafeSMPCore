package cerberooz.cerberooz.strafeSMPCore.module;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Enemy;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Array;
import java.lang.reflect.Method;

/** Optional public protection APIs. No synthetic damage/break events, blocking player lookups or tag removal. */
final class MoleProtectionBridge {
    private final JavaPlugin plugin;
    private Plugin dependency;
    private Object query;
    private Object regionContainer;
    private Method wrap, adapt, testState, testBuild;
    private Object buildFlag, pvpFlag, breakFlag, placeFlag, mobDamageFlag, animalDamageFlag;
    private Class<?> flagType;
    private boolean warned;

    MoleProtectionBridge(JavaPlugin plugin) { this.plugin = plugin; }

    Permit permit(Player a, Player b) {
        try {
            Plugin installed = Bukkit.getPluginManager().getPlugin("WorldGuard");
            if (installed == null) return new Permit(null, null, null, a, b);
            if (!installed.isEnabled()) { warn(new IllegalStateException("WorldGuard is installed but disabled")); return null; }
            if (installed != dependency || query == null) resolve(installed);
            return new Permit(installed, wrap.invoke(installed, a), wrap.invoke(installed, b), a, b);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return null; }
    }

    Permit mobPermit(Player actor, Mob target) {
        try {
            Plugin installed = Bukkit.getPluginManager().getPlugin("WorldGuard");
            if (installed == null) return new Permit(null, null, null, actor, null, true, !(target instanceof Enemy));
            if (!installed.isEnabled()) { warn(new IllegalStateException("WorldGuard is installed but disabled")); return null; }
            if (installed != dependency || query == null) resolve(installed);
            return new Permit(installed, wrap.invoke(installed, actor), null, actor, null, true, !(target instanceof Enemy));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return null; }
    }

    private void resolve(Plugin installed) throws ReflectiveOperationException {
        ClassLoader loader = installed.getClass().getClassLoader();
        Class<?> api = Class.forName("com.sk89q.worldguard.WorldGuard", true, loader);
        Object guard = api.getMethod("getInstance").invoke(null);
        Object platform = api.getMethod("getPlatform").invoke(guard);
        Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
        Object resolvedQuery = container.getClass().getMethod("createQuery").invoke(container);
        Class<?> flags = Class.forName("com.sk89q.worldguard.protection.flags.Flags", true, loader);
        Class<?> stateFlag = Class.forName("com.sk89q.worldguard.protection.flags.StateFlag", true, loader);
        Class<?> associable = Class.forName("com.sk89q.worldguard.protection.association.RegionAssociable", true, loader);
        Class<?> location = Class.forName("com.sk89q.worldedit.util.Location", true, loader);
        Method resolvedAdapt = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, loader).getMethod("adapt", Location.class);
        Class<?> arrayType = Array.newInstance(stateFlag, 0).getClass();
        Method state = resolvedQuery.getClass().getMethod("testState", location, associable, arrayType);
        Method build = resolvedQuery.getClass().getMethod("testBuild", location, associable, arrayType);
        Method wrapper = installed.getClass().getMethod("wrapPlayer", Player.class);
        buildFlag = flags.getField("BUILD").get(null); pvpFlag = flags.getField("PVP").get(null);
        breakFlag = flags.getField("BLOCK_BREAK").get(null); placeFlag = flags.getField("BLOCK_PLACE").get(null);
        mobDamageFlag = flags.getField("MOB_DAMAGE").get(null); animalDamageFlag = flags.getField("DAMAGE_ANIMALS").get(null);
        regionContainer = container;
        query = resolvedQuery; testState = state; testBuild = build; wrap = wrapper; adapt = resolvedAdapt;
        flagType = stateFlag; dependency = installed; warned = false;
    }

    final class Permit {
        private final Plugin guard;
        private final Object a, b;
        private final Player first, second;
        private final boolean mob, animal;
        Permit(Plugin guard, Object a, Object b, Player first, Player second) {
            this(guard, a, b, first, second, false, false);
        }
        Permit(Plugin guard, Object a, Object b, Player first, Player second, boolean mob, boolean animal) {
            this.guard = guard; this.a = a; this.b = b; this.first = first; this.second = second;
            this.mob = mob; this.animal = animal;
        }
        boolean valid() {
            Plugin current = Bukkit.getPluginManager().getPlugin("WorldGuard");
            return guard == null ? current == null : guard.isEnabled() && current == guard;
        }
        boolean pvp(Location at) {
            // WorldGuard placement protection is the full-volume regionClear query. Point flags
            // (including __global__ pvp) must not add a different casting rule for player targets.
            return valid() && at != null && at.getWorld() != null && (mob || at.getWorld().getPVP());
        }
        boolean build(Location at) {
            if (guard == null) return valid() && spawnAllowed(first, at) && (second == null || spawnAllowed(second, at));
            return spawnAllowed(first, at) && buildFor(at, a)
                && (second == null || spawnAllowed(second, at) && buildFor(at, b));
        }
        /** One indexed volume query, independent of flags, membership and operator bypass. */
        boolean regionClear(World world, MoleChamberGeometry bounds) {
            if (!valid() || world == null) return false;
            if (guard == null) return true;
            try {
                ClassLoader loader = guard.getClass().getClassLoader();
                Class<?> adapter = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, loader);
                Class<?> worldType = Class.forName("com.sk89q.worldedit.world.World", true, loader);
                Object manager = regionContainer.getClass().getMethod("get", worldType)
                    .invoke(regionContainer, adapter.getMethod("adapt", World.class).invoke(null, world));
                if (manager == null) throw new IllegalStateException("WorldGuard region data is unavailable");
                Class<?> vector = Class.forName("com.sk89q.worldedit.math.BlockVector3", true, loader);
                Method at = vector.getMethod("at", int.class, int.class, int.class);
                Class<?> region = Class.forName("com.sk89q.worldguard.protection.regions.ProtectedRegion", true, loader);
                Class<?> cuboid = Class.forName("com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion", true, loader);
                Object footprint = cuboid.getConstructor(String.class, vector, vector).newInstance("strafe_mole_probe",
                    at.invoke(null, bounds.x(), bounds.y(), bounds.z()),
                    at.invoke(null, bounds.maxX(), bounds.y() + bounds.height() - 1, bounds.maxZ()));
                Object result = manager.getClass().getMethod("getApplicableRegions", region).invoke(manager, footprint);
                Class<?> resultType = Class.forName("com.sk89q.worldguard.protection.ApplicableRegionSet", true, loader);
                if (Boolean.TRUE.equals(resultType.getMethod("isVirtual").invoke(result))) return false;
                return ((java.util.Set<?>)resultType.getMethod("getRegions").invoke(result)).isEmpty();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return false; }
        }
        private boolean buildFor(Location at, Object player) {
            // Explicit BUILD denial is never overridden by an operator bypass or another allowed flag.
            return check(testState, at, player, buildFlag) && check(testBuild, at, player, breakFlag)
                && check(testBuild, at, player, placeFlag);
        }
        private boolean check(Method method, Location at, Object player, Object flag) {
            if (!valid()) return false;
            try {
                Object flags = Array.newInstance(flagType, 1); Array.set(flags, 0, flag);
                return Boolean.TRUE.equals(method.invoke(query, adapt.invoke(null, at), player, flags));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return false; }
        }
    }

    private boolean spawnAllowed(Player player, Location at) {
        if (player.isOp() || plugin.getServer().getSpawnRadius() <= 0 || plugin.getServer().getWorlds().isEmpty()
                || plugin.getServer().getWorlds().getFirst() != at.getWorld()) return true;
        Location spawn = at.getWorld().getSpawnLocation(); int radius = plugin.getServer().getSpawnRadius();
        return Math.max(Math.abs(at.getBlockX() - spawn.getBlockX()), Math.abs(at.getBlockZ() - spawn.getBlockZ())) > radius;
    }

    boolean pvpEligible(Player player) {
        try {
            Object combat = combatPlayer(player);
            if (combat == null) return !pvpInstalled();
            Class<?> type = combat.getClass();
            return Boolean.TRUE.equals(type.getMethod("hasPvPEnabled").invoke(combat))
                && !Boolean.TRUE.equals(type.getMethod("isNewbie").invoke(combat))
                && !Boolean.TRUE.equals(type.getMethod("hasRespawnProtection").invoke(combat));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return false; }
    }

    boolean teleport(Player player, Location destination) {
        try {
            Object combat = combatPlayer(player);
            if (combat == null) return !pvpInstalled() && player.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN);
            Object exemptions = combat.getClass().getMethod("getExemptions").invoke(combat);
            Method read = exemptions.getClass().getMethod("canBypassTeleportBlock");
            Method write = exemptions.getClass().getMethod("setCanBypassTeleportBlock", boolean.class);
            boolean previous = Boolean.TRUE.equals(read.invoke(exemptions));
            write.invoke(exemptions, true);
            try { return player.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN); }
            finally { write.invoke(exemptions, previous); }
        } catch (NoSuchMethodException unsupportedExemption) {
            // Older APIs may still permit normal plugin teleports; never clear their tags or uncancel events.
            return player.teleport(destination, PlayerTeleportEvent.TeleportCause.PLUGIN);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) { warn(error); return false; }
    }

    private boolean pvpInstalled() {
        Plugin installed = Bukkit.getPluginManager().getPlugin("PvPManager");
        return installed != null && installed.isEnabled();
    }
    private Object combatPlayer(Player player) throws ReflectiveOperationException {
        Plugin installed = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (installed == null || !installed.isEnabled()) return null;
        Object manager = installed.getClass().getMethod("getPlayerManager").invoke(installed);
        return manager.getClass().getMethod("getUnchecked", Player.class).invoke(manager, player);
    }
    private void warn(Throwable error) {
        if (warned) return; warned = true;
        plugin.getLogger().log(java.util.logging.Level.WARNING, "Moler's Dream could not verify protection or teleport safely; ability denied.", error);
    }
}
