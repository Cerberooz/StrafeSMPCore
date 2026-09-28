package cerberooz.cerberooz.strafeSMPCore.command;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;

public final class MatchCommand implements CommandExecutor, TabCompleter {
    private final BattleService battles;
    private final Messages messages;

    public MatchCommand(BattleService battles, Messages messages) {
        this.battles = battles;
        this.messages = messages;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "player-only");
            return true;
        }
        battles.matchCommand(player, args);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return sender instanceof Player player ? battles.matchSuggestions(player, args) : List.of();
    }
}
