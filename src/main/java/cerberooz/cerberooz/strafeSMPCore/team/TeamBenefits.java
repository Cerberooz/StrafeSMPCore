package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One ten-second online-player sweep; dirty checkpoints are batched onto the database worker. */
public final class TeamBenefits implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Database database;
    private final Map<UUID, TeamBenefitsStore.Progress> progress = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, TeamBenefitsStore.Member> members = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<UUID> dirtyTeams = new HashSet<>(), dirtyMembers = new HashSet<>();
    private final Map<UUID, TeamBenefitsStore.Reward> pending = new LinkedHashMap<>();
    private final Set<UUID> pendingPlayers = new HashSet<>();
    private final Map<UUID,Integer> storedCounts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<UUID> claiming = new HashSet<>();
    private volatile Map<UUID, Integer> onlineCounts = Map.of();
    private volatile Map<UUID, UUID> onlineTeams = Map.of();
    private volatile Settings settings;
    private BukkitTask timer;
    private boolean writing, delivering, closed;
    private long lastPulse = System.nanoTime(), lastSave;
    private long lastMaintenance = System.currentTimeMillis();
    private Consumer<Player> refresh = ignored -> {};
    private final TeamSaleBoost sales;

    public TeamBenefits(JavaPlugin plugin, TeamService teams, Database database) {
        this.plugin=plugin; this.teams=teams; this.database=database;
        reload(); sales = new TeamSaleBoost(plugin, this);
    }

    public void start() throws Exception {
        TeamBenefitsStore.Loaded loaded = database.submit(db -> TeamBenefitsStore.load(db,database.isMysql())).get(30,TimeUnit.SECONDS);
        loaded.progress().forEach(state -> {
            double charge=Double.isFinite(state.progress())?Math.max(0,Math.min(state.progress(),settings.cycleSeconds())):0;
            progress.put(state.team(),new TeamBenefitsStore.Progress(state.team(),charge,Math.max(0,state.cycle())));
        });
        loaded.members().forEach(member -> members.put(member.player(),member));
        pendingPlayers.addAll(loaded.pendingPlayers());
        storedCounts.putAll(loaded.storedCounts());
        for (String id : loaded.review()) plugin.getLogger().warning("Team reward requires review before replay: " + id);
        Bukkit.getPluginManager().registerEvents(this,plugin);
        refreshOnline();
        sales.start();
        timer = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            long nowNanos=System.nanoTime(); double elapsed=Math.min(10,Math.max(0,(nowNanos-lastPulse)/1_000_000_000d)); lastPulse=nowNanos;
            tick(System.currentTimeMillis(),elapsed);
        },200L,200L);
    }

    public void reload() {
        Settings previous=settings;
        var c=plugin.getConfig(); String root="teams.benefits.";
        List<String> commands=c.isList(root+"key-all.commands")?c.getStringList(root+"key-all.commands"):List.of("crates key give %player% epic 1");
        if (commands.size()>10 || commands.stream().anyMatch(command -> command.isBlank() || command.length()>1024 || command.contains("\n") || command.contains("\r")))
            throw new IllegalArgumentException("Team benefits require at most 10 nonempty reward commands of at most 1024 characters");
        settings=new Settings(c.getBoolean("teams.enabled",true)&&c.getBoolean(root+"enabled",true),
            number(root+"money.per-extra-member",.02,0,1),number(root+"money.ten-member-multiplier",1.20,1,10),
            number(root+"key-all.solo-cycle-seconds",21600,60,31_536_000),number(root+"key-all.per-extra-member-speed",.10,0,10),
            (long)(number(root+"key-all.minimum-contribution-seconds",900,0,31_536_000)*1000),
            (long)(number(root+"key-all.membership-wait-seconds",1800,0,31_536_000)*1000),
            (long)(number(root+"key-all.personal-cooldown-seconds",10800,0,31_536_000)*1000),
            c.getString(root+"key-all.reward-description","1 Mythic Key per completion"),List.copyOf(commands),
            c.getBoolean(root+"money.selling.economyshopgui",true),c.getBoolean(root+"money.selling.axsellwands",true),c.getBoolean(root+"money.selling.essentials",true),
            tier(root+"money.required-tier",TeamRank.DIAMOND),tier(root+"key-all.required-tier",TeamRank.GOLD));
        if(previous!=null&&previous.cycleSeconds()!=settings.cycleSeconds()) {
            progress.replaceAll((id,state)->new TeamBenefitsStore.Progress(id,Math.min(1,state.progress()/previous.cycleSeconds())*settings.cycleSeconds(),state.cycle()));
            dirtyTeams.addAll(progress.keySet());
        }
    }

    private double number(String path,double fallback,double min,double max) {
        double value=plugin.getConfig().getDouble(path,fallback); return Double.isFinite(value)?Math.max(min,Math.min(max,value)):fallback;
    }
    private TeamRank tier(String path,TeamRank fallback) {
        String value=plugin.getConfig().getString(path,fallback.key());
        try{return TeamRank.valueOf(value.toUpperCase(Locale.ROOT));}
        catch(IllegalArgumentException invalid){throw new IllegalArgumentException("Invalid team tier at "+path+": "+value,invalid);}
    }
    record Settings(boolean enabled,double moneyStep,double moneyTen,double cycleSeconds,double speedStep,
                    long contributionMs,long waitMs,long cooldownMs,String reward,List<String> commands,boolean shopGui,boolean sellWands,boolean essentials,TeamRank moneyTier,TeamRank keyTier) {}

    public TeamRank moneyTier(){return settings.moneyTier();}
    public TeamRank keyTier(){return settings.keyTier();}
    public boolean moneyUnlocked(Team team){return team!=null&&team.rank().ordinal()>=settings.moneyTier().ordinal();}
    public boolean keyUnlocked(Team team){return team!=null&&team.rank().ordinal()>=settings.keyTier().ordinal();}

    public record View(boolean enabled,int online,double money,double speed,double percent,long remainingSeconds,String reward,boolean moneyConnected) {}
    public View view(Team team) {
        Settings s=settings; int count=onlineCounts.getOrDefault(team.id(),0);
        double speed=s.enabled()&&keyUnlocked(team)&&!s.commands().isEmpty()&&count>0?1+s.speedStep()*(Math.min(10,count)-1):0;
        double charged=progress.getOrDefault(team.id(),new TeamBenefitsStore.Progress(team.id(),0,0)).progress();
        return new View(s.enabled(),count,s.enabled()&&moneyUnlocked(team)?money(count,s):1,speed,Math.min(100,charged/s.cycleSeconds()*100),
            speed==0?-1:(long)Math.ceil(Math.max(0,s.cycleSeconds()-charged)/speed),s.reward(),sales.connected());
    }
    static double money(int online, Settings s) {
        if(online<=1)return 1;
        return online>=10?Math.max(1+9*s.moneyStep(),s.moneyTen()):1+(online-1)*s.moneyStep();
    }
    public double moneyMultiplier(UUID player) {
        Settings s=settings; UUID team=onlineTeams.get(player);
        return !s.enabled()||team==null||!moneyUnlocked(teams.byId(team))?1:money(onlineCounts.getOrDefault(team,0),s);
    }
    boolean sellingEnabled(String source) { return settings.enabled()&&switch(source){case "shop"->settings.shopGui();case "wand"->settings.sellWands();case "essentials"->settings.essentials();default->false;}; }
    public double moneyStep() { return settings.moneyStep(); }
    public int claimCount(UUID player) { return storedCounts.getOrDefault(player,0); }
    public long completed(Team team) { var state=progress.get(team.id());return state==null?0:state.cycle(); }
    public java.util.concurrent.CompletableFuture<Integer> claim(Player player) {
        UUID id=player.getUniqueId();
        if(!keyUnlocked(teams.byPlayer(id)))return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("Team Key All unlocks at "+keyTier().display()+"."));
        if(closed||!settings.enabled()||!claiming.add(id))return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("A claim is already in progress or benefits are paused."));
        var result=new java.util.concurrent.CompletableFuture<Integer>();
        TeamRank required=keyTier();
        database.submit(db->TeamBenefitsStore.requestClaim(db,id,required)).whenComplete((count,error)->main(()->{
            claiming.remove(id);
            if(error!=null){result.completeExceptionally(error);return;}
            storedCounts.remove(id);
            if(count>0){pendingPlayers.add(id);deliver();}
            result.complete(count);
        }));
        return result;
    }
    public void menuRefresh(Consumer<Player> refresh) { this.refresh=refresh; }
    public long contributionSeconds(UUID player) { var member=members.get(player); var state=member==null||member.team()==null?null:progress.get(member.team()); return state==null||state.cycle()!=member.cycle()?0:(long)member.contribution(); }
    public long eligibilityWaitSeconds(UUID player) {
        var member=members.get(player); if(member==null)return (settings.waitMs()+999)/1000;
        return Math.max(0,(member.joined()+settings.waitMs()-System.currentTimeMillis()+999)/1000);
    }
    public long rewardCooldownSeconds(UUID player) { var member=members.get(player); return member==null?0:Math.max(0,(member.rewarded()+settings.cooldownMs()-System.currentTimeMillis()+999)/1000); }
    public long requiredContributionSeconds() { return settings.contributionMs()/1000; }

    private void refreshOnline() {
        Map<UUID,Integer> counts=new HashMap<>(); Map<UUID,UUID> players=new HashMap<>();
        for(Player player:Bukkit.getOnlinePlayers()) {
            Team team=teams.byPlayer(player.getUniqueId());
            if(team!=null&&!teams.membershipChangePending(player.getUniqueId())) { counts.merge(team.id(),1,Integer::sum); players.put(player.getUniqueId(),team.id()); }
        }
        onlineCounts=Map.copyOf(counts); onlineTeams=Map.copyOf(players);
    }
    @EventHandler(priority=EventPriority.MONITOR) public void joined(PlayerJoinEvent event) { refreshOnline(); }
    @EventHandler(priority=EventPriority.MONITOR) public void quit(PlayerQuitEvent event) {
        Map<UUID,UUID> players=new HashMap<>(onlineTeams); UUID team=players.remove(event.getPlayer().getUniqueId()); onlineTeams=Map.copyOf(players);
        if(team!=null) { Map<UUID,Integer> counts=new HashMap<>(onlineCounts); counts.computeIfPresent(team,(id,count)->Math.max(0,count-1)); onlineCounts=Map.copyOf(counts); }
    }

    /** Called only after a committed membership edit, including leave/rejoin within one timer interval. */
    public void membershipChanged(UUID player) {
        if(closed)return;
        Team team=teams.byPlayer(player); UUID teamId=team==null?null:team.id(); long now=System.currentTimeMillis();
        var previous=members.get(player); var changed=new TeamBenefitsStore.Member(player,teamId,now,-1,0,previous==null?0:previous.rewarded());
        members.put(player,changed); dirtyMembers.add(player); refreshOnline();
        if(previous!=null&&previous.team()!=null&&teams.byId(previous.team())==null) { progress.remove(previous.team());dirtyTeams.remove(previous.team()); }
        if(teamId!=null) database.submit(db -> {
            try(var query=db.prepareStatement("SELECT joined_at FROM team_members WHERE player_uuid=? AND team_id=?")) {
                query.setString(1,player.toString());query.setString(2,teamId.toString());try(var rows=query.executeQuery()){return rows.next()?rows.getLong(1):now;}
            }
        }).whenComplete((joined,error)->main(()->{
            var current=members.get(player);
            if(error==null&&current!=null&&Objects.equals(current.team(),teamId)&&current.joined()==now) {
                members.put(player,new TeamBenefitsStore.Member(player,teamId,joined,current.cycle(),current.contribution(),current.rewarded())); dirtyMembers.add(player);
            }
        }));
    }

    void tick(long now,double elapsed) {
        if(closed)return; refreshOnline(); Settings s=settings;
        if(s.enabled()&&!s.commands().isEmpty()) {
            Map<UUID,List<Player>> groups=new HashMap<>();
            for(Player player:Bukkit.getOnlinePlayers()) { UUID team=onlineTeams.get(player.getUniqueId());if(team!=null)groups.computeIfAbsent(team,key->new ArrayList<>()).add(player); }
            for(var entry:groups.entrySet()) {
                if(!keyUnlocked(teams.byId(entry.getKey())))continue;
                UUID team=entry.getKey(); var old=progress.getOrDefault(team,new TeamBenefitsStore.Progress(team,0,0));
                double charge=old.progress()+elapsed*(1+s.speedStep()*(Math.min(10,entry.getValue().size())-1));
                List<Player> eligible=new ArrayList<>();
                for(Player player:entry.getValue()) {
                    UUID id=player.getUniqueId(); var member=members.get(id);
                    if(member==null||!team.equals(member.team())) { membershipChanged(id); member=members.get(id); }
                    double contribution=(member.cycle()==old.cycle()?member.contribution():0)+elapsed;
                    member=new TeamBenefitsStore.Member(id,team,member.joined(),old.cycle(),contribution,member.rewarded());
                    members.put(id,member);dirtyMembers.add(id);
                    if(now-member.joined()>=s.waitMs()&&contribution*1000>=s.contributionMs()&&(member.rewarded()==0||now-member.rewarded()>=s.cooldownMs()))eligible.add(player);
                }
                long cycle=old.cycle();
                if(charge>=s.cycleSeconds()) {
                    if(pending.size()+eligible.size()*s.commands().size()<=10000) {
                        charge-=s.cycleSeconds();cycle++;
                        UUID completion=UUID.randomUUID();
                        for(Player player:eligible) {
                            var member=members.get(player.getUniqueId());
                            members.put(member.player(),new TeamBenefitsStore.Member(member.player(),team,member.joined(),cycle,0,now));
                            for(String command:s.commands()) {
                                UUID id=UUID.randomUUID();
                                pending.put(id,new TeamBenefitsStore.Reward(id,player.getUniqueId(),player.getName(),command.replace("%uuid%",player.getUniqueId().toString()).replaceFirst("^/",""),now,completion));
                            }
                        }
                    } else charge=s.cycleSeconds();
                }
                progress.put(team,new TeamBenefitsStore.Progress(team,charge,cycle));dirtyTeams.add(team);
            }
        }
        if(!pending.isEmpty()||now-lastSave>=60000) { lastSave=now;flush(); }
        deliver();
        if(now-lastMaintenance>=86_400_000L) {
            lastMaintenance=now;
            database.submit(db->{TeamBenefitsStore.prune(db,now-604_800_000L);return null;});
        }
        for(Player player:Bukkit.getOnlinePlayers())refresh.accept(player);
    }

    private TeamBenefitsStore.Checkpoint checkpoint() {
        List<TeamBenefitsStore.Progress> changed=new ArrayList<>();
        for(UUID id:dirtyTeams)if(teams.byId(id)!=null&&progress.containsKey(id))changed.add(progress.get(id));
        List<TeamBenefitsStore.Member> changedMembers=dirtyMembers.stream().map(members::get).filter(Objects::nonNull).toList();
        dirtyTeams.clear(); dirtyMembers.clear();
        return new TeamBenefitsStore.Checkpoint(changed,changedMembers,List.copyOf(pending.values()));
    }
    void flush() {
        if(writing||closed||dirtyTeams.isEmpty()&&dirtyMembers.isEmpty()&&pending.isEmpty())return;
        writing=true;var snapshot=checkpoint();
        Set<UUID> recipients=snapshot.rewards().stream().map(TeamBenefitsStore.Reward::player).collect(java.util.stream.Collectors.toSet());
        database.submit(db->{TeamBenefitsStore.save(db,snapshot);return TeamBenefitsStore.storedCounts(db,recipients);}).whenComplete((counts,error)->main(()->{
            writing=false;
            if(error==null) { snapshot.rewards().forEach(reward->pending.remove(reward.id()));recipients.forEach(id->storedCounts.put(id,counts.getOrDefault(id,0))); }
            else { snapshot.progress().forEach(state->dirtyTeams.add(state.team()));snapshot.members().forEach(member->dirtyMembers.add(member.player())); }
        }));
    }
    private void deliver() {
        if(delivering||closed||!settings.enabled())return;
        // No reward query at all unless a player with a pending receipt is online.
        List<UUID> online=Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).filter(pendingPlayers::contains).toList();
        if(online.isEmpty())return;
        delivering=true;
        database.submit(db->TeamBenefitsStore.claim(db,online)).whenComplete((rewards,error)->main(()->{
            delivering=false;if(error!=null)return;
            if(rewards.size()<20)pendingPlayers.removeAll(online);
            for(var reward:rewards) {
                Player player=Bukkit.getPlayer(reward.player());String status;
                if(player==null||!player.isOnline())status="PENDING";
                else try { status=Bukkit.dispatchCommand(Bukkit.getConsoleSender(),reward.command().replace("%player%",player.getName()))?"DONE":"REVIEW"; }
                catch(RuntimeException failure){status="REVIEW";}
                if(status.equals("REVIEW"))plugin.getLogger().warning("Team reward requires review: "+reward.id());
                String result=status;database.submit(db->{TeamBenefitsStore.status(db,reward.id(),result);return null;});
                if(status.equals("PENDING"))pendingPlayers.add(reward.player());
            }
        }));
    }
    private void main(Runnable action) { if(!closed&&plugin.isEnabled()) { if(Bukkit.isPrimaryThread())action.run();else Bukkit.getScheduler().runTask(plugin,action); } }
    @Override public void close() {
        if(closed)return;closed=true;if(timer!=null)timer.cancel();sales.close();
        var snapshot=checkpoint(); database.submit(db->{TeamBenefitsStore.save(db,snapshot);return null;});
    }
}
