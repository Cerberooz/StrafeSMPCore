package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real SQLite checkpoints and deterministic time, including command-delivery crash boundaries. */
public final class TeamBenefitsVerification {
    public static void main(String[] args)throws Exception { run(); }
    public static void run()throws Exception {
        rewardDefaults(); tierRequirements(); scalingAndEfficiency(); eligibilityAndMembership(); bankedClaims(); restartAndDelivery(); sellingEvents();
        System.out.println("Team benefits verified: scaling, batched idle cost, banked claims, cooldown, restart, atomic receipts, uncertain delivery and sale-only filtering");
    }
    private static void tierRequirements()throws Exception {
        try(Fixture f=new Fixture()) {
            f.config.set("teams.benefits.key-all.solo-cycle-seconds",60);Team team=f.team(2);f.tier(team,TeamRank.COPPER);f.start();
            Player player=f.players.getFirst();
            for(int i=0;i<6;i++)f.tick(10);
            check(f.benefits.moneyMultiplier(player.getUniqueId())==1&&f.benefits.view(team).percent()==0,"Copper has neither benefit");
            f.tier(team,TeamRank.IRON);for(int i=0;i<6;i++)f.tick(10);
            check(f.benefits.view(team).speed()==0&&f.benefits.contributionSeconds(player.getUniqueId())==0,"Iron cannot charge Key All or contribution");
            f.tier(team,TeamRank.GOLD);for(int i=0;i<6;i++)f.tick(10);
            check(f.benefits.claimCount(player.getUniqueId())==1&&f.benefits.moneyMultiplier(player.getUniqueId())==1,"Gold unlocks Key All only");
            f.tier(team,TeamRank.DIAMOND);
            check(f.benefits.moneyMultiplier(player.getUniqueId())==1.02,"Diamond immediately unlocks the online-member money bonus");
            f.tier(team,TeamRank.IRON);double progress=f.benefits.view(team).percent();f.tick(10);
            check(f.benefits.view(team).percent()==progress&&f.benefits.claimCount(player.getUniqueId())==1,"Downgrade pauses progress and preserves banked rewards");
            try{f.benefits.claim(player).join();throw new AssertionError("Locked tier claimed a reward");}catch(java.util.concurrent.CompletionException expected){}
            team.setRank(TeamRank.GOLD); // Stale live rank must not bypass the persisted tier check.
            try{f.benefits.claim(player).join();throw new AssertionError("Stale tier claimed a reward");}catch(java.util.concurrent.CompletionException expected){}
            check(f.benefits.claimCount(player.getUniqueId())==1,"Failed locked claims leave the bank intact");
            f.tier(team,TeamRank.GOLD);check(f.benefits.claim(player).join()==1&&f.commands.size()==1,"Returning to Gold unlocks the stored claim");
        }
    }
    private static void rewardDefaults()throws Exception {
        YamlConfiguration old=new YamlConfiguration();String root="teams.benefits.key-all.";
        old.set(root+"reward-description","1 Rare Key per eligible member");old.set(root+"commands",List.of("crates key give %player% rare 1"));
        org.yaml.snakeyaml.Yaml yaml=new org.yaml.snakeyaml.Yaml();
        var source=(org.yaml.snakeyaml.nodes.MappingNode)yaml.compose(new java.io.StringReader(java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/config.yml"))));
        var current=(org.yaml.snakeyaml.nodes.MappingNode)yaml.compose(new java.io.StringReader(old.saveToString()));
        var upgrade=cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.class.getDeclaredMethod("upgradeTeamBenefitDefaults",org.yaml.snakeyaml.nodes.MappingNode.class,org.yaml.snakeyaml.nodes.MappingNode.class);upgrade.setAccessible(true);
        check((int)upgrade.invoke(null,current,source)==2,"Exact old reward defaults upgrade together");
        java.io.StringWriter output=new java.io.StringWriter();yaml.serialize(current,output);
        YamlConfiguration updated=YamlConfiguration.loadConfiguration(new java.io.StringReader(output.toString()));
        check(updated.getStringList(root+"commands").equals(List.of("crates key give %player% epic 1")),"New default uses epic crate ID");
        check((int)upgrade.invoke(null,current,source)==0,"Reward default upgrade is idempotent");
        old.set(root+"commands",List.of("custom reward %player%"));current=(org.yaml.snakeyaml.nodes.MappingNode)yaml.compose(new java.io.StringReader(old.saveToString()));
        check((int)upgrade.invoke(null,current,source)==0,"Custom reward commands stay intact");
    }
    private static void scalingAndEfficiency()throws Exception {
        try(Fixture f=new Fixture()) {
            Team solo=f.team(1), full=f.team(10);f.start();
            f.bukkit.verify(Bukkit::getServicesManager,never()); // No Vault interception: cash notes and /pay remain untouched.
            check(f.benefits.view(solo).money()==1&&f.benefits.view(full).money()==1.20,"Ten-member money bonus");
            int before=f.queries;
            for(int i=0;i<6;i++)f.tick(10);
            check(Math.abs(f.benefits.view(solo).percent()-1)<.001,"Solo charges one minute per minute");
            check(Math.abs(f.benefits.view(full).percent()-1.9)<.001,"Ten members charge 90 percent faster");
            check(f.queries-before<=1,"Only one dirty checkpoint per minute, no empty reward polling");
            f.online.clear();f.tick(10);double paused=f.benefits.view(full).percent();f.tick(10);
            check(f.benefits.view(full).percent()==paused&&f.benefits.view(full).speed()==0,"Empty teams pause");
            f.online.addAll(f.players);f.tick(10);check(f.benefits.view(full).percent()>paused,"Returning online resumes saved charge");
        }
        try(Fixture f=new Fixture()) {
            f.config.set("teams.benefits.key-all.solo-cycle-seconds",60);f.team(2);f.start();
            for(int i=0;i<6;i++)f.tick(10);
            check(f.commands.isEmpty(),"Completed Key All never dispatches a command automatically");
            check(f.count("SELECT COUNT(*) FROM team_benefit_rewards WHERE status='STORED'")==2,"Each eligible teammate banks a reward");
            check(f.count("SELECT COUNT(*) FROM team_benefit_progress WHERE cycle=1")==1,"Cycle and receipt checkpoint commit together");
        }
    }
    private static void eligibilityAndMembership()throws Exception {
        try(Fixture f=new Fixture()) {
            f.config.set("teams.benefits.key-all.solo-cycle-seconds",60);
            f.config.set("teams.benefits.key-all.minimum-contribution-seconds",40);
            f.config.set("teams.benefits.key-all.membership-wait-seconds",300);
            Team team=f.team(2); f.start();
            Player late=f.players.getLast();f.online.remove(late);
            // Rejoin timestamp is new; this player must wait, even if the cycle is almost full.
            f.byPlayer.remove(late.getUniqueId());f.benefits.membershipChanged(late.getUniqueId());
            try(var sql=f.connection.prepareStatement("UPDATE team_members SET joined_at=? WHERE player_uuid=?")){sql.setLong(1,f.now);sql.setString(2,late.getUniqueId().toString());sql.executeUpdate();}
            f.byPlayer.put(late.getUniqueId(),team);f.benefits.membershipChanged(late.getUniqueId());
            for(int i=0;i<5;i++)f.tick(10);
            f.online.add(late);f.tick(10);
            check(f.benefits.claimCount(f.players.getFirst().getUniqueId())==1&&f.benefits.claimCount(late.getUniqueId())==0,"Late joiner cannot bank the nearly complete reward");
            f.config.set("teams.benefits.key-all.personal-cooldown-seconds",300);f.benefits.reload();
            f.commands.clear();for(int i=0;i<6;i++)f.tick(10);
            check(f.commands.isEmpty()&&f.benefits.claimCount(f.players.getFirst().getUniqueId())==1,"Personal cooldown prevents a second banked reward");
            f.byPlayer.remove(f.players.getFirst().getUniqueId());f.benefits.membershipChanged(f.players.getFirst().getUniqueId());
            f.byPlayer.put(f.players.getFirst().getUniqueId(),team);f.benefits.membershipChanged(f.players.getFirst().getUniqueId());
            check(f.benefits.contributionSeconds(f.players.getFirst().getUniqueId())==0,"Leave and rejoin resets contribution immediately");
        }
    }
    private static void bankedClaims()throws Exception {
        try(Fixture f=new Fixture()) {
            f.config.set("teams.benefits.key-all.solo-cycle-seconds",60);f.team(1);f.start();Player player=f.players.getFirst();
            for(int i=0;i<18;i++)f.tick(10);
            check(f.commands.isEmpty()&&f.benefits.claimCount(player.getUniqueId())==3,"Three completions store three unclaimed bundles");
            f.benefits.close();f.start();
            check(f.benefits.claimCount(player.getUniqueId())==3,"Banked bundles survive restart");
            check(f.benefits.claim(player).join()==3&&f.commands.size()==3,"One click claims all three bundles");
            check(f.commands.stream().allMatch(command->command.equals("crates key give "+player.getName()+" epic 1")),"Mythic display uses epic command ID three times");
            check(f.benefits.claim(player).join()==0&&f.commands.size()==3,"Repeated claims cannot execute a receipt twice");
            f.config.set("teams.benefits.key-all.commands",List.of("first %player%","second %player%"));f.benefits.reload();
            for(int i=0;i<6;i++)f.tick(10);
            check(f.benefits.claimCount(player.getUniqueId())==1,"Multiple configured commands still form one completion bundle");
            check(f.benefits.claim(player).join()==1&&f.commands.size()==5,"Both configured commands run once for the bundle");
        }
        try(Fixture f=new Fixture()) {
            f.config.set("teams.benefits.key-all.solo-cycle-seconds",60);f.team(1);f.start();
            for(int i=0;i<126;i++)f.tick(10);
            check(f.benefits.claim(f.players.getFirst()).join()==21&&f.commands.size()==20,"Large claims dispatch at most 20 commands initially");
            f.tick(10);check(f.commands.size()==21,"Remaining requested commands follow the performance queue");
        }
    }
    private static void restartAndDelivery()throws Exception {
        try(Fixture f=new Fixture()) {
            Team team=f.team(1);f.start();f.tick(10);f.benefits.flush();double before=f.benefits.view(team).percent();
            f.benefits.close();f.start();check(f.benefits.view(team).percent()==before,"Restart restores progress without offline catch-up");
            UUID player=f.players.getFirst().getUniqueId(), id=UUID.randomUUID();
            var reward=new TeamBenefitsStore.Reward(id,player,"OldName","crates key give %player% rare 1",f.now);
            var snapshot=new TeamBenefitsStore.Checkpoint(List.of(),List.of(),List.of(reward));
            TeamBenefitsStore.save(f.connection,snapshot);f.connection.setAutoCommit(true);
            TeamBenefitsStore.save(f.connection,snapshot);f.connection.setAutoCommit(true);
            check(f.count("SELECT COUNT(*) FROM team_benefit_rewards")==1,"Retrying a checkpoint cannot duplicate a receipt");
            check(TeamBenefitsStore.claim(f.connection,List.of(player)).isEmpty(),"Stored rewards are not eligible for automatic delivery");f.connection.setAutoCommit(true);
            check(TeamBenefitsStore.requestClaim(f.connection,player)==1,"Claim request makes only that player's stored reward deliverable");f.connection.setAutoCommit(true);
            var claimed=TeamBenefitsStore.claim(f.connection,List.of(player));f.connection.setAutoCommit(true);
            check(claimed.size()==1,"Pending receipt is leased before command dispatch");
            check(TeamBenefitsStore.claim(f.connection,List.of(player)).isEmpty(),"A dispatched receipt cannot be leased twice");f.connection.setAutoCommit(true);
            var recovered=TeamBenefitsStore.load(f.connection,false);
            check(recovered.review().contains(id.toString()),"Crash during dispatch requires review instead of automatic duplication");
            TeamBenefitsStore.status(f.connection,id,"DONE");
            check(f.count("SELECT COUNT(*) FROM team_benefit_rewards WHERE status='REVIEW'")==1,"Late acknowledgments cannot overwrite review state");
            // A SQL error rolls back the whole checkpoint, not just the receipt insert.
            try(Statement sql=f.connection.createStatement()){sql.execute("CREATE TRIGGER refuse_reward BEFORE INSERT ON team_benefit_rewards BEGIN SELECT RAISE(ABORT,'refused'); END");}
            double durable;
            try(var sql=f.connection.createStatement();var rows=sql.executeQuery("SELECT progress FROM team_benefit_progress")){rows.next();durable=rows.getDouble(1);}
            try {
                TeamBenefitsStore.save(f.connection,new TeamBenefitsStore.Checkpoint(List.of(new TeamBenefitsStore.Progress(team.id(),999,99)),List.of(),List.of(new TeamBenefitsStore.Reward(UUID.randomUUID(),player,"Player0","reward",f.now))));
                throw new AssertionError("Expected receipt failure");
            } catch(SQLException expected) { f.connection.setAutoCommit(true); }
            try(var sql=f.connection.createStatement();var rows=sql.executeQuery("SELECT progress FROM team_benefit_progress")){rows.next();check(rows.getDouble(1)==durable,"Failed reward checkpoint rolls progress back");}
        }
    }

    public enum Currency { VAULT, EXP }
    public record EcoType(Currency value) { public Currency getType(){return value;} }
    public record ShopItem(EcoType eco) { public EcoType getEcoType(){return eco;} }
    public static class ShopEvent extends org.bukkit.event.Event implements org.bukkit.event.Cancellable {
        final Player player;final String transaction;final ShopItem item;final Map<EcoType,Double> prices=new HashMap<>();double price=100;boolean cancelled;
        ShopEvent(Player player,String transaction,Currency currency){this.player=player;this.transaction=transaction;item=new ShopItem(new EcoType(currency));}
        public Player getPlayer(){return player;}public String getTransactionType(){return transaction;}public Map<EcoType,Double> getPrices(){return prices;}
        public double getPrice(){return price;}public void setPrice(double value){price=value;}public ShopItem getShopItem(){return item;}
        public boolean isCancelled(){return cancelled;}public void setCancelled(boolean value){cancelled=value;}
        public org.bukkit.event.HandlerList getHandlers(){return new org.bukkit.event.HandlerList();}
    }
    public static class WandEvent extends org.bukkit.event.Event {
        final Player player;double money=100;int items=10;WandEvent(Player player){this.player=player;}
        public Player getPlayer(){return player;}public double getMoneyMade(){return money;}public void setMoneyMade(double value){money=value;}public int getItemsSold(){return items;}
        public org.bukkit.event.HandlerList getHandlers(){return new org.bukkit.event.HandlerList();}
    }
    public static class BalanceEvent extends org.bukkit.event.Event {
        final Player player;final String cause;final java.math.BigDecimal oldBalance=new java.math.BigDecimal("1000");java.math.BigDecimal balance=new java.math.BigDecimal("1100");
        BalanceEvent(Player player,String cause){this.player=player;this.cause=cause;}
        public Player getPlayer(){return player;}public String getCause(){return cause;}public java.math.BigDecimal getOldBalance(){return oldBalance;}
        public java.math.BigDecimal getNewBalance(){return balance;}public void setNewBalance(java.math.BigDecimal value){balance=value;}
        public org.bukkit.event.HandlerList getHandlers(){return new org.bukkit.event.HandlerList();}
    }
    private static void sellingEvents()throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            TeamBenefits benefits=mock(TeamBenefits.class);Player player=mock(Player.class);UUID id=UUID.randomUUID();when(player.getUniqueId()).thenReturn(id);when(benefits.moneyMultiplier(id)).thenReturn(1.2);
            TeamSaleBoost hook=new TeamSaleBoost(mock(JavaPlugin.class),benefits);var shop=hook.shopHandler(ShopEvent.class);
            ShopEvent event=new ShopEvent(player,"SELL_SCREEN",Currency.VAULT);shop.handle(event);check(event.price==120,"Shop sale receives the team bonus");
            event=new ShopEvent(player,"BUY_SCREEN",Currency.VAULT);shop.handle(event);check(event.price==100,"Buying items is unchanged");
            event=new ShopEvent(player,"SHOPSTAND_SELL_SCREEN",Currency.VAULT);shop.handle(event);check(event.price==100,"Shopstand/player-market paths are excluded");
            event=new ShopEvent(player,"SELL_SCREEN",Currency.EXP);shop.handle(event);check(event.price==100,"Non-money currencies are unchanged");
            event=new ShopEvent(player,"SELL_SCREEN",Currency.VAULT);event.cancelled=true;shop.handle(event);check(event.price==100,"Cancelled sale is untouched");
            event=new ShopEvent(player,"SELL_ALL_COMMAND",Currency.VAULT);event.prices.put(new EcoType(Currency.VAULT),100d);event.prices.put(new EcoType(Currency.EXP),10d);shop.handle(event);
            check(event.prices.get(new EcoType(Currency.VAULT))==120&&event.prices.get(new EcoType(Currency.EXP))==10,"Bulk sales boost only the Vault currency total");
            var wand=hook.wandHandler(WandEvent.class,()->true);WandEvent sale=new WandEvent(player);wand.handle(sale);check(sale.money==120,"Vault sell-wand sale receives the bonus");
            sale=new WandEvent(player);hook.wandHandler(WandEvent.class,()->false).handle(sale);check(sale.money==100,"Non-Vault sell-wand currency is untouched");
            sale=new WandEvent(player);sale.items=0;wand.handle(sale);check(sale.money==100,"Wand without sold items cannot receive money bonus");
            var essentials=hook.essentialsHandler(BalanceEvent.class);BalanceEvent balance=new BalanceEvent(player,"COMMAND_SELL");essentials.handle(balance);
            check(balance.balance.compareTo(new java.math.BigDecimal("1120"))==0,"Essentials /sell boosts only the sale proceeds, not the existing balance");
            for(String cause:List.of("COMMAND_PAY","API","COMMAND_ECO","UNKNOWN")) {
                balance=new BalanceEvent(player,cause);essentials.handle(balance);check(balance.balance.compareTo(new java.math.BigDecimal("1100"))==0,"No multiplier for /pay, cash notes, auctions, or API deposits: "+cause);
            }
        }
    }

