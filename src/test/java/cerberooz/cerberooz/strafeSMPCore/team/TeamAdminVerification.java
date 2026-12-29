package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.command.TeamAdminCommand;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.mockito.MockedStatic;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Admin command routing and safeguards; real SQL changes are verified in TeamRankVerification. */
public final class TeamAdminVerification {
    public static void run() {
        tierCommands();
        addCommands();
        removeCommands();
        permissionsAndCompletion();
        System.out.println("Team admin commands verified: tiers, forced add, already-teamed refusal, owner removal, last-member warning, console and completion");
    }

    private static void tierCommands() {
        try (Fixture f = new Fixture()) {
            when(f.teams.adminSetTier(f.team, TeamRank.NETHERITE)).thenReturn(CompletableFuture.completedFuture(null));
            f.run("tier", "Red", "Foxes", "NeThErItE");
            verify(f.teams).adminSetTier(f.team, TeamRank.NETHERITE);
            verify(f.messages).send(eq(f.sender), eq("team.admin-tier-set"), anyMap());
            verify(f.battles).onTeamStructureChanged(f.team);
            f.run("tier", "RF", "invalid");
            verify(f.messages).send(f.sender, "team.admin-tier-invalid");
            f.run("tier", "RF");
            verify(f.messages).send(f.sender, "team.admin-tier-help");
            when(f.battles.canChangeRoster(f.team)).thenReturn(false);
            f.run("tier", "RF", "gold");
            verify(f.teams, never()).adminSetTier(f.team, TeamRank.GOLD);
            verify(f.messages).send(f.sender, "battle.roster-locked");
            when(f.battles.canChangeRoster(f.team)).thenReturn(true);
            when(f.teams.adminSetTier(f.team, TeamRank.GOLD)).thenReturn(CompletableFuture.failedFuture(new IllegalArgumentException("purchase-pending")));
            f.run("tier", "RF", "gold");
            verify(f.messages).send(f.sender, "team.admin-tier-purchase-pending");
        }
    }

    private static void addCommands() {
        try (Fixture f = new Fixture()) {
            when(f.teams.byPlayer(f.targetId)).thenReturn(f.team);
            f.run("add", "RF", "Guest");
            verify(f.teams, never()).forceJoin(any(), any());
            verify(f.messages).send(f.sender, "team.admin-add-already");
            when(f.teams.byPlayer(f.targetId)).thenReturn(null);
            when(f.battles.canChangeTeamMember(f.team, f.targetId)).thenReturn(false);
            f.run("add", "RF", "Guest");
            verify(f.teams, never()).forceJoin(any(), any());
            when(f.battles.canChangeTeamMember(f.team, f.targetId)).thenReturn(true);
            when(f.teams.forceJoin(f.targetId, f.team)).thenReturn(CompletableFuture.completedFuture(f.team));
            f.run("add", "Red", "Foxes", "Guest");
            verify(f.teams).forceJoin(f.targetId, f.team);
            verify(f.battles).onTeamMembershipChanged(f.targetId);
            verify(f.messages).send(eq(f.sender), eq("team.admin-player-added"), anyMap());
            f.run("add", "RF", "Unknown");
            verify(f.messages).send(f.sender, "team.player-not-found");
            f.bukkit.verify(() -> Bukkit.getOfflinePlayer(anyString()), never());
        }
    }

