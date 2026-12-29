package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsApiClient;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.configuration.file.YamlConfiguration;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Focused checks for TeamService stale state, persisted profile snapshots and missing warps. */
public final class TeamServiceVerification {
    public static void main(String[] args) throws Exception {
        TeamFormattingVerification.run();
        SeasonRankingVerification.run();
        verifyRenameAndDisbandSerialization();
        verifyCorruptStorageIsQuarantined();
        verifyInvalidWarpNameIsRejected();
        verifyMissingWarpIsNotReportedAsDeleted();
        verifyProfileUsesPersistedNameAndPrefix();
        verifyProfileSnapshotWaitsForRename();
        verifyDisabledPersistenceCompletionReleasesGuards();
        verifyMembershipChatInvalidation();
        TeamWarpFeaturesVerification.run();
        TeamRankVerification.run();
        TeamAdminVerification.run();
        TeamInvitePromptVerification.run();
        System.out.println("Team service verification passed: 9 scenarios (including warp password persistence and permissions)");
    }

    @SuppressWarnings("unchecked")
    private static void verifyRenameAndDisbandSerialization() {
        Fixture fixture = new Fixture();
        try {
            var firstRename = fixture.service.setName(fixture.team, "Bravo");
            var overlappingRename = fixture.service.setName(fixture.team, "Charlie");
            expectFailure(overlappingRename, "change-pending");
            expect(fixture.sqlTasks.size() == 1, "overlapping rename must not reach persistence");

            fixture.sqlResults.getFirst().complete(null);
            fixture.drainMainTasks();
            expect(fixture.service.find("Alpha") == null, "old name should stop resolving after rename");
            expect(fixture.service.find("Bravo") == fixture.team, "new name should resolve after rename");
            firstRename.join();

            var nextRename = fixture.service.setName(fixture.team, "Charlie");
            fixture.sqlResults.get(1).complete(null);
            fixture.drainMainTasks();
            nextRename.join();
            expect(fixture.service.find("Bravo") == null, "previous name must not remain as an alias");
            expect(fixture.service.find("Charlie") == fixture.team, "latest name should resolve");

            var disband = fixture.service.disband(fixture.team);
            var renameDuringDisband = fixture.service.setName(fixture.team, "Delta");
            expectFailure(renameDuringDisband, "change-pending");
            expect(fixture.sqlTasks.size() == 3, "rename must not be submitted while disband is pending");
            fixture.sqlResults.get(2).complete(null);
            fixture.drainMainTasks();
            disband.join();
            expect(fixture.service.byId(fixture.team.id()) == null, "disband should remove the team registry entry");
            expect(fixture.service.find("Charlie") == null && fixture.service.find("Delta") == null,
                "disband must remove every name index entry");
        } finally {
            fixture.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void verifyCorruptStorageIsQuarantined() throws Exception {
        Method decode = TeamService.class.getDeclaredMethod("decodeItems", String.class);
        decode.setAccessible(true);
        try {
            decode.invoke(null, "invalid-not-base64!");
            throw new AssertionError("Malformed storage should not become an empty chest");
        } catch (InvocationTargetException error) {
            expect(error.getCause() instanceof IllegalStateException, "decoder should identify invalid stored chest data");
        }

        Fixture fixture = new Fixture();
        try {
            Method loadStorage = TeamService.class.getDeclaredMethod("loadStorage", Team.class, String.class);
            loadStorage.setAccessible(true);
            loadStorage.invoke(fixture.service, fixture.team, "invalid-not-base64!");
            expect(fixture.service.storageQuarantined(fixture.team.id()), "corrupt chest should enter quarantine");
            Player owner = mock(Player.class);
            when(owner.getUniqueId()).thenReturn(fixture.team.owner());
            expect(!fixture.service.canAccessStorage(owner, fixture.team.id()), "corrupt chest should be inaccessible");
            try {
                fixture.service.storageInventory(fixture.team, "chest");
                throw new AssertionError("Quarantined chest should not open through the storage API");
            } catch (IllegalStateException expected) { }
            fixture.bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            expectFailure(fixture.service.saveStorage(fixture.team, fixture.team.storage()),
                "Team chest data is quarantined for " + fixture.team.id());

            Team healthy = new Team(UUID.randomUUID(), "Healthy", "HLY", UUID.randomUUID(), 1000, 0, 0, false);
            var teams = TeamService.class.getDeclaredField("teams");
            teams.setAccessible(true);
            ((Map<UUID, Team>) teams.get(fixture.service)).put(healthy.id(), healthy);
            Player healthyOwner = mock(Player.class);
            when(healthyOwner.getUniqueId()).thenReturn(healthy.owner());
            expect(fixture.service.canAccessStorage(healthyOwner, healthy.id()), "other teams should remain available");
        } finally {
            fixture.close();
        }
    }

    private static void verifyMissingWarpIsNotReportedAsDeleted() throws Exception {
        Fixture fixture = new Fixture();
        try {
            var result = fixture.service.deleteWarp(fixture.team, "missing");
            Connection connection = mock(Connection.class);
            PreparedStatement lock = mock(PreparedStatement.class);
            PreparedStatement exists = mock(PreparedStatement.class);
            PreparedStatement delete = mock(PreparedStatement.class);
            ResultSet teamRow = mock(ResultSet.class);
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                if (sql.startsWith("UPDATE teams SET name=name")) return lock;
                if (sql.startsWith("SELECT 1 FROM teams")) return exists;
                if (sql.startsWith("DELETE FROM team_warps")) return delete;
                throw new AssertionError("Unexpected SQL: " + sql);
            });
            when(lock.executeUpdate()).thenReturn(1);
            when(exists.executeQuery()).thenReturn(teamRow);
            when(teamRow.next()).thenReturn(true);
            when(delete.executeUpdate()).thenReturn(0);

            Throwable error = null;
            try {
                fixture.sqlTasks.getFirst().run(connection);
            } catch (Throwable failure) {
                error = failure;
            }
            expect(error instanceof IllegalArgumentException && "warp-missing".equals(error.getMessage()),
                "zero-row warp delete should report warp-missing");
            fixture.sqlResults.getFirst().completeExceptionally(error);
            fixture.drainMainTasks();
            expectFailure(result, "warp-missing");
        } finally {
            fixture.close();
        }
    }

