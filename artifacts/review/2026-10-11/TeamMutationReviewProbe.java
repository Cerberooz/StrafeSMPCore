package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.storage.*;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitScheduler;
import java.util.*;
import java.util.concurrent.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Diagnostic reproduction, deliberately separate from the passing regression suite. */
public final class TeamMutationReviewProbe {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        var plugin = mock(StrafeSMPCore.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        var database = mock(Database.class);
        when(database.points()).thenReturn(mock(PointsStore.class));
        var blacklist = mock(BlacklistWordsConfig.class);
        when(blacklist.names()).thenReturn(List.of());
        var pending = new ArrayList<CompletableFuture<Object>>();
        when(database.submit(any())).thenAnswer(call -> {
            var future = new CompletableFuture<Object>(); pending.add(future); return future;
        });
        var scheduler = mock(BukkitScheduler.class);
        var callbacks = new ArrayList<Runnable>();
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            callbacks.add(call.getArgument(1)); return mock(org.bukkit.scheduler.BukkitTask.class);
        });
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
            var service = new TeamService(plugin, database, blacklist);
            var team = new Team(UUID.randomUUID(), "Alpha", "ABC", UUID.randomUUID(), 1000, 0, 0, false);
            var teamsField = TeamService.class.getDeclaredField("teams"); teamsField.setAccessible(true);
            ((Map<UUID,Team>) teamsField.get(service)).put(team.id(), team);
            var namesField = TeamService.class.getDeclaredField("byName"); namesField.setAccessible(true);
            ((Map<String,Team>) namesField.get(service)).put("alpha", team);
            service.setName(team, "Bravo");
            service.setName(team, "Charlie");
            if (pending.size() != 2) throw new AssertionError("Overlapping edits were not admitted");
            pending.get(0).complete(null); pending.get(1).complete(null);
            while (!callbacks.isEmpty()) callbacks.removeFirst().run();
            boolean staleAlias = service.find("Bravo") == team && TeamFormatting.plain(team.name()).equals("Charlie");
            if (!staleAlias) throw new AssertionError("Rename stale-alias scenario did not reproduce");
            System.out.println("CONFIRMED: Alpha -> Bravo and Alpha -> Charlie admitted together; Bravo still resolves to team now named Charlie.");
            ((Map<String,Team>) namesField.get(service)).clear();
            ((Map<String,Team>) namesField.get(service)).put("charlie", team);
            service.disband(team);
            service.setName(team, "Delta");
            if (pending.size() != 4) throw new AssertionError("Property edit was not admitted during pending disband");
            pending.get(2).complete(null); pending.get(3).complete(null);
            while (!callbacks.isEmpty()) callbacks.removeFirst().run();
            if (service.byId(team.id()) != null || service.find("Delta") != team)
                throw new AssertionError("Detached-team name-index scenario did not reproduce");
            System.out.println("CONFIRMED: rename admitted during disband; later callback reintroduces deleted team in name index while byId remains absent.");
            var decode = TeamService.class.getDeclaredMethod("decodeItems", String.class); decode.setAccessible(true);
            var decoded = (org.bukkit.inventory.ItemStack[]) decode.invoke(null, "invalid-not-base64!");
            if (decoded.length != 27 || Arrays.stream(decoded).anyMatch(Objects::nonNull))
                throw new AssertionError("Malformed storage did not silently become an empty chest");
            System.out.println("CONFIRMED: invalid encoded team storage silently decodes to an empty 27-slot chest.");
        }
    }
}
