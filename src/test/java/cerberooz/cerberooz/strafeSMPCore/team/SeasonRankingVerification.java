package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.PointsStore;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;

/** Default balances must not acquire a rank through registration or a season reset. */
final class SeasonRankingVerification {
    private static int checks;
    static void run() throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            AtomicInteger tick=new AtomicInteger(1);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            bukkit.when(Bukkit::getCurrentTick).thenAnswer(call->tick.get());
            for(int starting:List.of(1000,1200)) {
                StrafeSMPCore plugin=mock(StrafeSMPCore.class);YamlConfiguration config=new YamlConfiguration();
                config.set("competitive.starting-points",starting);when(plugin.getConfig()).thenReturn(config);
                Database database=mock(Database.class);when(database.points()).thenReturn(mock(PointsStore.class));
                TeamService service=new TeamService(plugin,database,mock(BlacklistWordsConfig.class));
                Team untouched=team(1,starting,0,0),winner=team(2,starting+20,1,0),loser=team(3,starting-20,0,1),returned=team(4,starting,1,1);
                Team imported=team(5,starting==1000?1200:1000,0,0);
                Map<UUID,Team> teams=field(service,"teams"),members=field(service,"byPlayer");
                for(Team team:List.of(untouched,winner,loser,returned,imported)){teams.put(team.id(),team);members.put(team.owner(),team);}
                check(service.ranked().equals(List.of(winner,loser)),"default teams are excluded and losing teams still rank");
                check(!service.ranked().contains(imported),"an imported baseline without results never ranks even when it differs from configured starting points");
                check(service.byId(untouched.id())==untouched,"unranked teams remain available outside leaderboards");
                Map<UUID,TeamService.SoloStats> stats=field(service,"soloStats");
                stats.put(untouched.owner(),new TeamService.SoloStats(starting,0,0));
                stats.put(winner.owner(),new TeamService.SoloStats(starting+20,1,0));
                stats.put(loser.owner(),new TeamService.SoloStats(starting-20,0,1));
                stats.put(returned.owner(),new TeamService.SoloStats(starting,1,1));
                stats.put(imported.owner(),new TeamService.SoloStats(imported.points(),0,0));
                publishSolo(service,stats);
                check(service.soloRanked().stream().map(Map.Entry::getKey).toList().equals(List.of(winner.owner(),loser.owner())),
                    "default solo rows do not receive ordinal ranks");
                BattleService battles=mock(BattleService.class,CALLS_REAL_METHODS);set(battles,"teams",service);set(battles,"plugin",plugin);
                check(invoke(battles,"soloRank",UUID.class,untouched.owner()).equals("&8Unranked"),"match announcement labels untouched solo players Unranked");
                check(invoke(battles,"rankingText",Team.class,untouched).equals("&8Unranked"),"team match announcements label default teams Unranked");
                check(invoke(battles,"soloRank",UUID.class,loser.owner()).equals("&x&C&0&C&0&C&0#2"),"excluded rows leave no rank gaps");
                TeamPlaceholderExpansion placeholders=new TeamPlaceholderExpansion(plugin,service,null);
                OfflinePlayer player=mock(OfflinePlayer.class);when(player.getUniqueId()).thenReturn(untouched.owner());
                for(String key:List.of("player_rank","solo_rank","team_rank"))check("None".equals(placeholders.onRequest(player,key)),"default balance has no placeholder rank: "+key);
                for(String key:List.of("solo_rank_tag","team_rank_tag"))check("".equals(placeholders.onRequest(player,key)),"default balance has no rank tag: "+key);
                check("None".equals(placeholders.onRequest(player,"player_points_rank_3")),"default balances do not fill solo leaderboard slots");
                check("None".equals(placeholders.onRequest(player,"team_points_rank_3")),"default balances do not fill team leaderboard slots");
                when(player.getUniqueId()).thenReturn(imported.owner());
                for(String key:List.of("player_rank","solo_rank","team_rank"))check("None".equals(placeholders.onRequest(player,key)),"imported zero-game balance has no placeholder rank: "+key);
                for(String key:List.of("solo_rank_tag","team_rank_tag"))check("".equals(placeholders.onRequest(player,key)),"imported zero-game balance has no rank tag: "+key);
                when(player.getUniqueId()).thenReturn(untouched.owner());
                check(Integer.toString(starting).equals(placeholders.onRequest(player,"player_points")),"unranked players still display starting points");
                winner.setPoints(starting);winner.setRecord(0,0);stats.put(winner.owner(),new TeamService.SoloStats(starting,0,0));
                tick.incrementAndGet();publishSolo(service,stats);
                check(service.ranked().equals(List.of(loser)) && service.soloRanked().size()==1,"a refreshed season reset removes former ranked balances");
            }
        }
        System.out.println("Season ranking verification passed: "+checks+" assertions");
    }
    private static Team team(int id,int points,int wins,int losses) {
        return new Team(new UUID(0,id),"Team"+id,"T"+id,new UUID(1,id),points,wins,losses,false);
    }
    private static void publishSolo(TeamService service,Map<UUID,TeamService.SoloStats> stats)throws Exception {
        var sort=TeamService.class.getDeclaredMethod("sortedSoloRanking",List.class);sort.setAccessible(true);
        set(service,"soloRanking",sort.invoke(service,new ArrayList<>(stats.entrySet())));
    }
    @SuppressWarnings("unchecked") private static <T>T field(Object target,String name)throws Exception {
        var field=target.getClass().getDeclaredField(name);field.setAccessible(true);return (T)field.get(target);
    }
    private static void set(Object target,String name,Object value)throws Exception {
        var field=target.getClass().getDeclaredField(name);field.setAccessible(true);field.set(target,value);
    }
    private static Object invoke(Object target,String name,Class<?> type,Object arg)throws Exception {
        var method=target.getClass().getDeclaredMethod(name,type);method.setAccessible(true);return method.invoke(target,arg);
    }
    private static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);checks++;}
}