    private static void verifyInvalidWarpNameIsRejected() {
        Fixture fixture = new Fixture();
        try {
            World world = mock(World.class);
            var save = fixture.service.setWarp(fixture.team, "bad warp", new Location(world, 0, 64, 0));
            expectFailure(save, "invalid-warp");
            expect(fixture.sqlTasks.isEmpty(), "invalid warp names must not be persisted");
        } finally {
            fixture.close();
        }
    }

    private static void verifyProfileUsesPersistedNameAndPrefix() throws Exception {
        Fixture fixture = new Fixture();
        try {
            PointsStore points = fixture.database.points();
            when(points.remoteEnabled()).thenReturn(true);
            Connection connection = mock(Connection.class);
            PreparedStatement profileQuery = mock(PreparedStatement.class);
            PreparedStatement countQuery = mock(PreparedStatement.class);
            ResultSet profileRow = mock(ResultSet.class);
            ResultSet memberCount = mock(ResultSet.class);
            when(connection.prepareStatement(anyString())).thenAnswer(call -> {
                String sql = call.getArgument(0);
                if (sql.startsWith("SELECT name,prefix FROM teams")) return profileQuery;
                if (sql.startsWith("SELECT COUNT(*) FROM team_members")) return countQuery;
                throw new AssertionError("Unexpected SQL: " + sql);
            });
            when(profileQuery.executeQuery()).thenReturn(profileRow);
            when(profileRow.next()).thenReturn(true);
            when(profileRow.getString("name")).thenReturn("Persisted Name");
            when(profileRow.getString("prefix")).thenReturn("SAVE");
            when(countQuery.executeQuery()).thenReturn(memberCount);
            when(memberCount.next()).thenReturn(true);
            when(memberCount.getInt(1)).thenReturn(3);

            Method enqueue = TeamService.class.getDeclaredMethod("enqueueTeamProfile", Connection.class, UUID.class);
            enqueue.setAccessible(true);
            enqueue.invoke(fixture.service, connection, fixture.team.id());
            verify(points).enqueueProfile(connection, "team", fixture.team.id(), "Persisted Name", "SAVE", 3);
        } finally {
            fixture.close();
        }
    }

