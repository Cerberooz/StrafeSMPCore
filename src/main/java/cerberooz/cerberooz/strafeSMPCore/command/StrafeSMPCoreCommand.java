package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.SupabaseExporter;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class StrafeSMPCoreCommand implements CommandExecutor, TabCompleter {
    private final JavaPlugin plugin;
    private final Database database;
    private final Messages messages;

    public StrafeSMPCoreCommand(JavaPlugin plugin, Database database, Messages messages) {
        this.plugin = plugin;
        this.database = database;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
            try {
                ((StrafeSMPCore) plugin).reloadUserConfiguration();
                messages.send(sender, "reload.done");
                messages.send(sender, "reload.restart-note");
            } catch (Exception error) {
                plugin.getLogger().severe("Could not reload StrafeSMPCore configuration: " + error.getMessage());
                messages.send(sender, "reload.failed");
            }
            return true;
        }
        if (args.length != 2 || !args[0].equalsIgnoreCase("export")) { messages.send(sender, "command.usage"); return true; }
        if (!sender.hasPermission("strafesmpcore.export") && !sender.hasPermission("strafesmpcore.admin")) { messages.send(sender, "no-permission"); return true; }
        String kind = switch (args[1].toLowerCase(Locale.ROOT)) {
            case "team", "teams" -> "teams";
            case "player", "players" -> "players";
            case "all" -> "all";
            default -> null;
        };
        if (kind == null) { messages.send(sender, "command.usage"); return true; }
        messages.send(sender, "export.started", Map.of("kind", kind));
        database.exportToSupabase(kind).whenComplete((summary, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
            if (error != null) {
                plugin.getLogger().warning("Supabase data export failed: " + rootMessage(error));
                messages.send(sender, "export.failed");
                return;
            }
            messages.send(sender, "export.completed", Map.of(
                "id", summary.exportId(), "kind", summary.kind(), "teams", summary.teams(), "members", summary.members(),
                "team_battles", summary.teamBattles(), "players", summary.players(), "solo_battles", summary.soloBattles()));
            });
        });
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) return List.of("export", "reload").stream().filter(x -> x.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 2 && args[0].equalsIgnoreCase("export")) return List.of("teams", "players", "all").stream().filter(x -> x.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        return List.of();
    }

    private static String rootMessage(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        return cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage());
    }
}
