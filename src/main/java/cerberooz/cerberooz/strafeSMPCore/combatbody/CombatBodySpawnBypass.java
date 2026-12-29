package cerberooz.cerberooz.strafeSMPCore.combatbody;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Mannequin;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.java.JavaPlugin;

/** Exempts exact, in-flight combat bodies from WorldGuard's mob-spawning denial only. */
final class CombatBodySpawnBypass implements AutoCloseable {
    private final JavaPlugin plugin;
    private final Set<Mannequin> spawning = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<RegisteredListener, RegisteredListener> replacements = new IdentityHashMap<>();
    private boolean warned;

    CombatBodySpawnBypass(JavaPlugin plugin) { this.plugin = plugin; }

    Scope begin() {
        install();
        return new Scope();
    }

    final class Scope implements AutoCloseable {
        private final Set<Mannequin> owned = Collections.newSetFromMap(new IdentityHashMap<>());
        void track(Mannequin mannequin) { owned.add(mannequin); spawning.add(mannequin); }
        @Override public void close() { spawning.removeAll(owned); }
    }

    private void install() {
        Plugin guard = Bukkit.getPluginManager().getPlugin("WorldGuard");
        if (guard == null || !guard.isEnabled()) return;
        var handlers = CreatureSpawnEvent.getHandlerList();
        // Look up current registrations for every spawn: WorldGuard may have been re-enabled.
        Set<RegisteredListener> current = Collections.newSetFromMap(new IdentityHashMap<>());
        current.addAll(Arrays.asList(handlers.getRegisteredListeners()));
        replacements.entrySet().removeIf(entry -> !current.contains(entry.getValue()));
        for (RegisteredListener original : handlers.getRegisteredListeners()) {
            if (original.getPlugin() != guard || replacements.containsValue(original)
                || !original.getListener().getClass().getName().equals(
                    "com.sk89q.worldguard.bukkit.listener.WorldGuardEntityListener")) continue;
            RegisteredListener replacement = new RegisteredListener(original.getListener(), (ignored, event) -> {},
                original.getPriority(), guard, original.isIgnoringCancelled()) {
                @Override public void callEvent(Event event) throws EventException {
                    boolean exempt = event instanceof CreatureSpawnEvent spawn && !spawn.isCancelled()
                        && spawn.getSpawnReason() == CreatureSpawnEvent.SpawnReason.CUSTOM
                        && spawn.getEntity() instanceof Mannequin body && spawning.contains(body)
                        && mayBypass(guard, spawn);
                    original.callEvent(event);
                    // This is immediately after WorldGuard's own listener, before any following
                    // listeners. Never clear a cancellation which existed before WorldGuard.
                    if (exempt) ((CreatureSpawnEvent) event).setCancelled(false);
                }
            };
            if (replace(original, replacement)) replacements.put(original, replacement);
        }
    }

    private static boolean replace(RegisteredListener original, RegisteredListener replacement) {
        var handlers = CreatureSpawnEvent.getHandlerList();
        // HandlerList has no replace operation. Re-register the one priority bucket in its
        // existing order so other plugins still run on the same side of WorldGuard as before.
        List<RegisteredListener> bucket = Arrays.stream(handlers.getRegisteredListeners())
            .filter(listener -> listener.getPriority() == original.getPriority()).toList();
        if (!bucket.contains(original)) return false;
        bucket.forEach(handlers::unregister);
        for (RegisteredListener listener : bucket) handlers.register(listener == original ? replacement : listener);
        return true;
    }

    private boolean mayBypass(Plugin guard, CreatureSpawnEvent event) {
        try { return Access.onlyMobSpawningDenied(guard, event); }
        catch (RuntimeException | LinkageError error) {
            if (!warned) {
                warned = true;
                plugin.getLogger().log(java.util.logging.Level.WARNING,
                    "Combat body WorldGuard spawn exemption unavailable; normal spawn restrictions remain active", error);
            }
            return false;
        }
    }

    @Override public void close() {
        spawning.clear();
        var handlers = CreatureSpawnEvent.getHandlerList();
        Set<RegisteredListener> current = Collections.newSetFromMap(new IdentityHashMap<>());
        current.addAll(Arrays.asList(handlers.getRegisteredListeners()));
        replacements.forEach((original, replacement) -> {
            if (!current.contains(replacement)) return;
            if (original.getPlugin().isEnabled()) replace(replacement, original);
            else handlers.unregister(replacement);
        });
        replacements.clear();
    }

    /** Kept isolated so WorldGuard remains optional at runtime. */
    static final class Access {
        static boolean onlyMobSpawningDenied(Plugin dependency, CreatureSpawnEvent event) {
            var guard = (com.sk89q.worldguard.bukkit.WorldGuardPlugin) dependency;
            var api = com.sk89q.worldguard.WorldGuard.getInstance();
            var config = guard.getConfigManager();
            if (config.activityHaltToggle || !config.useRegionsCreatureSpawnEvent) return false;
            var world = config.get(event.getEntity().getWorld().getName());
            if (!world.useRegions || !world.blockPluginSpawning) return false;
            var entityType = com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(event.getEntityType());
            if (entityType != null && world.blockCreatureSpawn.contains(entityType)) return false;
            var regions = api.getPlatform().getRegionContainer().createQuery().getApplicableRegions(
                com.sk89q.worldedit.bukkit.BukkitAdapter.adapt(event.getLocation()));
            if (regions.isVirtual()) return false; // Missing/failed region data is not an exemption.
            var denied = regions.queryValue(null, com.sk89q.worldguard.protection.flags.Flags.DENY_SPAWN);
            if (entityType != null && denied != null && denied.contains(entityType)) return false;
            return !regions.testState(null, com.sk89q.worldguard.protection.flags.Flags.MOB_SPAWNING);
        }
    }
}
