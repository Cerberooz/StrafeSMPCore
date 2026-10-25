package cerberooz.cerberooz.strafeSMPCore.battle;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.List;
import java.util.Locale;

/** Paginated, permission-gated view of the main-thread arena registry. */
public final class ArenaAdminCommand {
    private ArenaAdminCommand() {}

    public static boolean execute(JavaPlugin plugin, BattleService battles, CommandSender sender, String[] args) {
        if (!sender.hasPermission("strafesmpcore.admin")) {
            sender.sendMessage(Component.text("You do not have permission.", NamedTextColor.RED));
            return true;
        }
        var engine = battles.arenaCells();
        String action = args.length > 2 ? args[2].toLowerCase(Locale.ROOT) : "list";
        if (action.equals("list")) {
            int page = 1;
            if (args.length > 3) {
                try { page = Math.max(1, Integer.parseInt(args[3])); }
                catch (NumberFormatException e) { sender.sendMessage("Page must be a number."); return true; }
            }
            if (sender instanceof Player player) {
                ArenaAdminMenu.open(player, battles, page);
                return true;
            }
            var cells = engine.cells();
            long active = cells.stream().filter(c -> List.of("RESERVED", "IN_USE").contains(c.state())).count();
            long disabled = cells.stream().filter(c -> c.state().startsWith("DISABLED") || c.state().equals("RETIRED")).count();
            int pages = Math.max(1, (cells.size() + 9) / 10);
            page = Math.min(page, pages);
            sender.sendMessage(Component.text("Arena cells: " + cells.size() + " | ready " + engine.readyCount()
                    + " | active " + active + " | disabled " + disabled, NamedTextColor.GOLD));
            sender.sendMessage("Restoration service: " + engine.status());
            if (cells.isEmpty()) sender.sendMessage("Arena registry is loading or unavailable. Check the console.");
            sender.sendMessage("Page " + page + "/" + pages + " — /strafe tiers arena list <page>");
            for (var cell : cells.subList(Math.min(cells.size(), (page - 1) * 10), Math.min(cells.size(), page * 10))) {
                sender.sendMessage(Component.text(cell.id() + " · " + cell.state() + " · " + cell.biome(), NamedTextColor.GRAY)
                        .append(Component.text(" [Visit]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/strafe tiers arena show " + cell.id()))));
            }
            return true;
        }
        if (args.length != 4 || !List.of("show", "enable", "disable").contains(action)) {
            sender.sendMessage("Usage: /strafe tiers arena list [page] | <show|enable|disable> <cell-id>");
            return true;
        }
        String id = args[3];
        var cell = engine.cells().stream().filter(c -> c.id().equals(id)).findFirst().orElse(null);
        if (cell == null) { sender.sendMessage("Unknown arena cell: " + id); return true; }
        if (action.equals("show")) {
            sender.sendMessage(Component.text(cell.id() + " — " + cell.state(), NamedTextColor.GOLD));
            sender.sendMessage("World: " + cell.world().getName() + " | footprint " + cell.size() + " × " + cell.size()
                    + " | origin " + cell.minX() + ", " + cell.minZ());
            sender.sendMessage("Biome: " + cell.biome() + " | sampled water " + String.format(Locale.ROOT, "%.2f%%", cell.water()));
            if (!cell.reason().isBlank()) sender.sendMessage("Reason: " + cell.reason());
            if (sender instanceof Player player) battles.visitArenaCell(player, id);
            return true;
        }
        sender.sendMessage("Saving arena " + action + " request...");
        var result = action.equals("enable") ? engine.enable(id) : engine.disable(id);
        result.whenComplete((changed, error) -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (error != null) sender.sendMessage("Arena update could not be saved. Cell remains unavailable; check the console.");
                else if (!Boolean.TRUE.equals(changed)) sender.sendMessage("Unknown arena cell.");
                else sender.sendMessage(action.equals("enable") ? "Cell enabled for validation/reset before reuse."
                        : "Cell disabled for future matches. An ongoing match may finish.");
            });
        });
        return true;
    }
}
