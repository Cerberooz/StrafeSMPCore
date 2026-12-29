package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.*;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real Bukkit command-map checks for disabled, restored and conflicting command labels. */
public final class RecipeCommandVerification {
    public interface CommandSync { void syncCommands(); }

    public static void main(String[] args) throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            JavaPlugin plugin = mock(JavaPlugin.class);
            Server server = mock(Server.class, withSettings().extraInterfaces(CommandSync.class));
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(plugin.getServer()).thenReturn(server);
            when(plugin.getName()).thenReturn("StrafeSMPCore"); when(plugin.isEnabled()).thenReturn(true);
            when(server.getScheduler()).thenReturn(scheduler);
            when(server.getPluginManager()).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            bukkit.when(Bukkit::getServer).thenReturn(server);
            SimpleCommandMap map = new SimpleCommandMap(server, new HashMap<>());
            when(server.getCommandMap()).thenReturn(map);
            List<Runnable> tasks = new ArrayList<>();
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { tasks.add(call.getArgument(1)); return null; });
            var constructor = PluginCommand.class.getDeclaredConstructor(String.class, Plugin.class);
            constructor.setAccessible(true);
            PluginCommand recipes = constructor.newInstance("recipes", plugin);
            recipes.setAliases(List.of("recipebook"));
            map.register("strafesmpcore", recipes);
            RecipeCommandRegistration registration = new RecipeCommandRegistration(plugin, recipes);

            registration.update(false);
            require(map.getCommand("recipes") == null && map.getCommand("strafesmpcore:recipes") == null,
                "Disabled command is entirely absent, including its namespace");
            require(map.getCommand("recipebook") == null && map.getCommand("strafesmpcore:recipebook") == null,
                "Aliases cannot bypass module disablement");
            require(!recipes.isRegistered(), "Disabled command is unregistered");
            registration.update(false);
            require(tasks.size() == 1, "Repeated disable does not schedule extra command-tree refreshes");
            tasks.removeFirst().run(); verify((CommandSync) server).syncCommands();

            registration.update(true);
            require(map.getCommand("recipes") == recipes && map.getCommand("strafesmpcore:recipes") == recipes,
                "Reload restores both command labels");
            require(map.getCommand("recipebook") == recipes && recipes.isRegistered(), "Reload restores aliases and registration state");
            registration.update(true);
            registration.update(false); registration.update(true);
            require(tasks.size() == 1 && map.getCommand("recipes") == recipes, "Rapid toggles publish only the final state");
            tasks.removeFirst().run(); verify((CommandSync) server,times(2)).syncCommands();

            registration.update(false);
            Command other = new Command("recipes") {
                @Override public boolean execute(CommandSender sender, String label, String[] arguments) { return true; }
            };
            map.register("otherplugin",other);
            registration.update(true);
            require(map.getCommand("recipes") == other && map.getCommand("strafesmpcore:recipes") == recipes,
                "Enabling does not overwrite another plugin's root command");
            registration.update(false);
            require(map.getCommand("recipes") == other && map.getCommand("otherplugin:recipes") == other,
                "Disabling preserves another plugin's root and namespace");
            require(!map.getKnownCommands().containsValue(recipes), "All our entries are removed after a conflict");
            tasks.removeFirst().run();
            System.out.println("Recipe command verification passed: full removal, aliases, reload restoration, coalesced sync and competing plugin preservation");
        }
    }

    private static void require(boolean success,String reason) { if (!success) throw new AssertionError(reason); }
}
