package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;

public final class DuelCommand implements CommandExecutor, TabCompleter {
    private final BattleService battles;
    private final Messages messages;
    public DuelCommand(BattleService battles, Messages messages) { this.battles = battles; this.messages = messages; }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) { messages.send(sender, "player-only"); return true; }
        if (command.getName().equalsIgnoreCase("duel")) battles.friendlyDuelCommand(player, args);
        else battles.soloCommand(player, args);
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (command.getName().equalsIgnoreCase("duel")) {
            if (!(sender instanceof Player player)) return List.of();
            List<String> options;
            if (args.length == 2 && (args[0].equalsIgnoreCase("accept") || args[0].equalsIgnoreCase("deny")))
                options = battles.friendlyDuelSenders(player);
            else if (args.length == 1) {
                options = new java.util.ArrayList<>(List.of("accept", "deny"));
                org.bukkit.Bukkit.getOnlinePlayers().stream().filter(p -> p != player && player.canSee(p)).map(Player::getName).forEach(options::add);
            } else return List.of();
            String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
            return options.stream().filter(v -> v.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
        }
        if (args.length != 1) return List.of();
        String prefix = args[0].toLowerCase(Locale.ROOT);
        return List.of("queue", "cancel", "history").stream().filter(value -> value.startsWith(prefix)).toList();
    }
}
