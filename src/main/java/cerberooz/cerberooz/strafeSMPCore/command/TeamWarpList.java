package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamFormatting;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Map;

final class TeamWarpList {
    private static final Component BUTTON = MiniMessage.miniMessage()
            .deserialize("<gradient:#7DF9FF:#00C2E8><bold>[Warp]</bold></gradient>")
            .hoverEvent(HoverEvent.showText(Component.text("Click to Warp", TextColor.color(0x7DF9FF))));

    private TeamWarpList() {}

    static void show(CommandSender sender, Team team, Messages messages, boolean admin) {
        if (team == null) { messages.send(sender, "team.no-team"); return; }
        messages.send(sender, "team.warp-list-title", Map.of("team", TeamFormatting.plain(team.name()), "count", team.warps().size()));
        if (team.warps().isEmpty()) { messages.sendWithoutPrefix(sender, "team.warp-list-empty"); return; }
        String command = admin ? "/teama warp " + team.id() + " " : "/team warp ";
        for (String name : team.warps().keySet().stream().sorted(String.CASE_INSENSITIVE_ORDER).toList()) {
            Component button = BUTTON.clickEvent(ClickEvent.runCommand(command + name));
            if (!admin && !team.warpPassword(name).isEmpty() && sender instanceof Player player
                    && !TeamCommand.canBypassWarpPassword(player, team))
                button = BUTTON.clickEvent(ClickEvent.suggestCommand(command + name + " "))
                        .hoverEvent(HoverEvent.showText(Component.text("Password required", TextColor.color(0x7DF9FF))));
            messages.sendWithoutPrefix(sender, "team.warp-list-entry", Map.of("warp", name, "button", button));
        }
    }
}
