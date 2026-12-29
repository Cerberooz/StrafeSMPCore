package cerberooz.cerberooz.strafeSMPCore.rtpq;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import net.kyori.adventure.text.Component;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Independent particle-only voxel queues. Bukkit state is confined to the server thread. */
public final class RtpqModule implements Listener,CommandExecutor,TabCompleter,AutoCloseable {
    static final Material MARKER_MATERIAL=Material.LIME_CONCRETE;
    private final StrafeSMPCore plugin;
    private final Path file;
    private final NamespacedKey marker;
    final Map<String,RtpqZone> zones=new TreeMap<>();
    private final Map<String,LinkedHashSet<UUID>> queues=new HashMap<>();
    private final Map<String,Long> next=new HashMap<>();
    private final Map<UUID,String> membership=new HashMap<>();
    private final Map<UUID,Long> cooldown=new HashMap<>();
    private final Deque<String> dueZones=new ArrayDeque<>();
    private final Deque<RtpqZone.Point> markerWork=new ArrayDeque<>();
    private final Set<RtpqZone.Point> pendingMarkers=new HashSet<>();
    private final Map<RtpqZone.Point,Material> physicalMarkers=new HashMap<>();
    private final Map<String,Set<RtpqZone.Point>> physicalChunks=new HashMap<>();
    private boolean markersChanged;
    private long markerSaveAt;
    private final Map<UUID,Transfer> transfers=new HashMap<>();
    private record Transfer(Job job,Location destination) {}
    private final Map<String,List<String>> chunkIndex=new HashMap<>();
    private final ExecutorService io=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"Strafe-RTPQ-Config");t.setDaemon(true);return t;});
    private final java.util.concurrent.atomic.AtomicReference<String> pendingSave=new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean saveRunning=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile Map<String,Integer> publishedCounts=Map.of();
    private volatile Map<String,Long> publishedNext=Map.of();
    private volatile Map<UUID,String> publishedMembership=Map.of();
    private final RtpqMenus menus;
    private BukkitTask timer;
    private boolean closed,enabled;
    private int tick,scatterRadius=8;
    private Job job;
    private static final class Job {
        final String zone;final RtpqSearch search;final long expires=System.nanoTime()+90_000_000_000L;
        List<Location> landings;long effectStart;int sending;int inFlight;boolean releasing;
        java.util.function.Function<Location,Object> particleData;
        boolean effectFailed;
        Job(String zone,RtpqSearch search){this.zone=zone;this.search=search;}
    }
    public RtpqModule(StrafeSMPCore plugin)throws Exception {
        this.plugin=plugin;file=plugin.getDataFolder().toPath().resolve("rtpq.yml");marker=new NamespacedKey(plugin,"rtpq_marker");menus=new RtpqMenus(this);
        try{reload();Bukkit.getPluginManager().registerEvents(this,plugin);timer=Bukkit.getScheduler().runTaskTimer(plugin,this::pulse,1L,1L);}
        catch(Exception failure){close();throw failure;}
    }
    public void reload()throws Exception {
        io.submit(()->{}).get(5,TimeUnit.SECONDS);
        YamlConfiguration yaml=new YamlConfiguration();if(Files.exists(file))yaml.load(file.toFile());
        Map<String,RtpqZone> loaded=new TreeMap<>();var section=yaml.getConfigurationSection("zones");
        if(section!=null){if(section.getKeys(false).size()>128)throw new IllegalArgumentException("RTPQ supports at most 128 zones.");for(String id:section.getKeys(false)){RtpqZone zone=RtpqZone.read(id,section.getConfigurationSection(id));zone.effect().validateData();if(loaded.values().stream().anyMatch(zone::overlaps))throw new IllegalArgumentException("Overlapping RTPQ zone: "+id);loaded.put(id,zone);}}
        Map<RtpqZone.Point,Material> markers=new HashMap<>();
        for(String value:yaml.getStringList("physical-markers")){
            String[] parts=value.split(";",2);if(parts.length!=2)throw new IllegalArgumentException("Invalid RTPQ physical marker: "+value);
            var point=RtpqZone.Point.parse(parts[0]);Material type=Material.valueOf(parts[1]);
            if(type!=MARKER_MATERIAL)throw new IllegalArgumentException("Invalid RTPQ marker material: "+type);
            markers.put(point,type);
        }
        if(job!=null){job.search.close();job=null;}
        physicalMarkers.clear();physicalChunks.clear();markerWork.clear();pendingMarkers.clear();markersChanged=false;
        markers.forEach(this::trackMarker);
        for(var point:markers.keySet())queueMarker(point);
        zones.clear();zones.putAll(loaded);enabled=plugin.getConfig().getBoolean("modules.rtpq.enabled",true);scatterRadius=Math.max(2,Math.min(32,yaml.getInt("scatter-radius",8)));
        queues.clear();membership.clear();dueZones.clear();next.clear();for(var zone:zones.values())next.put(zone.id(),System.nanoTime()+zone.interval()*1_000_000_000L);reindex();publish();
    }
    StrafeSMPCore plugin(){return plugin;}int scatterRadius(){return scatterRadius;}
    static boolean admin(CommandSender sender){return sender.hasPermission("strafesmpcore.rtpq.admin")||sender.hasPermission("strafesmpcore.admin");}
    boolean available(Player player){return player.isOnline()&&!player.isDead()&&player.getGameMode()!=GameMode.SPECTATOR&&!player.isInsideVehicle()&&plugin.getBattles().canChangeMembership(player.getUniqueId())&&!plugin.getBattles().accountChangeBusy(player.getUniqueId())&&!plugin.combatRecoveryPending(player);}
    private void reindex(){chunkIndex.clear();for(var zone:zones.values())for(String chunk:zone.area().chunks())chunkIndex.computeIfAbsent(chunk,k->new ArrayList<>()).add(zone.id());}
    private static String markerChunk(RtpqZone.Point p){return p.world()+":"+(p.x()>>4)+":"+(p.z()>>4);}
    private void trackMarker(RtpqZone.Point p,Material type){physicalMarkers.put(p,type);physicalChunks.computeIfAbsent(markerChunk(p),k->new HashSet<>()).add(p);}
    private void untrackMarker(RtpqZone.Point p){physicalMarkers.remove(p);var chunk=physicalChunks.get(markerChunk(p));if(chunk!=null){chunk.remove(p);if(chunk.isEmpty())physicalChunks.remove(markerChunk(p));}}
    @EventHandler public void markerChunkLoaded(org.bukkit.event.world.ChunkLoadEvent event){
        String key=event.getWorld().getName()+":"+event.getChunk().getX()+":"+event.getChunk().getZ();
        for(var point:physicalChunks.getOrDefault(key,Set.of()))queueMarker(point);
    }
    boolean containsPlayer(RtpqZone zone,Location location){
        if(zone.contains(location))return true;
        if(location==null||location.getWorld()==null||!Objects.equals(zone.area().world(),location.getWorld().getName()))return false;
        var below=new RtpqZone.Point(location.getWorld().getName(),location.getBlockX(),(int)Math.floor(location.getY()-.0625),location.getBlockZ());
        return zone.area().contains(below)&&physicalMarkers.containsKey(below)&&location.getWorld().getBlockAt(below.x(),below.y(),below.z()).getType()==physicalMarkers.get(below);
    }
    RtpqZone.Point pointAtFeet(String id,Location location){
        if(!require(id).contains(location)&&containsPlayer(require(id),location))return new RtpqZone.Point(location.getWorld().getName(),location.getBlockX(),(int)Math.floor(location.getY()-.0625),location.getBlockZ());
        return RtpqZone.Point.at(location);
    }
    boolean inQueueArea(Location l,boolean column){for(String id:chunkIndex.getOrDefault(l.getWorld().getName()+":"+(l.getBlockX()>>4)+":"+(l.getBlockZ()>>4),List.of())){var zone=zones.get(id);if(zone!=null&&(column?zone.area().containsColumn(l.getBlockX(),l.getBlockZ()):containsPlayer(zone,l)))return true;}return false;}
    private void scan() {
        if(!enabled){membership.clear();queues.clear();publish();return;}
        Map<UUID,String> current=new HashMap<>();Map<String,LinkedHashSet<UUID>> found=new HashMap<>();long now=System.nanoTime();
        for(Player player:Bukkit.getOnlinePlayers()) {
            if(cooldown.getOrDefault(player.getUniqueId(),0L)>now||!available(player))continue;
            Location l=player.getLocation();
            for(String id:chunkIndex.getOrDefault(l.getWorld().getName()+":"+(l.getBlockX()>>4)+":"+(l.getBlockZ()>>4),List.of())) {
                var zone=zones.get(id);if(zone.ready()&&containsPlayer(zone,l)){current.put(player.getUniqueId(),id);found.computeIfAbsent(id,k->new LinkedHashSet<>()).add(player.getUniqueId());break;}
            }
        }
        membership.clear();membership.putAll(current);queues.clear();queues.putAll(found);cooldown.entrySet().removeIf(e->e.getValue()<=now);publish();
    }
    private void publish(){Map<String,Integer> counts=new HashMap<>();for(String id:zones.keySet())counts.put(id,queues.getOrDefault(id,new LinkedHashSet<>()).size());publishedCounts=Map.copyOf(counts);publishedNext=enabled?Map.copyOf(next):Map.of();publishedMembership=Map.copyOf(membership);}
    public String placeholder(UUID player,String key) {
        String id;
        if(key.equals("count")||key.equals("countdown")){id=player==null?null:publishedMembership.get(player);}
        else if(key.startsWith("count_")){id=key.substring(6);key="count";}
        else if(key.startsWith("countdown_")){id=key.substring(10);key="countdown";}else return null;
        if(id==null)return "0";
        if(key.equals("count"))return Integer.toString(publishedCounts.getOrDefault(id,0));
        long deadline=publishedNext.getOrDefault(id,0L);return Long.toString(deadline==0?0:Math.max(0,(deadline-System.nanoTime()+999_999_999L)/1_000_000_000L));
    }
    private void pulse() {
        if(closed)return;applyMarkers();if(!enabled)return;tick++;if(tick%10==0)scan();long now=System.nanoTime();
        for(var zone:zones.values()) {
            long due=next.getOrDefault(zone.id(),now+zone.interval()*1_000_000_000L);
            if(now>=due){long period=zone.interval()*1_000_000_000L;next.put(zone.id(),due+((now-due)/period+1)*period);if(zone.ready()&&!queues.getOrDefault(zone.id(),new LinkedHashSet<>()).isEmpty()&&!dueZones.contains(zone.id())&&(job==null||!job.zone.equals(zone.id())))dueZones.addLast(zone.id());}
        }
        if(tick%20==0)publish();
        if(job==null&&!dueZones.isEmpty()){String id=dueZones.removeFirst();RtpqZone zone=zones.get(id);if(zone!=null&&zone.ready())start(zone);}
        if(job!=null) {
            Job active=job;
            if(now>active.expires){tellQueued(active.zone,"No safe destination was available. You remain queued.");finish(active);return;}
            if(active.landings==null){if(!stillQueued(active).isEmpty())active.search.step();else finish(active);}
            else if(now-active.effectStart<zones.get(active.zone).effectSeconds()*1_000_000_000L) {if(tick%2==0)animate(active,(now-active.effectStart)/1_000_000_000d);}
            else send(active);
        }
        if(tick%20==0)menus.refresh();
    }
    private void start(RtpqZone zone){scan();List<UUID> players=List.copyOf(queues.getOrDefault(zone.id(),new LinkedHashSet<>()));if(players.isEmpty())return;
        RtpqSearch search=new RtpqSearch(this,zone,players,spots->{Job active=job;if(active==null||!active.zone.equals(zone.id()))return;if(spots.isEmpty()){tellQueued(zone.id(),"Could not find enough safe ground. You remain queued for the next cycle.");finish(active);}else{active.landings=spots;active.effectStart=System.nanoTime();}});job=new Job(zone.id(),search);
    }
    private List<Player> stillQueued(Job active){var zone=zones.get(active.zone);if(zone==null)return List.of();return active.search.players.stream().map(Bukkit::getPlayer).filter(Objects::nonNull).filter(p->available(p)&&containsPlayer(zone,p.getLocation())&&active.zone.equals(membership.get(p.getUniqueId()))).toList();}
    private void send(Job active) {
        if(active.inFlight>=4)return;
        int count=0;
        while(active.sending<active.search.players.size()&&count++<2&&active.inFlight<4) {
            int index=active.sending++;UUID id=active.search.players.get(index);Player player=Bukkit.getPlayer(id);var zone=zones.get(active.zone);
            if(player==null||zone==null||!available(player)||!containsPlayer(zone,player.getLocation())||!active.zone.equals(membership.get(id)))continue;
            Location landing=active.landings.get(index).clone();if(!active.search.valid(landing))continue;
            landing.setYaw(player.getLocation().getYaw());landing.setPitch(player.getLocation().getPitch());
            membership.remove(id);queues.getOrDefault(active.zone,new LinkedHashSet<>()).remove(id);cooldown.put(id,System.nanoTime()+5_000_000_000L);active.inFlight++;
            Transfer transfer=new Transfer(active,landing);transfers.put(id,transfer);
            try{player.teleportAsync(landing,PlayerTeleportEvent.TeleportCause.PLUGIN).whenComplete((ok,error)->main(()->{transfers.remove(id,transfer);active.inFlight--;if(error!=null||!Boolean.TRUE.equals(ok)){cooldown.remove(id);tell(player,"Teleport was cancelled. Enter or remain in the zone to queue again.");}else if(player.isOnline())player.spawnParticle(Particle.PORTAL,player.getLocation().add(0,1,0),24,.5,.8,.5,.05);if(job==active&&active.sending>=active.search.players.size()&&active.inFlight==0)finish(active);}));}
            catch(RuntimeException failure){transfers.remove(id,transfer);active.inFlight--;cooldown.remove(id);tell(player,"Teleport failed. You remain eligible for the next queue cycle.");}
        }
        publish();if(active.sending>=active.search.players.size()&&active.inFlight==0)finish(active);
    }
    private void finish(Job active){active.search.close();if(job==active)job=null;}
    private void tellQueued(String zone,String text){for(UUID id:queues.getOrDefault(zone,new LinkedHashSet<>())){Player p=Bukkit.getPlayer(id);if(p!=null)tell(p,text);}}
    private void animate(Job active,double time){
        var zone=zones.get(active.zone);if(zone==null||active.effectFailed||stillQueued(active).isEmpty())return;
        World world=Bukkit.getWorld(zone.area().world());if(world==null)return;
        var bounds=RtpqAnimation.Bounds.of(zone);var center=bounds.center();
        try {
            if(active.particleData==null){var target=displayPoint(world,zone.area().project(center.x(),center.y(),center.z()));active.particleData=zone.effect().prepare(new Location(world,target.x(),target.y(),target.z()));}
            // One zone-wide geometry, broadcast once; neither blocks nor players create extra swirls.
            for(var point:zone.effect().points(zone.area(),time)) {
                var visible=displayPoint(world,point);Location origin=new Location(world,visible.x(),visible.y(),visible.z());
                world.spawnParticle(zone.effect().particle(),origin,1,0,0,0,0,active.particleData.apply(origin));
            }
        } catch(RuntimeException failure) {
            active.effectFailed=true;
            plugin.getLogger().log(java.util.logging.Level.WARNING,"RTPQ animation failed for "+zone.id()+"; teleport will continue.",failure);
        }
    }
    private RtpqAnimation.Point displayPoint(World world,RtpqAnimation.Point point){
        var cell=new RtpqZone.Point(world.getName(),(int)Math.floor(point.x()),(int)Math.floor(point.y()),(int)Math.floor(point.z()));
        Material type=physicalMarkers.get(cell);if(type==null||world.getBlockAt(cell.x(),cell.y(),cell.z()).getType()!=type)return point;
        return new RtpqAnimation.Point(point.x(),point.y()+1,point.z());
    }
    private void queueMarker(RtpqZone.Point point){if(pendingMarkers.add(point))markerWork.addLast(point);}
    private RtpqZone markerZone(RtpqZone.Point point){
        for(String id:chunkIndex.getOrDefault(markerChunk(point),List.of())){var zone=zones.get(id);if(zone!=null&&zone.area().contains(point))return zone;}return null;
    }
    private boolean occupied(World world,RtpqZone.Point point,Map<World,List<org.bukkit.util.BoundingBox>> viewers){
        var cell=new org.bukkit.util.BoundingBox(point.x(),point.y(),point.z(),point.x()+1d,point.y()+1d,point.z()+1d);
        return viewers.computeIfAbsent(world,w->w.getPlayers().stream().filter(p->p.getGameMode()!=GameMode.SPECTATOR).map(Player::getBoundingBox).toList()).stream().anyMatch(box->box.overlaps(cell));
    }
    private void applyMarkers(){
        if(markerWork.isEmpty()&&!markersChanged)return;
        Map<World,List<org.bukkit.util.BoundingBox>> viewers=new IdentityHashMap<>();
        int budget=Math.min(128,markerWork.size());
        for(int i=0;i<budget;i++){
            var point=markerWork.removeFirst();pendingMarkers.remove(point);World world=Bukkit.getWorld(point.world());
            if(world==null||!world.isChunkLoaded(point.x()>>4,point.z()>>4))continue;
            var block=world.getBlockAt(point.x(),point.y(),point.z());Material owned=physicalMarkers.get(point);var zone=markerZone(point);
            if(zone==null){
                if(block.getType()==Material.STRUCTURE_VOID||(owned!=null&&block.getType()==owned))block.setType(Material.AIR,false);
                if(owned!=null){untrackMarker(point);markersChanged=true;}
            }else if(owned!=null){
                if(!zone.markersVisible()){
                    if(block.getType()==owned||block.getType()==Material.STRUCTURE_VOID)block.setType(Material.AIR,false);
                }else if(block.getType()==Material.AIR||block.getType()==Material.STRUCTURE_VOID){
                    // Avoid placing a solid block through anyone who is currently inside the hidden zone.
                    if(occupied(world,point,viewers))queueMarker(point);else block.setType(owned,false);
                }
            }
        }
        if(markersChanged&&(markerWork.isEmpty()||System.nanoTime()>=markerSaveAt)){markersChanged=false;markerSaveAt=System.nanoTime()+1_000_000_000L;save();}
    }
    void markerVisibility(String id,boolean visible){
        var zone=require(id);zones.put(id,zone.visibility(visible));save();
        for(var point:physicalMarkers.keySet())if(zone.area().contains(point))queueMarker(point);
    }
    void removeBlock(String id,RtpqZone.Point point){update(require(id).remove(point));queueMarker(point);}
    void clearArea(String id){var z=require(id);update(z.selection(RtpqArea.empty()));queueZoneMarkers(z);}
    private void queueZoneMarkers(RtpqZone zone){zone.area().blocks().forEach(this::queueMarker);for(var point:physicalMarkers.keySet())if(zone.area().contains(point))queueMarker(point);}
    void update(RtpqZone zone){zone.effect().validateData();if(closed)throw new IllegalStateException("RTPQ is stopping.");if(zones.size()>=128&&!zones.containsKey(zone.id()))throw new IllegalArgumentException("Maximum of 128 zones.");for(var other:zones.values())if(!other.id().equals(zone.id())&&zone.overlaps(other))throw new IllegalArgumentException("Queue area overlaps "+other.id());if(job!=null&&job.zone.equals(zone.id()))finish(job);dueZones.remove(zone.id());zones.put(zone.id(),zone);next.put(zone.id(),System.nanoTime()+zone.interval()*1_000_000_000L);reindex();scan();save();}
    void delete(String id){var removedZone=zones.get(id);if(removedZone!=null)queueZoneMarkers(removedZone);if(job!=null&&job.zone.equals(id))finish(job);dueZones.remove(id);zones.remove(id);queues.remove(id);next.remove(id);reindex();scan();save();}
    private void save(){YamlConfiguration yaml=new YamlConfiguration();yaml.set("scatter-radius",scatterRadius);yaml.set("physical-markers",physicalMarkers.entrySet().stream().map(e->e.getKey().encode()+";"+e.getValue().name()).sorted().toList());for(var zone:zones.values())zone.write(yaml.createSection("zones."+zone.id()));pendingSave.set(yaml.saveToString());if(saveRunning.compareAndSet(false,true))io.execute(this::writeSaves);}
    private void writeSaves(){try{String text;while((text=pendingSave.getAndSet(null))!=null){Files.createDirectories(file.getParent());Path temp=Files.createTempFile(file.getParent(),"rtpq-",".tmp");try{Files.writeString(temp,text);Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(temp);}}}catch(Exception error){plugin.getLogger().log(java.util.logging.Level.SEVERE,"Could not save RTPQ configuration",error);}finally{saveRunning.set(false);if(pendingSave.get()!=null&&saveRunning.compareAndSet(false,true))io.execute(this::writeSaves);}}
    void blocks(Player player,RtpqZone zone){
        ItemStack item=new ItemStack(MARKER_MATERIAL,64);var meta=item.getItemMeta();
        meta.displayName(Component.text("RTPQ "+zone.id()+" · Zone Block"));
        meta.lore(List.of(Component.text("Solid, visible zone markers."),Component.text("Stand on a marker to join the queue."),Component.text("Break a marker as admin to remove it.")));
        meta.getPersistentDataContainer().set(marker,PersistentDataType.STRING,zone.id());item.setItemMeta(meta);
        if(!player.getInventory().addItem(item).isEmpty())tell(player,"Make an inventory slot available, then get the zone blocks again.");
    }
    private void validateArea(RtpqZone candidate){for(var other:zones.values())if(!other.id().equals(candidate.id())&&candidate.overlaps(other))throw new IllegalArgumentException("Queue area overlaps "+other.id());}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void placing(BlockPlaceEvent event){
        var meta=event.getItemInHand().getItemMeta();if(meta==null)return;
        String value=meta.getPersistentDataContainer().get(marker,PersistentDataType.STRING);
        if(value==null){if((event.getBlockReplacedState().getType()==Material.STRUCTURE_VOID||physicalMarkers.containsKey(RtpqZone.Point.at(event.getBlockPlaced().getLocation())))&&zones.values().stream().anyMatch(z->z.area().contains(RtpqZone.Point.at(event.getBlockPlaced().getLocation())))){event.setCancelled(true);tell(event.getPlayer(),"Remove that RTPQ marker before replacing it with another block.");}return;}
        try{
            if(!admin(event.getPlayer()))throw new IllegalArgumentException("RTPQ admin permission required.");
            String id=value.split(":")[0];var point=RtpqZone.Point.at(event.getBlockPlaced().getLocation());
            validateArea(require(id).add(point));Material placedType=event.getBlockPlaced().getType();
            Bukkit.getScheduler().runTask(plugin,()->{
                if(closed||event.isCancelled()||!admin(event.getPlayer()))return;
                try{
                    var live=require(id);var nextZone=live.add(point);validateArea(nextZone);
                    // Preserve the exact selection; old tagged items also place a visible solid marker.
                    if(event.getBlockPlaced().getType()!=placedType)throw new IllegalArgumentException("The placed marker changed before it could be registered.");
                    Material previous=physicalMarkers.get(point);trackMarker(point,MARKER_MATERIAL);
                    try{update(nextZone);}catch(RuntimeException failure){if(previous==null)untrackMarker(point);else trackMarker(point,previous);throw failure;}
                    event.getBlockPlaced().setType(MARKER_MATERIAL,false);if(!nextZone.markersVisible())queueMarker(point);
                    tell(event.getPlayer(),"Added zone block · "+nextZone.area().count()+" block(s).");
                }catch(RuntimeException failure){tell(event.getPlayer(),failure.getMessage());}
            });
        }catch(RuntimeException error){event.setCancelled(true);tell(event.getPlayer(),error.getMessage());}
    }
    private RtpqZone markerAt(org.bukkit.block.Block block){
        var point=RtpqZone.Point.at(block.getLocation());
        for(var z:zones.values())if(((block.getType()==Material.STRUCTURE_VOID||block.getType()==physicalMarkers.get(point))&&z.area().contains(point))||z.area().legacyCorner(point))return z;
        return null;
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breaking(BlockBreakEvent event){
        var z=markerAt(event.getBlock());if(z==null)return;
        if(!admin(event.getPlayer())){event.setCancelled(true);tell(event.getPlayer(),"Only an RTPQ admin can remove zone blocks.");return;}
        var point=RtpqZone.Point.at(event.getBlock().getLocation());
        Bukkit.getScheduler().runTask(plugin,()->{if(!closed&&!event.isCancelled()&&zones.containsKey(z.id()))try{var live=require(z.id()).remove(point);update(live);queueMarker(point);tell(event.getPlayer(),"Removed zone block · "+live.area().count()+" block(s).");}catch(RuntimeException failure){tell(event.getPlayer(),failure.getMessage());}});
    }
    @EventHandler(ignoreCancelled=true) public void explode(EntityExplodeEvent e){e.blockList().removeIf(b->markerAt(b)!=null);}
    @EventHandler(ignoreCancelled=true) public void explode(BlockExplodeEvent e){e.blockList().removeIf(b->markerAt(b)!=null);}
    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonExtendEvent e){if(e.getBlocks().stream().anyMatch(b->markerAt(b)!=null||markerAt(b.getRelative(e.getDirection()))!=null))e.setCancelled(true);}
    @EventHandler(ignoreCancelled=true) public void piston(BlockPistonRetractEvent e){if(e.getBlocks().stream().anyMatch(b->markerAt(b)!=null||markerAt(b.getRelative(e.getDirection()))!=null))e.setCancelled(true);}
    @EventHandler public void quit(PlayerQuitEvent e){remove(e.getPlayer());cooldown.remove(e.getPlayer().getUniqueId());}
    @EventHandler public void died(PlayerDeathEvent e){remove(e.getEntity());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void teleport(PlayerTeleportEvent e){remove(e.getPlayer());}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void validateTransfer(PlayerTeleportEvent e){Transfer transfer=transfers.get(e.getPlayer().getUniqueId());if(transfer==null||e.getTo()==null||e.getTo().getWorld()!=transfer.destination().getWorld()||e.getTo().distanceSquared(transfer.destination())>.01)return;RtpqZone zone=zones.get(transfer.job().zone);if(job!=transfer.job()||zone==null||!containsPlayer(zone,e.getFrom())||!available(e.getPlayer())||!transfer.job().search.valid(e.getTo()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void leftZone(PlayerMoveEvent e){String id=membership.get(e.getPlayer().getUniqueId());if(id!=null&&(e.getTo()==null||!containsPlayer(zones.get(id),e.getTo())))remove(e.getPlayer());}
    private void remove(Player player){String id=membership.remove(player.getUniqueId());if(id!=null)queues.getOrDefault(id,new LinkedHashSet<>()).remove(player.getUniqueId());publish();}
    void main(Runnable action){if(!closed&&plugin.isEnabled()){if(Bukkit.isPrimaryThread())action.run();else Bukkit.getScheduler().runTask(plugin,action);}}
    static void tell(CommandSender player,String text){player.sendMessage(Component.text("[RTPQ] "+text));}
    RtpqZone require(String id){RtpqZone zone=zones.get(id.toLowerCase(Locale.ROOT));if(zone==null)throw new IllegalArgumentException("Unknown RTPQ zone: "+id);return zone;}
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] original){String[] args=original.length>0&&original[0].equalsIgnoreCase("rtpq")?Arrays.copyOfRange(original,1,original.length):original;if(!admin(sender)){tell(sender,"You do not have RTPQ admin permission.");return true;}try{if(args.length==0){if(sender instanceof Player p)menus.list(p,0);else help(sender);return true;}String action=args[0].toLowerCase(Locale.ROOT);if(action.equals("reload")){reload();tell(sender,"RTPQ reloaded.");return true;}if(action.equals("help")){help(sender);return true;}if(args.length<2)throw new IllegalArgumentException("Specify a zone ID.");String id=args[1].toLowerCase(Locale.ROOT);if(action.equals("create")){if(zones.containsKey(id))throw new IllegalArgumentException("Zone already exists.");update(RtpqZone.fresh(id));if(sender instanceof Player p)menus.zone(p,id);return true;}RtpqZone zone=require(id);
        switch(action){case "edit"->{if(sender instanceof Player p)menus.zone(p,id);}case "blocks"->{if(sender instanceof Player p)blocks(p,zone);}case "add","remove"->{
            if(!(sender instanceof Player p))throw new IllegalArgumentException("This action needs a player to specify the zone world.");
            if(args.length!=2&&args.length!=5)throw new IllegalArgumentException("/rtpq "+action+" <id> [x y z]");
            var point=args.length==2?(action.equals("remove")?pointAtFeet(id,p.getLocation()):RtpqZone.Point.at(p.getLocation())):new RtpqZone.Point(p.getWorld().getName(),Integer.parseInt(args[2]),Integer.parseInt(args[3]),Integer.parseInt(args[4]));
            if(action.equals("add"))update(zone.add(point));else removeBlock(id,point);
        }case "markers"->{
            if(args.length>3)throw new IllegalArgumentException("/rtpq markers <zone> show|hide|toggle");
            String mode=args.length==2?"toggle":args[2].toLowerCase(Locale.ROOT);
            boolean visible=switch(mode){case "show"->true;case "hide"->false;case "toggle"->!zone.markersVisible();default->throw new IllegalArgumentException("Use show, hide or toggle.");};
            markerVisibility(id,visible);
        }case "clear"->{if(args.length!=3||!args[2].equalsIgnoreCase("confirm"))throw new IllegalArgumentException("Use /rtpq clear "+id+" confirm to clear only the zone shape.");clearArea(id);}case "delete"->{if(args.length!=3||!args[2].equalsIgnoreCase("confirm"))throw new IllegalArgumentException("Use /rtpq delete "+id+" confirm");delete(id);}case "enabled"->{if(args.length!=3||!Set.of("on","off").contains(args[2]))throw new IllegalArgumentException("Use on or off.");update(zone.settings(args[2].equals("on"),zone.interval(),zone.effectSeconds(),zone.effect()));}case "interval"->{if(args.length!=3)throw new IllegalArgumentException("Use /rtpq interval <id> <seconds>");update(zone.settings(zone.enabled(),Integer.parseInt(args[2]),zone.effectSeconds(),zone.effect()));}case "effect"->{
            if(args.length<3||args.length>4)throw new IllegalArgumentException("/rtpq effect <id> <shape> [seconds]");
            String name=args[2].toUpperCase(Locale.ROOT);
            RtpqAnimation effect=name.contains("_")?RtpqAnimation.legacy(name):zone.effect().shape(RtpqAnimation.Shape.valueOf(name));
            update(zone.settings(zone.enabled(),zone.interval(),args.length>3?Integer.parseInt(args[3]):zone.effectSeconds(),effect));
        }case "particle"->{
            if(args.length!=3)throw new IllegalArgumentException("/rtpq particle <id> <particle>");
            update(zone.settings(zone.enabled(),zone.interval(),zone.effectSeconds(),zone.effect().particle(RtpqAnimation.parseParticle(args[2]))));
        }case "particledata"->{
            if(args.length!=4)throw new IllegalArgumentException("/rtpq particledata <id> color|end-color|size|block|item|power|duration|delay <value>");
            update(zone.settings(zone.enabled(),zone.interval(),zone.effectSeconds(),zone.effect().data(args[2].toLowerCase(Locale.ROOT),args[3])));
        }case "destination"->destination(zone,args);default->help(sender);}tell(sender,"RTPQ zone "+id+" updated.");
    }catch(Exception error){tell(sender,error.getMessage()==null?"Invalid RTPQ setting.":error.getMessage());}return true;}
    private void destination(RtpqZone zone,String[] a){if(a.length<4)throw new IllegalArgumentException("/rtpq destination <id> add|remove|bounds|regions|exclude <world> [value]");String action=a[2],world=a[3];List<RtpqZone.Target> list=new ArrayList<>(zone.targets());int index=-1;for(int i=0;i<list.size();i++)if(list.get(i).world().equals(world))index=i;
        if(action.equals("add")){if(a.length!=4&&a.length!=8)throw new IllegalArgumentException("Use world alone or world minX maxX minZ maxZ.");if(index>=0)throw new IllegalArgumentException("World already added.");int[] bounds=a.length==8?new int[]{Integer.parseInt(a[4]),Integer.parseInt(a[5]),Integer.parseInt(a[6]),Integer.parseInt(a[7])}:new int[]{-5000,5000,-5000,5000};list.add(new RtpqZone.Target(world,bounds[0],bounds[1],bounds[2],bounds[3],List.of(),List.of()));}
        else{if(index<0)throw new IllegalArgumentException("Destination world not configured.");var t=list.get(index);switch(action){case "remove"->list.remove(index);case "bounds"->{if(a.length!=8)throw new IllegalArgumentException("Bounds: minX maxX minZ maxZ");list.set(index,new RtpqZone.Target(world,Integer.parseInt(a[4]),Integer.parseInt(a[5]),Integer.parseInt(a[6]),Integer.parseInt(a[7]),t.regions(),t.excluded()));}case "regions","exclude"->{List<String> names=a.length==4?List.of():names(String.join(" ",Arrays.copyOfRange(a,4,a.length)));list.set(index,new RtpqZone.Target(world,t.minX(),t.maxX(),t.minZ(),t.maxZ(),action.equals("regions")?names:t.regions(),action.equals("exclude")?names:t.excluded()));}default->throw new IllegalArgumentException("Unknown destination option.");}}update(zone.targets(list));}
    static List<String> names(String value){return value.equalsIgnoreCase("none")?List.of():Arrays.stream(value.split("[,\\s]+" )).filter(s->!s.isBlank()).toList();}
    private void help(CommandSender sender){tell(sender,"/rtpq [create|edit|blocks|add|remove|clear|markers|interval|enabled|effect|particle|particledata|destination|delete] <zone>; /rtpq reload");tell(sender,"Shape: place /rtpq blocks <zone>; /rtpq add|remove <zone> [x y z]; /rtpq clear <zone> confirm");tell(sender,"Visibility: /rtpq markers <zone> show|hide|toggle");tell(sender,"Animation: /rtpq effect <zone> <shape> [seconds]; /rtpq particle <zone> <particle>; /rtpq particledata <zone> <option> <value>");tell(sender,"Destination: /rtpq destination <zone> add <world> [minX maxX minZ maxZ]");tell(sender,"Destination: /rtpq destination <zone> bounds|regions|exclude|remove <world> [values]; use none to clear a region list.");}
    @Override public List<String> onTabComplete(CommandSender sender,Command command,String alias,String[] original){
        if(!admin(sender))return List.of();
        String[] a=original.length>0&&original[0].equalsIgnoreCase("rtpq")?Arrays.copyOfRange(original,1,original.length):original;
        if(a.length==0)return List.of();String action=a[0].toLowerCase(Locale.ROOT);Collection<String> choices=List.of();
        if(a.length==1)choices=List.of("create","edit","blocks","add","remove","clear","markers","interval","enabled","effect","particle","particledata","destination","delete","reload","help");
        else if(a.length==2)choices=zones.keySet();
        else if(a.length==3)choices=switch(action){
            case "effect"->java.util.stream.Stream.concat(Arrays.stream(RtpqAnimation.Shape.values()).map(Enum::name),java.util.stream.Stream.of("CHERRY_SWIRL","SOUL_HELIX","END_SPIRAL","FLAME_VORTEX","ENCHANT_RINGS","PORTAL_STORM")).toList();
            case "particle"->Arrays.stream(Particle.values()).map(Enum::name).toList();
            case "particledata"->List.of("color","end-color","size","block","item","power","duration","delay");
            case "destination"->List.of("add","remove","bounds","regions","exclude");
            case "markers"->List.of("show","hide","toggle");case "enabled"->List.of("on","off");case "delete","clear"->List.of("confirm");default->List.of();
        };
        else if(a.length==4&&action.equals("destination"))choices=Bukkit.getWorlds().stream().map(World::getName).toList();
        final String prefix=a[a.length-1].toLowerCase(Locale.ROOT);
        return choices.stream().filter(s->s.toLowerCase(Locale.ROOT).startsWith(prefix)).sorted().toList();
    }
    @Override public void close(){closed=true;if(timer!=null)timer.cancel();if(job!=null)job.search.close();menus.close();io.shutdown();try{io.awaitTermination(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}publishedCounts=Map.of();publishedNext=Map.of();publishedMembership=Map.of();HandlerList.unregisterAll(this);}
}
