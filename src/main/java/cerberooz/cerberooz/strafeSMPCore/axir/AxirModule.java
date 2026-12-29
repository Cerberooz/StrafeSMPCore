package cerberooz.cerberooz.strafeSMPCore.axir;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.logging.Level;

/** Lifecycle and delivery coordinator. Every live-player mutation happens in one checked main-thread turn. */
public final class AxirModule implements Listener,AutoCloseable {
    final StrafeSMPCore plugin;final AxirConfig config;final AxirStore store;final AxirRenderer renderer;
    AxirBridge bridge;AxirDiscord discord;
    private BukkitTask timer;private volatile boolean closed;
    private boolean fetching,delivering,refresh=true;private List<AxirStore.Job> pending=List.of();private int cursor,ticks;
    private final NamespacedKey receipt;
    private Plugin pvpPlugin;private Object pvpManager;private Method pvpGetter;
    private final Map<Class<?>,Method> combatMethods=new HashMap<>();
    private final Set<UUID> checkingReceipts=new HashSet<>();
    private final Map<String,Long> nextAttempt=new HashMap<>();
    private final Map<String,String> uncertainWrites=new HashMap<>();
    public AxirModule(StrafeSMPCore plugin)throws Exception{
        this.plugin=plugin;config=AxirConfig.read(plugin.getDataFolder().toPath().resolve("axir-discord.yml"),plugin.getConfig().getBoolean("modules.axir-discord-interface.enabled",false));
        receipt=new NamespacedKey(plugin,"axir_refund_receipt");
        if(!config.enabled()){store=null;renderer=null;return;}
        store=new AxirStore(plugin.getDataFolder().toPath().resolve("axir/refunds.db"));renderer=new AxirRenderer(plugin.getDataFolder().toPath().resolve("axir/icons"),config.imageCacheBytes(),config.renderQueue());
        Bukkit.getPluginManager().registerEvents(this,plugin);
        timer=Bukkit.getScheduler().runTaskTimer(plugin,this::tick,10,10);
        finish(store.ready(),(v,e)->{if(e!=null){plugin.getLogger().log(Level.SEVERE,"AXIR journal unavailable; module stopped",e);close();}else Bukkit.getOnlinePlayers().forEach(this::checkReceipt);});
    }
    void main(Runnable action){if(closed||!plugin.isEnabled())return;if(Bukkit.isPrimaryThread())action.run();else try{Bukkit.getScheduler().runTask(plugin,()->{if(!closed)action.run();});}catch(IllegalStateException ignored){}}
    <T> void finish(CompletableFuture<T> future,BiConsumer<T,Throwable> callback){future.whenComplete((v,e)->main(()->callback.accept(v,e)));}
    boolean active(){return !closed&&bridge!=null&&bridge.available()&&discord!=null&&discord.connected();}
    void refresh(){refresh=true;}
    private void tick(){
        if(closed)return;ticks++;
        if(ticks%172800==1)finish(store.archive(config.retentionDays()),(v,e)->{if(e!=null)warn("AXIR audit retention failed",e);});
        Plugin ax=Bukkit.getPluginManager().getPlugin("AxInventoryRestore"),ds=Bukkit.getPluginManager().getPlugin("DiscordSRV");
        if(ax==null||!ax.isEnabled()||ds==null||!ds.isEnabled()){
            if(discord!=null){discord.close();discord=null;}if(bridge!=null){bridge.close();bridge=null;}return;
        }
        if(ticks%20==1){
            if(bridge==null)try{bridge=new AxirBridge(ax,config.maxBytes());}catch(Exception|LinkageError e){if(ticks%120==1)plugin.getLogger().warning("AXIR adapter unavailable: "+e.getMessage());}
            if(discord==null&&bridge!=null)try{discord=new AxirDiscord(this);}catch(Exception|LinkageError e){if(ticks%120==1)plugin.getLogger().warning("AXIR Discord unavailable: "+e.getMessage());}
        }
        if(discord!=null)discord.tick();
        if(!active())return;
        if(ticks%60==0)refresh=true;
        if(ticks%60==0&&!uncertainWrites.isEmpty())for(var entry:Map.copyOf(uncertainWrites).entrySet())finish(store.state(entry.getKey(),"REVIEW",entry.getValue()),(v,e)->{if(e==null)uncertainWrites.remove(entry.getKey());});
        if(refresh&&!fetching&&!delivering){fetching=true;refresh=false;finish(store.pending(config.maxPending()),(rows,e)->{fetching=false;if(e==null){pending=rows;Set<String> live=new HashSet<>();rows.forEach(j->live.add(j.id()));nextAttempt.keySet().retainAll(live);if(cursor>=pending.size())cursor=0;}else warn("AXIR pending refund query failed",e);});return;}
        if(fetching)return;
        if(delivering||pending.isEmpty())return;
        long now=System.currentTimeMillis();AxirStore.Job selected=null;for(int n=0;n<pending.size();n++){AxirStore.Job candidate=pending.get(cursor++%pending.size());if(nextAttempt.getOrDefault(candidate.id(),0L)<=now){selected=candidate;break;}}if(selected==null)return;
        AxirStore.Job job=selected;nextAttempt.put(job.id(),now+30000);
        Player player=Bukkit.getPlayer(job.player());
        if(player==null){waitFor(job,"Waiting for login.");return;}
        if(checkingReceipts.contains(job.player())){nextAttempt.remove(job.id());return;}
        if(!safe(player)){waitFor(job,"Waiting for combat/activity or inventory to close.");return;}
        delivering=true;
        AxirDiscord deliveryConnection=discord;
        finish(store.get(job.id()),(current,error)->{
            if(error!=null||current==null||!Set.of("QUEUED","WAITING").contains(current.state())){delivering=false;refresh=true;return;}
            if(!active()||discord!=deliveryConnection){delivering=false;refresh=true;return;}
            deliveryConnection.authorize(current.actor(),allowed->{
                if(!allowed){delivering=false;waitFor(current,"Waiting for staff authorization.");return;}
                prepare(current,player);
            });
        });
    }
    private void waitFor(AxirStore.Job job,String detail){if(job.state().equals("WAITING")&&job.detail().equals(detail))return;
        // Update local metadata now, avoiding repeated outbox writes while the async refresh runs.
        List<AxirStore.Job> rows=new ArrayList<>(pending);for(int i=0;i<rows.size();i++)if(rows.get(i).id().equals(job.id()))rows.set(i,new AxirStore.Job(job.id(),job.player(),job.name(),job.backup(),job.mode(),job.actor(),job.channel(),null,"WAITING",detail,job.created()));pending=List.copyOf(rows);
        finish(store.state(job.id(),"WAITING",detail),(v,e)->{if(e!=null)warn("AXIR could not persist waiting state",e);});
    }
    private void prepare(AxirStore.Job job,Player expected){
        if(Bukkit.getPlayer(job.player())!=expected||!safe(expected)){delivering=false;waitFor(job,"Waiting for a safe inventory state.");return;}
        try{
            ItemStack[] observed=AxirItems.copy(expected.getInventory().getContents());
            ItemStack[] current=AxirItems.playerSnapshot(observed);
            ItemStack[] payload=AxirItems.decode(job.payload(),config.maxBytes());
            ItemStack[] boxes=job.mode().equals("replace")?null:AxirItems.shulkers(payload);
            if(boxes!=null&&boxes.length>36)throw new IllegalArgumentException("Refund exceeds one inventory's capacity");
            ItemStack[] after=boxes==null?payload:AxirItems.merge(current,boxes);
            if(after==null){delivering=false;waitFor(job,"Not enough inventory space. Free storage slots to continue.");return;}
            byte[] beforeBytes=AxirItems.encode(current,config.maxBytes()),afterBytes=AxirItems.encode(after,config.maxBytes());
            finish(store.prepare(job.id(),beforeBytes,afterBytes),(claimed,error)->{
                if(error!=null||!Boolean.TRUE.equals(claimed)){delivering=false;refresh=true;if(error!=null){uncertainWrites.put(job.id(),"Safety journal claim failed before delivery. Inspect the request before retrying.");warn("AXIR safety snapshot failed; no inventory changed",error);}return;}
                if(!active()){finish(store.abort(job.id(),"Discord or AxIR disconnected before delivery."),(v,e)->{delivering=false;refresh=true;if(e!=null)uncertainWrites.put(job.id(),"Delivery was interrupted before mutation. Staff review required.");});return;}
                AxirDiscord connection=discord;
                connection.authorize(job.actor(),allowed->{
                    if(!allowed||!active()||discord!=connection||Bukkit.getPlayer(job.player())!=expected||!safe(expected)||!Arrays.equals(observed,AxirItems.copy(expected.getInventory().getContents()))){
                        finish(store.abort(job.id(),"Inventory or authorization changed; retrying safely."),(v,e)->{delivering=false;refresh=true;if(e!=null)uncertainWrites.put(job.id(),"Delivery was interrupted before mutation. Staff review required.");});return;
                    }
                    try{
                        expected.getInventory().setContents(AxirItems.scopedContents(observed,after));
                        expected.getPersistentDataContainer().set(receipt,PersistentDataType.STRING,job.id());
                        expected.updateInventory();
                        finish(store.state(job.id(),"DONE","Delivered."),(v,e)->{delivering=false;refresh=true;if(e!=null){uncertainWrites.put(job.id(),"Inventory was applied but delivery journal failed. Inspect inventory; do not replay.");warn("AXIR inventory applied but receipt journal failed; manual review required",e);}});
                    }catch(Exception e){finish(store.state(job.id(),"REVIEW","Inventory apply failed; inspect the safety copy before resolving."),(v,f)->{delivering=false;refresh=true;if(f!=null)uncertainWrites.put(job.id(),"Inventory apply failed. Inspect the safety copy before resolving.");});warn("AXIR inventory apply requires review",e);}
                });
            });
        }catch(Exception e){finish(store.state(job.id(),"REVIEW","Snapshot cannot be applied safely. Staff review required."),(v,f)->{delivering=false;refresh=true;});warn("AXIR refund snapshot rejected",e);}
    }
    private boolean safe(Player player){
        if(!player.isOnline()||player.isDead()||player.getGameMode()==GameMode.SPECTATOR||player.isInsideVehicle()||player.isSleeping())return false;
        if(player.getOpenInventory().getTopInventory().getType()!=org.bukkit.event.inventory.InventoryType.CRAFTING||!AxirItems.empty(player.getItemOnCursor()))return false;
        if(plugin.getBattles()!=null&&!plugin.getBattles().canRestoreInventory(player))return false;
        return !inCombat(player);
    }
    private boolean inCombat(Player player){
        Plugin current=Bukkit.getPluginManager().getPlugin("PvPManager");if(current==null)return false;if(!current.isEnabled())return true;
        try{
            if(pvpPlugin!=current||pvpManager==null){pvpPlugin=current;combatMethods.clear();Method manager;try{manager=current.getClass().getMethod("getPlayerManager");}catch(NoSuchMethodException e){manager=current.getClass().getMethod("getPlayerHandler");}pvpManager=manager.invoke(current);try{pvpGetter=pvpManager.getClass().getMethod("getUnchecked",Player.class);}catch(NoSuchMethodException e){pvpGetter=pvpManager.getClass().getMethod("get",Player.class);}}
            Object p=pvpGetter.invoke(pvpManager,player);if(p==null)return true;Method check=combatMethods.get(p.getClass());if(check==null){check=p.getClass().getMethod("isInCombat");combatMethods.put(p.getClass(),check);}return (boolean)check.invoke(p);
        }catch(Exception|LinkageError failure){return true;}
    }
    private void checkReceipt(Player player){
        UUID id=player.getUniqueId();if(!checkingReceipts.add(id))return;
        finish(store.latestCompleted(id),(job,error)->{
            if(error!=null){checkingReceipts.remove(id);warn("AXIR receipt check failed",error);return;}
            if(Bukkit.getPlayer(id)!=player){checkingReceipts.remove(id);return;}
            String persisted=player.getPersistentDataContainer().get(receipt,PersistentDataType.STRING);
            if(job!=null&&job.state().equals("DONE")&&!job.detail().equals("Resolved by staff")&&!job.id().equals(persisted)){
                finish(store.state(job.id(),"REVIEW","Playerdata delivery receipt is missing. Inspect inventory and safety copy; no automatic replay."),(v,e)->{checkingReceipts.remove(id);refresh=true;});
            }else checkingReceipts.remove(id);
        });
    }
    private void wake(UUID player){boolean found=false;for(var job:pending)if(job.player().equals(player)){nextAttempt.remove(job.id());found=true;}if(found)refresh=true;}
    @EventHandler(priority=EventPriority.MONITOR) public void join(PlayerJoinEvent e){refresh=true;wake(e.getPlayer().getUniqueId());checkReceipt(e.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void inventoryClosed(InventoryCloseEvent e){wake(e.getPlayer().getUniqueId());}
    void warn(String text,Throwable e){plugin.getLogger().log(Level.WARNING,text,e);}
    @Override public void close(){if(closed)return;closed=true;if(timer!=null)timer.cancel();HandlerList.unregisterAll(this);if(discord!=null)discord.close();if(bridge!=null)bridge.close();if(renderer!=null)renderer.close();if(store!=null)store.close();pending=List.of();}
}
