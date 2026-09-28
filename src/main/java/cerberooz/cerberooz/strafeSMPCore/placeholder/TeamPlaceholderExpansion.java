package cerberooz.cerberooz.strafeSMPCore.placeholder;

import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;

public final class TeamPlaceholderExpansion extends PlaceholderExpansion {
    private final JavaPlugin plugin;
    private final TeamService teams;

    public TeamPlaceholderExpansion(JavaPlugin plugin, TeamService teams) { this.plugin = plugin; this.teams = teams; }
    @Override public String getIdentifier() { return "strafesmpcore"; }
    @Override public String getAuthor() { return "StrafeSMP"; }
    @Override public String getVersion() { return plugin.getPluginMeta().getVersion(); }
    @Override public boolean persist() { return true; }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        String key = params.toLowerCase(Locale.ROOT);
        if (key.startsWith("team_name_rank_")) return ranked(key, false);
        if (key.startsWith("team_prefix_rank_")) return ranked(key, true);
        if (player == null || player.getUniqueId() == null) return "None";
        Team team = teams.byPlayer(player.getUniqueId());
        TeamService.SoloStats solo = teams.soloStats(player.getUniqueId());
        if (key.equals("team_name")) return team == null ? "None" : Messages.color(team.name());
        if (key.equals("team_prefix")) return team == null ? "None" : Messages.color(team.prefix());
        if (key.equals("team_points")) return team == null || !plugin.getConfig().getBoolean("competitive.team-points", true) ? "None" : Integer.toString(team.points());
        if (key.equals("team_rank")) {
            if (team == null || !plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
            List<Team> ranked = teams.ranked();
            return Integer.toString(ranked.indexOf(team) + 1);
        }
        if (key.equals("solo_points")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.points()) : "None";
        if (key.equals("solo_wins")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.wins()) : "None";
        if (key.equals("solo_losses")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.losses()) : "None";
        if (key.equals("solo_rank")) {
            if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
            List<java.util.Map.Entry<java.util.UUID, TeamService.SoloStats>> soloRanked = teams.soloRanked();
            for (int i = 0; i < soloRanked.size(); i++) if (soloRanked.get(i).getKey().equals(player.getUniqueId())) return Integer.toString(i + 1);
            return "None";
        }
        return null;
    }

    private String ranked(String key, boolean prefix) {
        if (!plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
        String part = key.substring(key.lastIndexOf('_') + 1);
        int rank;
        try { rank = Integer.parseInt(part); } catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Team> sorted = teams.ranked();
        if (rank > sorted.size()) return "None";
        Team team = sorted.get(rank - 1);
        return Messages.color(prefix ? team.prefix() : team.name());
    }
}