    private static void verifyProfileSnapshotWaitsForRename() {
        Fixture fixture = new Fixture();
        try {
            PointsStore points = fixture.database.points();
            CompletableFuture<Void> queuedSnapshot = new CompletableFuture<>();
            when(points.enqueueProfileSnapshot(anyCollection())).thenReturn(queuedSnapshot);

            var rename = fixture.service.setName(fixture.team, "Bravo");
            var snapshot = fixture.service.syncLeaderboardProfiles();
            verify(points, never()).enqueueProfileSnapshot(anyCollection());

            fixture.sqlResults.getFirst().complete(null);
            fixture.drainMainTasks();
            rename.join();
            @SuppressWarnings("unchecked")
            org.mockito.ArgumentCaptor<Collection<PointsApiClient.Balance>> captor =
                org.mockito.ArgumentCaptor.forClass(Collection.class);
            verify(points).enqueueProfileSnapshot(captor.capture());
            expect(captor.getValue().stream().anyMatch(balance -> TeamFormatting.plain(balance.displayName()).equals("Bravo")),
                "leaderboard refresh should use the name committed by the pending rename");
            queuedSnapshot.complete(null);
            snapshot.join();
        } finally {
            fixture.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static void verifyDisabledPersistenceCompletionReleasesGuards() throws Exception {
        Fixture fixture = new Fixture();
        try {
            var rename = fixture.service.setName(fixture.team, "Bravo");
            when(fixture.plugin.isEnabled()).thenReturn(false);
            fixture.sqlResults.getFirst().complete(null);
            expectFailure(rename, "Plugin was disabled before team persistence completion");
            FieldAccess access = new FieldAccess(fixture.service);
            expect(access.<Set<UUID>>get("pendingTeamMutations").isEmpty(), "shutdown must release the per-team mutation guard");
            expect(access.<Set<CompletableFuture<Void>>>get("pendingTeamProfileMutations").isEmpty(),
                "shutdown must release the profile snapshot await guard");

            Team other = new Team(UUID.randomUUID(), "Other", "OTH", UUID.randomUUID(), 1000, 0, 0, false);
            access.<Map<UUID, Team>>get("teams").put(other.id(), other);
            when(fixture.plugin.isEnabled()).thenReturn(true);
            var alliance = fixture.service.alliances().change(fixture.team, other, true, null);
            when(fixture.plugin.isEnabled()).thenReturn(false);
            fixture.sqlResults.get(1).complete(null);
            expectFailure(alliance, "Plugin was disabled before alliance persistence completion");
            expect(!fixture.service.alliances().changePending(fixture.team),
                "shutdown must release alliance pending state");
        } finally {
            fixture.close();
        }

        Fixture queued = new Fixture();
        try {
            Team other = new Team(UUID.randomUUID(), "Other", "OTH", UUID.randomUUID(), 1000, 0, 0, false);
            new FieldAccess(queued.service).<Map<UUID, Team>>get("teams").put(other.id(), other);
            PointsStore points = queued.database.points();
            when(points.enqueueProfileSnapshot(anyCollection())).thenReturn(new CompletableFuture<>());
            var rename = queued.service.setName(queued.team, "Bravo");
            var refresh = queued.service.syncLeaderboardProfiles();
            var alliance = queued.service.alliances().change(queued.team, other, true, null);
            queued.sqlResults.get(0).complete(null);
            queued.sqlResults.get(1).complete(null);
            expect(!rename.isDone() && !alliance.isDone(), "async completions should wait for the queued server-thread updates");

            queued.service.flushStorageOnShutdown();
            expectFailure(rename, "Plugin is shutting down");
            expectFailure(refresh, "Plugin is shutting down");
            expectFailure(alliance, "Plugin is shutting down");
            verify(points, never()).enqueueProfileSnapshot(anyCollection());
            queued.drainMainTasks();
            expect(queued.service.find("Alpha") == queued.team && queued.service.find("Bravo") == null,
                "queued callbacks must not mutate team caches after shutdown begins");
            expect(!queued.service.alliances().areAllied(queued.team, other),
                "queued alliance callbacks must not mutate alliance caches after shutdown begins");
            expect(new FieldAccess(queued.service).<Set<UUID>>get("pendingTeamMutations").isEmpty(),
                "shutdown must release queued team mutation guards");
            expect(!queued.service.alliances().changePending(queued.team),
                "shutdown must release queued alliance guards");
        } finally {
            queued.close();
        }
    }

    private static final class FieldAccess {
        private final Object target;
        private FieldAccess(Object target) { this.target = target; }
        @SuppressWarnings("unchecked")
        private <T> T get(String name) throws Exception {
            var field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(target);
        }
    }

    private static void expectFailure(CompletableFuture<?> future, String rootMessage) {
        try {
            future.join();
            throw new AssertionError("Expected failure: " + rootMessage);
        } catch (CompletionException error) {
            Throwable root = error;
            while (root.getCause() != null) root = root.getCause();
            expect(rootMessage.equals(root.getMessage()), "Expected " + rootMessage + ", got " + root.getMessage());
        }
    }

    private static void verifyMembershipChatInvalidation() throws Exception {
        try(Fixture fixture=new Fixture()) {
            TeamChatService chat=mock(TeamChatService.class);when(fixture.plugin.getTeamChat()).thenReturn(chat);
            UUID owner=fixture.team.owner(),member=UUID.randomUUID();
            Method apply=TeamService.class.getDeclaredMethod("applyMembershipSnapshot",Team.class,UUID.class,Map.class);apply.setAccessible(true);
            apply.invoke(fixture.service,fixture.team,owner,Map.of(owner,Team.Role.OWNER,member,Team.Role.MEMBER));
            verify(chat).onMembershipChanged(member);clearInvocations(chat);
            apply.invoke(fixture.service,fixture.team,owner,Map.of(owner,Team.Role.OWNER,member,Team.Role.MANAGER));
            verifyNoInteractions(chat);
            apply.invoke(fixture.service,fixture.team,owner,Map.of(owner,Team.Role.OWNER));verify(chat).onMembershipChanged(member);
            apply.invoke(fixture.service,fixture.team,owner,Map.of(owner,Team.Role.OWNER,member,Team.Role.MEMBER));verify(chat,times(2)).onMembershipChanged(member);
            clearInvocations(chat);
            Method remove=TeamService.class.getDeclaredMethod("unregister",Team.class);remove.setAccessible(true);remove.invoke(fixture.service,fixture.team);
            verify(chat).onMembershipChanged(owner);verify(chat).onMembershipChanged(member);
        }
    }

    private static void expect(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Fixture implements AutoCloseable {
        private final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        private final Database database = mock(Database.class);
        private final List<Database.SqlTask<?>> sqlTasks = new ArrayList<>();
        private final List<CompletableFuture<Object>> sqlResults = new ArrayList<>();
        private final List<Runnable> mainTasks = new ArrayList<>();
        private final org.mockito.MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        private final TeamService service;
        private final Team team = new Team(UUID.randomUUID(), "Alpha", "ABC", UUID.randomUUID(), 1000, 0, 0, false);

        @SuppressWarnings("unchecked")
        private Fixture() {
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            when(plugin.getLogger()).thenReturn(mock(Logger.class));
            when(database.points()).thenReturn(mock(PointsStore.class));
            when(database.submit(any())).thenAnswer(call -> {
                sqlTasks.add((Database.SqlTask<?>) call.getArgument(0));
                CompletableFuture<Object> result = new CompletableFuture<>();
                sqlResults.add(result);
                return result;
            });
            when(plugin.isEnabled()).thenReturn(true);
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
                mainTasks.add(call.getArgument(1));
                return mock(org.bukkit.scheduler.BukkitTask.class);
            });
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
            service = new TeamService(plugin, database, mock(BlacklistWordsConfig.class));
            try {
                var teams = TeamService.class.getDeclaredField("teams");
                teams.setAccessible(true);
                ((Map<UUID, Team>) teams.get(service)).put(team.id(), team);
                var byName = TeamService.class.getDeclaredField("byName");
                byName.setAccessible(true);
                ((Map<String, Team>) byName.get(service)).put("alpha", team);
                var byPlayer = TeamService.class.getDeclaredField("byPlayer");
                byPlayer.setAccessible(true);
                ((Map<UUID, Team>) byPlayer.get(service)).put(team.owner(), team);
            } catch (ReflectiveOperationException error) {
                throw new AssertionError(error);
            }
        }

        private void drainMainTasks() {
            while (!mainTasks.isEmpty()) mainTasks.removeFirst().run();
        }

        @Override public void close() { bukkit.close(); }
    }
}