    private static void removeCommands() {
        try (Fixture f = new Fixture()) {
            // The target owns this one-member team, so removal must warn first.
            when(f.target.getUniqueId()).thenReturn(f.team.owner());
            when(f.teams.byPlayer(f.team.owner())).thenReturn(f.team);
            when(f.battles.canChangeTeamMember(f.team, f.team.owner())).thenReturn(true);
            f.run("remove", "Guest");
            verify(f.messages).send(eq(f.sender), eq("team.admin-remove-last"), anyMap());
            verify(f.teams, never()).adminRemovePlayer(any(), anyBoolean());
            when(f.teams.adminRemovePlayer(f.team.owner(), true)).thenReturn(CompletableFuture.completedFuture(
                new TeamService.LeaveOutcome(true, false, null, Map.of())));
            f.run("remove", "Guest", "confirm");
            verify(f.teams).adminRemovePlayer(f.team.owner(), true);
            verify(f.messages).send(eq(f.sender), eq("team.admin-player-removed-disbanded"), anyMap());
            verify(f.battles).onTeamStructureChanged(f.team);
            f.run("remove", "Guest", "typo");
            verify(f.messages).send(f.sender, "team.admin-remove-help");
        }
        try (Fixture f = new Fixture()) {
            f.team.addMember(f.targetId, Team.Role.MEMBER);
            when(f.teams.byPlayer(f.targetId)).thenReturn(f.team);
            when(f.teams.adminRemovePlayer(f.targetId, false)).thenReturn(CompletableFuture.completedFuture(
                new TeamService.LeaveOutcome(false, false, f.team.owner(), Map.of(f.team.owner(), Team.Role.OWNER))));
            f.run("remove", "Guest");
            verify(f.teams).adminRemovePlayer(f.targetId, false);
            verify(f.battles).onTeamMemberLeft(f.team, f.targetId);
            verify(f.messages).send(eq(f.sender), eq("team.admin-player-removed"), anyMap());
            verify(f.battles, never()).onTeamStructureChanged(any());
            // A concurrent departure can make this the last member at SQL execution time.
            when(f.teams.adminRemovePlayer(f.targetId, false)).thenReturn(CompletableFuture.failedFuture(new IllegalArgumentException("last-member")));
            f.run("remove", "Guest");
            verify(f.messages).send(eq(f.sender), eq("team.admin-remove-last"), anyMap());
        }
    }

    private static void permissionsAndCompletion() {
        try (Fixture f = new Fixture()) {
            require(f.command.onTabComplete(f.sender, null, "teama", new String[]{"tier", "RF", ""})
                .equals(List.of("copper", "diamond", "gold", "iron", "netherite")), "Tier completion lists supported keys");
            require(f.command.onTabComplete(f.sender, null, "teama", new String[]{"remove", "Guest", "c"})
                .equals(List.of("confirm")), "Remove suggests confirmation");
            f.bukkit.verify(() -> Bukkit.getOfflinePlayerIfCached(anyString()), never());
            when(f.sender.hasPermission("strafesmpcore.admin")).thenReturn(false);
            f.run("remove", "Guest", "confirm");
            verify(f.messages).send(f.sender, "no-permission");
            verify(f.teams, never()).adminRemovePlayer(any(), anyBoolean());
            require(f.command.onTabComplete(f.sender, null, "teama", new String[]{""}).isEmpty(), "No unauthorized completions");
        }
    }

    private static void require(boolean valid, String reason) { if (!valid) throw new AssertionError(reason); }

    private static final class Fixture implements AutoCloseable {
        final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        final TeamService teams = mock(TeamService.class);
        final Messages messages = mock(Messages.class);
        final BattleService battles = mock(BattleService.class);
        // A non-Player sender verifies console support as well.
        final CommandSender sender = mock(CommandSender.class);
        final UUID targetId = UUID.randomUUID();
        final OfflinePlayer target = mock(OfflinePlayer.class);
        final Team team = new Team(UUID.randomUUID(), "Red Foxes", "RF", UUID.randomUUID(), 1000, 0, 0, false);
        final TeamAdminCommand command;
        Fixture() {
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            when(plugin.isEnabled()).thenReturn(true); when(plugin.getBattles()).thenReturn(battles);
            when(sender.hasPermission("strafesmpcore.admin")).thenReturn(true);
            when(teams.all()).thenReturn(List.of(team));
            when(teams.find("Red Foxes")).thenReturn(team); when(teams.find("RF")).thenReturn(team);
            when(teams.teamPlayerName(any())).thenAnswer(call -> call.getArgument(0).toString());
            when(target.getName()).thenReturn("Guest"); when(target.getUniqueId()).thenReturn(targetId);
            when(target.hasPlayedBefore()).thenReturn(true);
            when(battles.canChangeRoster(team)).thenReturn(true);
            when(battles.canChangeTeamMember(team, targetId)).thenReturn(true);
            bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("Guest")).thenReturn(target);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            command = new TeamAdminCommand(plugin, teams, messages);
        }
        void run(String... args) { command.onCommand(sender, null, "teama", args); }
        @Override public void close() { bukkit.close(); }
    }
}