    private static void check(boolean pass,String message){if(!pass)throw new AssertionError(message);}
    private static final class Fixture implements AutoCloseable {
        final MockedStatic<Bukkit> bukkit=mockStatic(Bukkit.class);
        final JavaPlugin plugin=mock(JavaPlugin.class);
        final TeamService teams=mock(TeamService.class);
        final Database database=mock(Database.class);
        final YamlConfiguration config=new YamlConfiguration();
        final List<Player> online=new ArrayList<>(), players=new ArrayList<>();
        final Map<UUID,Team> byPlayer=new HashMap<>(), byTeam=new HashMap<>();
        final List<String> commands=new ArrayList<>();
        final Connection connection=DriverManager.getConnection("jdbc:sqlite::memory:");
        TeamBenefits benefits;long now=System.currentTimeMillis();int queries;
        @SuppressWarnings("unchecked") Fixture()throws Exception {
            try(Statement sql=connection.createStatement()){
                sql.execute("PRAGMA foreign_keys=ON");sql.execute("CREATE TABLE teams(id VARCHAR(36) PRIMARY KEY,team_rank VARCHAR(16))");
                sql.execute("CREATE TABLE team_members(player_uuid VARCHAR(36) PRIMARY KEY,team_id VARCHAR(36),joined_at BIGINT)");
            }
            config.set("teams.benefits.key-all.solo-cycle-seconds",6000);
            config.set("teams.benefits.key-all.minimum-contribution-seconds",0);
            config.set("teams.benefits.key-all.membership-wait-seconds",0);
            config.set("teams.benefits.key-all.personal-cooldown-seconds",0);
            when(plugin.getConfig()).thenReturn(config);when(plugin.isEnabled()).thenReturn(true);when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
            when(teams.byPlayer(any())).thenAnswer(call->byPlayer.get(call.getArgument(0)));when(teams.byId(any())).thenAnswer(call->byTeam.get(call.getArgument(0)));
            when(database.submit(any())).thenAnswer(call->{queries++;try {Object result=((Database.SqlTask<?>)call.getArgument(0)).run(connection);connection.setAutoCommit(true);return CompletableFuture.completedFuture(result);}catch(Throwable failure){connection.rollback();connection.setAutoCommit(true);return CompletableFuture.failedFuture(failure);}});
            bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(call->online);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getScheduler).thenReturn(mock(BukkitScheduler.class));
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            bukkit.when(()->Bukkit.getPlayer(any(UUID.class))).thenAnswer(call->online.stream().filter(player->player.getUniqueId().equals(call.getArgument(0))).findFirst().orElse(null));
            CommandSender console=mock(CommandSender.class);bukkit.when(Bukkit::getConsoleSender).thenReturn(mock(org.bukkit.command.ConsoleCommandSender.class));
            bukkit.when(()->Bukkit.dispatchCommand(any(),anyString())).thenAnswer(call->{commands.add(call.getArgument(1));return true;});
        }
        Team team(int count)throws Exception {
            Team team=new Team(UUID.randomUUID(),"Team"+byTeam.size(),"T",UUID.randomUUID(),1000,0,0,false);byTeam.put(team.id(),team);
            team.setRank(TeamRank.DIAMOND);
            try(var sql=connection.prepareStatement("INSERT INTO teams VALUES(?,?)")){sql.setString(1,team.id().toString());sql.setString(2,team.rank().name());sql.executeUpdate();}
            for(int i=0;i<count;i++) {
                Player player=mock(Player.class);UUID id=i==0?team.owner():UUID.randomUUID();when(player.getUniqueId()).thenReturn(id);when(player.getName()).thenReturn("Player"+players.size());when(player.isOnline()).thenAnswer(call->online.contains(player));
                if(i>0)team.addMember(id,Team.Role.MEMBER);players.add(player);online.add(player);byPlayer.put(id,team);
                try(var sql=connection.prepareStatement("INSERT INTO team_members VALUES(?,?,?)")){sql.setString(1,id.toString());sql.setString(2,team.id().toString());sql.setLong(3,now-3_600_000);sql.executeUpdate();}
            }
            return team;
        }
        void tier(Team team,TeamRank rank)throws Exception {
            team.setRank(rank);try(var sql=connection.prepareStatement("UPDATE teams SET team_rank=? WHERE id=?")){sql.setString(1,rank.name());sql.setString(2,team.id().toString());sql.executeUpdate();}
        }
        void start()throws Exception{benefits=new TeamBenefits(plugin,teams,database);benefits.start();}
        void tick(double elapsed){now+=(long)(elapsed*1000);benefits.tick(now,elapsed);}
        int count(String query)throws Exception{try(var sql=connection.createStatement();var rows=sql.executeQuery(query)){rows.next();return rows.getInt(1);}}
        @Override public void close()throws Exception{if(benefits!=null)benefits.close();bukkit.close();connection.close();}
    }
}
