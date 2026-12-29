package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.logging.Level;

/** Optional cached combat API bridge; called only on the Bukkit thread. No player objects are retained. */
final class PvPManagerBridge {
    private final JavaPlugin plugin;
    private Plugin dependency;
    private Object manager;
    private Method playerGetter;
    private boolean failed;
    private final Map<Class<?>, CombatAccess> access = new HashMap<>();

    PvPManagerBridge(JavaPlugin plugin) { this.plugin = plugin; }

    boolean inCombat(Player player) {
        Plugin installed = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (installed == null || !installed.isEnabled()) return false;
        if (!prepare()) return true;
        try {
            Object value = lookup(player);
            return value == null || (Boolean) value.getClass().getMethod("isInCombat").invoke(value);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            failed = true; return true;
        }
    }

    void clearCombat(Player player) {
        if (!prepare()) return;
        try {
            Object combatPlayer = lookup(player);
            if (combatPlayer == null) return;
            CombatAccess methods = methods(combatPlayer);
            if (!(Boolean) methods.inCombat.invoke(combatPlayer)) return;
            if (methods.reason == null) methods.untag.invoke(combatPlayer);
            else methods.untag.invoke(combatPlayer, methods.reason);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            failed = true;
            plugin.getLogger().log(Level.WARNING,
                "Could not clear PvPManager combat tags for match returns; cancelled teleports will retain recovery data and retry.", error);
        }
    }

    private boolean prepare() {
        Plugin installed = Bukkit.getPluginManager().getPlugin("PvPManager");
        if (installed == null || !installed.isEnabled()) return false;
        if (installed != dependency) {
            dependency = installed;
            manager = null;
            failed = false;
            access.clear();
        }
        return !failed;
    }

    private Object lookup(Player player) throws ReflectiveOperationException {
        if (manager == null) {
            Method getter;
            try { getter = dependency.getClass().getMethod("getPlayerManager"); }
            catch (NoSuchMethodException legacy) { getter = dependency.getClass().getMethod("getPlayerHandler"); }
            Object resolvedManager = getter.invoke(dependency);
            // Publish the cache only when both lookups succeed; failed setup must not poison cleanup.
            Method resolvedGetter;
            try { resolvedGetter = resolvedManager.getClass().getMethod("getUnchecked", Player.class); }
            catch (NoSuchMethodException legacy) { resolvedGetter = resolvedManager.getClass().getMethod("get", Player.class); }
            manager = resolvedManager; playerGetter = resolvedGetter;
        }
        return playerGetter.invoke(manager, player);
    }

    private CombatAccess methods(Object player) throws NoSuchMethodException {
        CombatAccess methods = access.get(player.getClass());
        if (methods == null) { methods = resolve(player.getClass()); access.put(player.getClass(), methods); }
        return methods;
    }

    private static CombatAccess resolve(Class<?> type) throws NoSuchMethodException {
        Method check = type.getMethod("isInCombat");
        for (Method method : type.getMethods()) {
            if (!method.getName().equals("untag") || method.getParameterCount() != 1 || !method.getParameterTypes()[0].isEnum()) continue;
            Object[] reasons = method.getParameterTypes()[0].getEnumConstants();
            for (String name : new String[]{"PLUGIN_API", "PLUGIN_DISABLE", "COMMAND"}) {
                for (Object reason : reasons) if (((Enum<?>) reason).name().equals(name)) return new CombatAccess(check, method, reason);
            }
        }
        // PvPManager 3.x used a no-argument unTag method.
        try { return new CombatAccess(check, type.getMethod("unTag"), null); }
        catch (NoSuchMethodException legacy) { return new CombatAccess(check, type.getMethod("untag"), null); }
    }

    private record CombatAccess(Method inCombat, Method untag, Object reason) { }
}

