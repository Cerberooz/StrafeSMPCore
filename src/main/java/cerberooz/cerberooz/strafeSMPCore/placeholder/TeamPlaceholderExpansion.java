package cerberooz.cerberooz.strafeSMPCore.placeholder;

import cerberooz.cerberooz.strafeSMPCore.claimables.RankDurationPlaceholder;
import cerberooz.cerberooz.strafeSMPCore.team.Team;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TeamPlaceholderExpansion extends PlaceholderExpansion {
    private static final Pattern TEAM_PLAYER_RANK = Pattern.compile("team_player_([0-9]+)_rank_([0-9]+)");
    private static final Pattern TEAM_PLAYER_SKIN_RANK = Pattern.compile("team_player_([0-9]+)_skin_rank_([0-9]+)");
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final RankedSkinProvider skins;

    public TeamPlaceholderExpansion(JavaPlugin plugin, TeamService teams, RankedSkinProvider skins) {
        this.plugin = plugin;
        this.teams = teams;
        this.skins = skins;
    }
    @Override public String getIdentifier() { return "strafesmpcore"; }
    @Override public String getAuthor() { return "StrafeSMP"; }
    @Override public String getVersion() { return plugin.getPluginMeta().getVersion(); }
    @Override public boolean persist() { return true; }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        String key = params.toLowerCase(Locale.ROOT);
        if(key.startsWith("rtpq_")) {var module=plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core?core.getRtpq():null;return module==null?"0":module.placeholder(player==null?null:player.getUniqueId(),key.substring(5));}
        if (key.startsWith("gui_")) {
            if (!(plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core) || core.getPackEditor() == null) return "";
            if (player != null && !core.isResourcePackLoaded(player.getUniqueId())) return "";
            return key.startsWith("gui_legacy_") ? core.getPackEditor().guiLegacyTitleSnippet(key.substring(11))
                    : core.getPackEditor().guiTitleSnippet(key.substring(4));
        }
        if (key.equals("team_money_multiplier") || key.equals("team_key_progress") || key.equals("team_key_speed") || key.equals("team_online_members")) {
            var benefits=plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core?core.getTeamBenefits():null;
            Team team=player==null?null:teams.byPlayer(player.getUniqueId());
            if (benefits==null || team==null) return key.equals("team_money_multiplier")?"1.00":"0";
            var state=benefits.view(team);
            return switch(key) {
                case "team_money_multiplier" -> String.format(Locale.ROOT,"%.2f",state.money());
                case "team_key_progress" -> String.format(Locale.ROOT,"%.1f",state.percent());
                case "team_key_speed" -> String.format(Locale.ROOT,"%.2f",state.speed());
                default -> Integer.toString(state.online());
            };
        }
        if (key.startsWith("rank_duration_")) return RankDurationPlaceholder.resolve(player, key.substring("rank_duration_".length()));
        if (key.startsWith("permission_duration_"))
            return RankDurationPlaceholder.resolvePermission(player, key.substring("permission_duration_".length()));
        if (key.startsWith("team_name_rank_")) return ranked(key, false);
        if (key.startsWith("team_prefix_rank_")) return ranked(key, true);
        if (key.startsWith("team_points_rank_")) return rankedTeamPoints(key);
        if (key.startsWith("team_winrate_rank_")) return rankedTeamWinrate(key);
        if (key.startsWith("team_player_")) return rankedTeamPlayer(key);
        if (key.startsWith("player_team_name_rank_")) return rankedSoloTeamName(key);
        if (key.startsWith("player_team_prefix_rank_")) return rankedSoloTeamPrefix(key);
        if (key.startsWith("player_name_rank_")) return rankedSolo(key, false);
        if (key.startsWith("player_skin_rank_")) return rankedSoloSkin(key);
        if (key.startsWith("player_points_rank_")) return rankedSolo(key, true);
        if (key.startsWith("player_winrate_rank_")) return rankedSoloWinrate(key);
        if (key.equals("solo_rank_tag")) return soloRankTag(player);
        if (key.equals("team_rank_tag")) return teamRankTag(player);
        if (player == null || player.getUniqueId() == null) return "None";
        Team team = teams.byPlayer(player.getUniqueId());
        TeamService.SoloStats solo = teams.soloStats(player.getUniqueId());
        if (key.equals("team_name")) return team == null ? "None" : Messages.color(team.name());
        if (key.equals("team_prefix")) return team == null ? "None" : Messages.color(team.prefix());
        if (key.equals("team_points")) return team == null || !plugin.getConfig().getBoolean("competitive.team-points", true) ? "None" : Integer.toString(team.points());
        if (key.equals("team_rank")) {
            if (team == null || !plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
            List<Team> ranked = teams.ranked();
            int position = ranked.indexOf(team) + 1;
            return position > 0 ? Integer.toString(position) : "None";
        }
        if (key.equals("solo_points") || key.equals("player_points")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.points()) : "None";
        if (key.equals("solo_wins")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.wins()) : "None";
        if (key.equals("solo_losses")) return plugin.getConfig().getBoolean("competitive.solo-points", true) ? Integer.toString(solo.losses()) : "None";
        if (key.equals("solo_rank") || key.equals("player_rank")) {
            if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
            List<java.util.Map.Entry<java.util.UUID, TeamService.SoloStats>> soloRanked = teams.soloRanked();
            for (int i = 0; i < soloRanked.size(); i++) if (soloRanked.get(i).getKey().equals(player.getUniqueId())) return Integer.toString(i + 1);
            return "None";
        }
        return null;
    }

    private String soloRankTag(OfflinePlayer player) {
        if (player == null || player.getUniqueId() == null
            || !plugin.getConfig().getBoolean("competitive.solo-points", true)) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> ranked = teams.soloRanked();
        for (int i = 0; i < ranked.size(); i++) {
            if (ranked.get(i).getKey().equals(player.getUniqueId())) {
                return "&8[" + rankColor(i + 1) + "#" + (i + 1) + "&8] &r";
            }
        }
        return "";
    }

    private String teamRankTag(OfflinePlayer player) {
        if (player == null || player.getUniqueId() == null
            || !plugin.getConfig().getBoolean("competitive.team-points", true)) return "";
        Team team = teams.byPlayer(player.getUniqueId());
        if (team == null) return "";
        List<Team> ranked = teams.ranked();
        int position = ranked.indexOf(team) + 1;
        return position < 1 ? "" : rankColor(position) + "#" + position + " ";
    }

    private static String rankColor(int rank) {
        return switch (rank) {
            case 1 -> "&#FFD700"; // Gold
            case 2 -> "&#C0C0C0"; // Silver
            case 3 -> "&#CD7F32"; // Bronze
            default -> "&7";
        };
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

    private String rankedSolo(String key, boolean points) {
        if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
        String suffix = key.substring(key.lastIndexOf('_') + 1);
        int rank;
        try { rank = Integer.parseInt(suffix); } catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> sorted = teams.soloRanked();
        if (rank > sorted.size()) return "None";
        Map.Entry<UUID, TeamService.SoloStats> entry = sorted.get(rank - 1);
        return points ? Integer.toString(entry.getValue().points()) : teams.soloPlayerName(entry.getKey());
    }

    private String rankedSoloSkin(String key) {
        if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("player_skin_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> sorted = teams.soloRanked();
        if (rank > sorted.size()) return "None";
        UUID id = sorted.get(rank - 1).getKey();
        return skinFor(id, teams.soloPlayerName(id));
    }

    private String skinFor(UUID id, String name) {
        return skins == null ? RankedSkinProvider.DEFAULT_SKIN_URL : skins.skinFor(id, name);
    }

    private String rankedTeamPoints(String key) {
        if (!plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("team_points_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Team> sorted = teams.ranked();
        return rank > sorted.size() ? "None" : Integer.toString(sorted.get(rank - 1).points());
    }

    private String rankedTeamWinrate(String key) {
        if (!plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("team_winrate_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Team> sorted = teams.ranked();
        if (rank > sorted.size()) return "None";
        Team team = sorted.get(rank - 1);
        return winrate(team.wins(), team.losses());
    }

    private String rankedSoloWinrate(String key) {
        if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("player_winrate_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> sorted = teams.soloRanked();
        if (rank > sorted.size()) return "None";
        TeamService.SoloStats stats = sorted.get(rank - 1).getValue();
        return winrate(stats.wins(), stats.losses());
    }

    private static String winrate(int wins, int losses) {
        long decided = (long) wins + losses;
        return String.format(Locale.ROOT, "%.1f%%", decided == 0 ? 0.0 : 100.0 * wins / decided);
    }

    private String rankedSoloTeamName(String key) {
        if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("player_team_name_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> sorted = teams.soloRanked();
        if (rank > sorted.size()) return "None";
        Team team = teams.byPlayer(sorted.get(rank - 1).getKey());
        return team == null ? "None" : Messages.color(team.name());
    }

    private String rankedSoloTeamPrefix(String key) {
        if (!plugin.getConfig().getBoolean("competitive.solo-points", true)) return "None";
        int rank;
        try { rank = Integer.parseInt(key.substring("player_team_prefix_rank_".length())); }
        catch (NumberFormatException exception) { return ""; }
        if (rank < 1) return "";
        List<Map.Entry<UUID, TeamService.SoloStats>> sorted = teams.soloRanked();
        if (rank > sorted.size()) return "None";
        Team team = teams.byPlayer(sorted.get(rank - 1).getKey());
        return team == null ? "None" : Messages.color(team.prefix());
    }

    private String rankedTeamPlayer(String key) {
        if (!plugin.getConfig().getBoolean("competitive.team-points", true)) return "None";
        boolean skin = key.contains("_skin_rank_");
        Matcher match = (skin ? TEAM_PLAYER_SKIN_RANK : TEAM_PLAYER_RANK).matcher(key);
        if (!match.matches()) return "";
        int playerPosition;
        int teamPosition;
        try {
            playerPosition = Integer.parseInt(match.group(1));
            teamPosition = Integer.parseInt(match.group(2));
        } catch (NumberFormatException exception) { return ""; }
        if (playerPosition < 1 || teamPosition < 1) return "";
        List<Team> rankedTeams = teams.ranked();
        if (teamPosition > rankedTeams.size()) return "None";
        List<Map.Entry<UUID, Team.Role>> roster = rankedTeams.get(teamPosition - 1).members().entrySet().stream()
            .filter(entry -> teams.rankingVisible(entry.getKey()))
            .sorted(Comparator.comparingInt((Map.Entry<UUID, Team.Role> entry) -> entry.getValue().ordinal())
                .thenComparing(entry -> teams.teamPlayerName(entry.getKey()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(entry -> entry.getKey().toString()))
            .toList();
        if (playerPosition > roster.size()) return "None";
        UUID id = roster.get(playerPosition - 1).getKey();
        return skin ? skinFor(id, teams.teamPlayerName(id)) : teams.teamPlayerName(id);
    }
}
