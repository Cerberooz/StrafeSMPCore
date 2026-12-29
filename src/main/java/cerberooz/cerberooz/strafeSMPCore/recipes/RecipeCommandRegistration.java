package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.util.Locale;
import java.util.Objects;
import org.bukkit.command.CommandMap;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

/** Retains the declared command so reload can restore it after complete unregistration. */
public final class RecipeCommandRegistration {
    private final JavaPlugin plugin;
    private final PluginCommand command;
    private final CommandMap commands;
    private boolean refreshPending;

    public RecipeCommandRegistration(JavaPlugin plugin, PluginCommand command) {
        this.plugin = plugin;
        this.command = Objects.requireNonNull(command, "Missing recipes command declaration");
        this.commands = plugin.getServer().getCommandMap();
    }

    public void update(boolean enabled) {
        var known = commands.getKnownCommands();
        boolean registered = known.containsValue(command);
        if (enabled == registered) return;
        if (enabled) {
            command.setLabel("recipes");
            commands.register(plugin.getName().toLowerCase(Locale.ROOT), command);
        } else {
            // Remove only our entries, including namespace and aliases; leave other plugins alone.
            known.entrySet().removeIf(entry -> entry.getValue() == command);
            command.unregister(commands);
        }
        if (refreshPending) return;
        refreshPending = true;
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            refreshPending = false;
            if (!plugin.isEnabled()) return;
            try {
                // CraftServer exposes this outside the Bukkit Server interface. Rebuild Brigadier,
                // not just the client's suggestions, after changing the legacy command map.
                var server = plugin.getServer();
                server.getClass().getMethod("syncCommands").invoke(server);
            } catch (ReflectiveOperationException error) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "Could not refresh recipe command availability; restart the server to refresh its command tree", error);
            }
        });
    }
}
