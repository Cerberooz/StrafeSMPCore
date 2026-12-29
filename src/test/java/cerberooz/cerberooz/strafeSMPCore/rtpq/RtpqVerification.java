package cerberooz.cerberooz.strafeSMPCore.rtpq;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.managers.RegionManager;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.mockito.MockedStatic;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public final class RtpqVerification {
    private static int checks;
    public static void main(String[] args)throws Exception{geometry();irregularGeometry();regions();queueAndTravel();System.out.println("RTPQ verification passed: "+checks+" assertions");}
    private static void check(boolean value,String text){if(!value)throw new AssertionError(text);checks++;}
    private static RtpqZone legacyZone(){return RtpqZone.fresh("lobby").corner(1,new RtpqZone.Point("lobby",0,64,0)).corner(2,new RtpqZone.Point("lobby",4,68,4)).targets(List.of(new RtpqZone.Target("survival",10,14,10,14,List.of(),List.of())));}
    private static RtpqZone zone(){var c=new YamlConfiguration();List<String> blocks=new ArrayList<>();for(int x=0;x<5;x++)for(int z=0;z<5;z++)if(x==2||z==2)for(int y=64;y<69;y++)blocks.add("lobby,"+x+","+y+","+z);c.set("blocks",blocks);return legacyZone().selection(RtpqArea.read(c));}
    private static void geometry() {
        RtpqZone zone=legacyZone();check(zone.ready(),"Existing cuboid is still ready");check(zone.contains(0,64,0)&&zone.contains(4.99,68.99,4.99),"Legacy bounds retain full corner blocks");
        check(!zone.contains(5,64,0)&&!zone.contains(0,63.99,0)&&!zone.contains(0,69,0),"All axes are checked");
        check(zone.overlaps(legacyZone()),"Overlaps detected");check(!zone.overlaps(RtpqZone.fresh("other").corner(1,new RtpqZone.Point("lobby",5,64,0)).corner(2,new RtpqZone.Point("lobby",7,68,4))),"Adjacent areas do not overlap");
        YamlConfiguration yaml=new YamlConfiguration();zone.write(yaml.createSection("zone"));check(RtpqZone.read("lobby",yaml.getConfigurationSection("zone")).equals(zone),"Configuration round-trips all lists, bounds and animation");
        var bounds=RtpqAnimation.Bounds.of(zone);
        for(var shape:RtpqAnimation.Shape.values()) {
            var animation=RtpqAnimation.defaults().shape(shape);var points=animation.points(bounds,1.25);
            check(points.size()>=32&&points.size()<=96,"Bounded geometry for "+shape);
            check(points.stream().allMatch(p->zone.contains(p.x(),p.y(),p.z())),"All points stay within zone for "+shape);
            check(points.stream().mapToDouble(RtpqAnimation.Point::x).max().orElseThrow()-points.stream().mapToDouble(RtpqAnimation.Point::x).min().orElseThrow()>2,"Geometry spans the zone for "+shape);
            check(!points.equals(animation.points(bounds,1.5)),"Whole animation advances with shared phase for "+shape);
            var tiny=new RtpqAnimation.Bounds(-1,0,-64,-63,0,1);var huge=new RtpqAnimation.Bounds(0,128,-64,64,0,128);
            check(animation.points(huge,1).size()==96&&animation.points(tiny,1).size()==32,"Density remains bounded at extreme sizes for "+shape);
        }
        for(var particle:Particle.values()) {
            var configured=RtpqAnimation.defaults().shape(RtpqAnimation.Shape.SPIRAL).particle(particle).data("color","123ABC").data("end-color","ABC123").data("size","2.5");
            var c=new YamlConfiguration();configured.write(c);
            check(RtpqAnimation.read(c).equals(configured),"Independent particle and data round-trip: "+particle);
        }
        var old=new YamlConfiguration();old.set("effect","SOUL_HELIX");
        check(RtpqZone.read("old",old).effect().shape()==RtpqAnimation.Shape.HELIX&&RtpqZone.read("old",old).effect().particle()==Particle.SOUL,"Existing presets keep their appearance");
        for(String[] bad:List.of(new String[]{"wrong","1"},new String[]{"color","GGGGGG"},new String[]{"size","NaN"},new String[]{"power","-1"},new String[]{"duration","201"},new String[]{"delay","-1"},new String[]{"item","AIR"})) {
            try{RtpqAnimation.defaults().data(bad[0],bad[1]);throw new AssertionError("Invalid data accepted: "+bad[0]);}catch(IllegalArgumentException expected){checks++;}
        }
        try{zone.corner(2,new RtpqZone.Point("other",0,0,0));throw new AssertionError("Cross-world corners accepted");}catch(IllegalArgumentException expected){checks++;}
        try{zone.corner(2,new RtpqZone.Point("lobby",1000,65,0));throw new AssertionError("Oversized zone accepted");}catch(IllegalArgumentException expected){checks++;}
        try{new RtpqZone.Target("world",10,-10,0,1,List.of(),List.of());throw new AssertionError("Reversed bounds accepted");}catch(IllegalArgumentException expected){checks++;}
        check(RtpqModule.names("spawn, shop warzone").equals(List.of("spawn","shop","warzone"))&&RtpqModule.names("none").isEmpty(),"GUI and commands support region lists and clearing");
    }
    private static void irregularGeometry(){
        var z=zone();check(z.area().count()==45&&z.ready(),"Explicit marker selection has the correct volume");
        check(z.contains(2.1,65,2.1)&&z.contains(4.99,68.99,2.9)&&!z.contains(4,65,4),"Irregular arms are included and bounding-box gaps stay outside");
        var p=new RtpqZone.Point("lobby",2,65,2);var hole=z.remove(p);
        check(!hole.contains(2.5,65.5,2.5)&&hole.contains(2.5,66.5,2.5)&&hole.area().count()==44,"Removing one marker leaves other heights unchanged");
        check(hole.add(p).equals(z)&&z.add(p).equals(z),"Adding a marker is idempotent and restores a removed cell");
        var isolated=RtpqZone.fresh("island").add(new RtpqZone.Point("lobby",0,64,0)).add(new RtpqZone.Point("lobby",0,66,0));
        check(!isolated.contains(.5,65.5,.5)&&isolated.contains(.5,66.5,.5),"Stacked markers do not fill the gap between them");
        var gap=RtpqZone.fresh("gap").add(new RtpqZone.Point("lobby",4,65,4));
        check(!z.overlaps(gap)&&!gap.overlaps(z)&&z.overlaps(RtpqZone.fresh("touch").add(p)),"Overlap checks compare actual cells rather than enclosing boxes");
        var negative=RtpqZone.fresh("negative").add(new RtpqZone.Point("lobby",-1,-64,-1));
        check(negative.contains(-.01,-63.01,-.01)&&!negative.contains(0,-64,0),"Negative coordinates use floor-based block membership");
        check(z.area().containsColumn(2,4)&&!z.area().containsColumn(4,4),"RTP self-exclusion follows exact marked columns");
        for(var shape:RtpqAnimation.Shape.values())for(int t=0;t<10;t++){
            var points=RtpqAnimation.defaults().shape(shape).points(z.area(),t*.17);
            check(!points.isEmpty()&&points.size()<=96&&points.stream().allMatch(q->z.contains(q.x(),q.y(),q.z())),"Shared "+shape+" stays in actual marked spaces at phase "+t);
        }
        var yaml=new YamlConfiguration();z.write(yaml);
        check(!yaml.contains("corner-1")&&yaml.getStringList("blocks").size()==45&&RtpqZone.read("lobby",yaml).equals(z),"New shapes persist as independent blocks without inferred corners");
        var legacy=legacyZone().remove(p);legacy.write(yaml);
        check(RtpqZone.read("lobby",yaml).equals(legacy)&&legacy.area().count()==124,"Legacy zones support holes and round-trip without expanding into a block list");
        var one=RtpqZone.fresh("one").corner(1,p).corner(2,p).remove(p);
        check(one.area().isEmpty()&&!one.ready()&&!one.overlaps(z)&&one.area().project(2,65,2)==null,"Completely removed legacy selections become empty");
        check(!legacy.overlaps(RtpqZone.fresh("hole").corner(1,p).corner(2,p)),"Overlapping legacy bounds respect removed cells");
        var huge=RtpqZone.fresh("huge").corner(1,new RtpqZone.Point("lobby",0,0,0)).corner(2,new RtpqZone.Point("lobby",127,127,127));huge.write(yaml);
        check(huge.area().count()==2097152&&yaml.getStringList("blocks").isEmpty(),"Large legacy zones stay compact and migrate without marker limits");
        for(var test:List.<Runnable>of(()->z.add(new RtpqZone.Point("other",2,65,2)),()->legacyZone().add(new RtpqZone.Point("other",2,65,2)),()->z.add(new RtpqZone.Point("lobby",128,65,0)))){
            try{test.run();throw new AssertionError("Invalid marked geometry accepted");}catch(IllegalArgumentException expected){checks++;}
        }
        yaml=new YamlConfiguration();yaml.set("blocks",Collections.nCopies(RtpqArea.MAX_BLOCKS+1,"lobby,0,64,0"));
        try{RtpqArea.read(yaml);throw new AssertionError("Oversized marker list accepted");}catch(IllegalArgumentException expected){checks++;}
    }
    private static void regions(){
        RegionManager manager=mock(RegionManager.class);var allow=new ProtectedCuboidRegion("warzone",BlockVector3.at(0,60,0),BlockVector3.at(20,100,20));var denied=new ProtectedCuboidRegion("spawn",BlockVector3.at(5,60,5),BlockVector3.at(10,100,10));
        when(manager.getRegion("warzone")).thenReturn(allow);when(manager.getRegion("spawn")).thenReturn(denied);
        var area=new RtpqRegions.Area(manager,List.of("warzone"),List.of("spawn"),List.of());check(area.permits(1,65,1),"Allowed region accepts safe location");check(!area.permits(7,65,7),"Excluded region takes precedence");check(!area.permits(30,65,30)&&!area.permits(1,110,1),"Region bounds checked in 3D");
        check(!new RtpqRegions.Area(manager,List.of(),List.of("missing"),List.of()).permits(1,65,1),"Missing excluded region fails closed");
        check(new RtpqRegions.Area(null,List.of(),List.of(),List.of()).permits(1,65,1),"No region list means unrestricted global terrain");
    }
    @SuppressWarnings("unchecked") private static void queueAndTravel()throws Exception {
        Path root=Files.createTempDirectory("rtpq-verification");
        var plugin=mock(StrafeSMPCore.class);when(plugin.getDataFolder()).thenReturn(root.toFile());when(plugin.getName()).thenReturn("StrafeSMPCore");when(plugin.namespace()).thenReturn("strafesmpcore");when(plugin.isEnabled()).thenReturn(true);when(plugin.getConfig()).thenReturn(new YamlConfiguration());when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        BattleService battles=mock(BattleService.class);when(plugin.getBattles()).thenReturn(battles);when(battles.canChangeMembership(any())).thenReturn(true);
        World lobby=mock(World.class),world=mock(World.class);when(lobby.getName()).thenReturn("lobby");when(world.getName()).thenReturn("survival");when(world.getUID()).thenReturn(UUID.randomUUID());when(lobby.getUID()).thenReturn(UUID.randomUUID());
        when(world.getMinHeight()).thenReturn(-64);when(world.getMaxHeight()).thenReturn(320);when(world.getSeaLevel()).thenReturn(63);when(world.getEnvironment()).thenReturn(World.Environment.NORMAL);
        WorldBorder border=mock(WorldBorder.class);when(world.getWorldBorder()).thenReturn(border);when(border.isInside(any())).thenReturn(true);
        List<Player> online=new ArrayList<>();List<Location> traveled=new ArrayList<>();
        for(int i=0;i<2;i++){Player p=mock(Player.class);when(p.getUniqueId()).thenReturn(UUID.randomUUID());when(p.isOnline()).thenReturn(true);when(p.getGameMode()).thenReturn(GameMode.SURVIVAL);when(p.getLocation()).thenReturn(new Location(lobby,2,65,2));when(p.getWorld()).thenReturn(lobby);when(p.teleportAsync(any(Location.class),any(PlayerTeleportEvent.TeleportCause.class))).thenAnswer(call->{traveled.add(call.getArgument(0));return CompletableFuture.completedFuture(true);});online.add(p);}
        when(lobby.getPlayers()).thenReturn(online);when(world.getPlayers()).thenReturn(List.of());
        Chunk chunk=mock(Chunk.class);when(world.getChunkAtAsync(anyInt(),anyInt(),eq(true))).thenReturn(CompletableFuture.completedFuture(chunk));when(world.isChunkLoaded(anyInt(),anyInt())).thenReturn(true);
        when(world.getHighestBlockYAt(anyInt(),anyInt(),any(HeightMap.class))).thenReturn(64);
        when(world.getBlockAt(anyInt(),anyInt(),anyInt())).thenAnswer(call->{int x=call.getArgument(0),y=call.getArgument(1),z=call.getArgument(2);Block b=mock(Block.class);when(b.getType()).thenReturn(y==64?Material.STONE:Material.AIR);when(b.isPassable()).thenReturn(y!=64);when(b.getWorld()).thenReturn(world);when(b.getX()).thenReturn(x);when(b.getY()).thenReturn(y);when(b.getZ()).thenReturn(z);when(b.getBlockData()).thenReturn(mock(BlockData.class));when(b.getRelative(anyInt(),anyInt(),anyInt())).thenAnswer(relative->world.getBlockAt(x+(int)relative.getArgument(0),y+(int)relative.getArgument(1),z+(int)relative.getArgument(2)));return b;});
        try(MockedStatic<Bukkit> bukkit=mockStatic(Bukkit.class);var registries=mockStatic(io.papermc.paper.registry.RegistryAccess.class)){
            var access=mock(io.papermc.paper.registry.RegistryAccess.class,RETURNS_DEEP_STUBS);registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            var registry=org.bukkit.Registry.BLOCK;doAnswer(call->{NamespacedKey key=call.getArgument(0);var type=mock(org.bukkit.block.BlockType.class);when(type.isSolid()).thenReturn(key.getKey().equals("stone"));return type;}).when(registry).get(any(NamespacedKey.class));
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);bukkit.when(Bukkit::getOnlinePlayers).thenAnswer(call->online);bukkit.when(Bukkit::getWorlds).thenReturn(List.of(lobby,world));bukkit.when(()->Bukkit.getWorld("lobby")).thenReturn(lobby);bukkit.when(()->Bukkit.getWorld("survival")).thenReturn(world);bukkit.when(()->Bukkit.getPlayer(any(UUID.class))).thenAnswer(call->online.stream().filter(p->p.getUniqueId().equals(call.getArgument(0))).findFirst().orElse(null));
            BukkitScheduler scheduler=mock(BukkitScheduler.class);bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);List<Runnable> pulses=new ArrayList<>();when(scheduler.runTaskTimer(eq(plugin),any(Runnable.class),anyLong(),anyLong())).thenAnswer(call->{pulses.add(call.getArgument(1));return mock(org.bukkit.scheduler.BukkitTask.class);});
            try(RtpqModule module=new RtpqModule(plugin)) {
                module.update(zone().settings(true,60,0,RtpqAnimation.defaults()));Runnable pulse=pulses.getFirst();for(int i=0;i<10;i++)pulse.run();
                check(module.placeholder(null,"count_lobby").equals("2"),"Both players enter the queue");check(module.placeholder(online.getFirst().getUniqueId(),"count").equals("2"),"Player-context placeholder uses current zone");
                check(Integer.parseInt(module.placeholder(null,"countdown_lobby"))>0,"Continuous countdown published");
                for(int i=0;i<20;i++)pulse.run();
                check(mockingDetails(lobby).getInvocations().stream().noneMatch(call->call.getMethod().getName().equals("spawnParticle"))
                    &&online.stream().allMatch(p->mockingDetails(p).getInvocations().stream().noneMatch(call->call.getMethod().getName().equals("spawnParticle"))),"Idle queue zones emit no passive particles to the world or players");
                var jobType=Class.forName(RtpqModule.class.getName()+"$Job");var jobConstructor=jobType.getDeclaredConstructor(String.class,RtpqSearch.class);jobConstructor.setAccessible(true);
                try(var search=new RtpqSearch(module,module.require("lobby"),online.stream().map(Player::getUniqueId).toList(),ignored->{})) {
                    Object active=jobConstructor.newInstance("lobby",search);var animate=RtpqModule.class.getDeclaredMethod("animate",jobType,double.class);animate.setAccessible(true);
                    clearInvocations(lobby);animate.invoke(module,active,1d);
                    List<Location> full=mockingDetails(lobby).getInvocations().stream().filter(i->i.getMethod().getName().equals("spawnParticle")).map(i->(Location)i.getArgument(1)).toList();
                    module.leftZone(new PlayerMoveEvent(online.getFirst(),online.getFirst().getLocation(),new Location(lobby,50,65,50)));
                    clearInvocations(lobby);animate.invoke(module,active,1d);
                    List<Location> single=mockingDetails(lobby).getInvocations().stream().filter(i->i.getMethod().getName().equals("spawnParticle")).map(i->(Location)i.getArgument(1)).toList();
                    check(!full.isEmpty()&&full.equals(single),"One identical zone-wide animation is emitted with one or multiple participants");
                    check(full.size()<=96&&full.stream().allMatch(module.require("lobby")::contains),"Runtime emission respects zone bounds and budget");
                }
                for(int i=0;i<10;i++)pulse.run();
                var move=new PlayerMoveEvent(online.getFirst(),online.getFirst().getLocation(),new Location(lobby,50,65,50));module.leftZone(move);check(module.placeholder(null,"count_lobby").equals("1"),"Leaving the zone immediately removes a queued player");
                for(int i=0;i<10;i++)pulse.run();var death=mock(PlayerDeathEvent.class);when(death.getEntity()).thenReturn(online.getFirst());module.died(death);check(module.placeholder(null,"count_lobby").equals("1"),"Death immediately removes queued player");
                for(int i=0;i<10;i++)pulse.run();module.quit(new PlayerQuitEvent(online.getFirst(),(net.kyori.adventure.text.Component)null));check(module.placeholder(null,"count_lobby").equals("1"),"Disconnect immediately removes queued player");
                for(int i=0;i<10;i++)pulse.run();
                var deadlines=RtpqModule.class.getDeclaredField("next");deadlines.setAccessible(true);((Map<String,Long>)deadlines.get(module)).put("lobby",System.nanoTime()-1);
                for(int i=0;i<100&&traveled.size()<2;i++)pulse.run();
                check(traveled.size()==2,"A cycle teleports every eligible participant");
                check(traveled.stream().allMatch(l->l.getWorld()==world&&l.getY()==65.05),"All landings use dry safe surface in destination world");check(traveled.getFirst().distanceSquared(traveled.getLast())<=256&&!traveled.getFirst().equals(traveled.getLast()),"Group lands on distinct nearby ground");
                check(module.placeholder(null,"count_lobby").equals("0"),"Successful batch clears queued players");verify(chunk,atLeastOnce()).removePluginChunkTicket(plugin);
                online.clear();((Map<String,Long>)deadlines.get(module)).put("lobby",System.nanoTime()-1);pulse.run();check(Integer.parseInt(module.placeholder(null,"countdown_lobby"))>=59,"Empty queue still advances its cycle");
                var persisted=YamlConfiguration.loadConfiguration(root.resolve("rtpq.yml").toFile());module.reload();check(module.require("lobby").targets().size()==1,"Async configuration saves flush before reload");
                var denial=mock(org.bukkit.command.CommandSender.class);module.onCommand(denial,null,"rtpq",new String[]{"create","denied"});check(!module.zones.containsKey("denied"),"Admin permissions protect mutations");
                when(denial.hasPermission("strafesmpcore.rtpq.admin")).thenReturn(true);
                module.onCommand(denial,null,"rtpq",new String[]{"destination","lobby","add","other","-100","100","-200","200"});
                check(module.require("lobby").targets().size()==2,"Commands add multiple worlds with independent bounds");
                module.onCommand(denial,null,"rtpq",new String[]{"destination","lobby","regions","other","one,two"});
                module.onCommand(denial,null,"rtpq",new String[]{"destination","lobby","exclude","other","spawn"});
                check(module.require("lobby").targets().get(1).regions().equals(List.of("one","two"))&&module.require("lobby").targets().get(1).excluded().equals(List.of("spawn")),"Commands configure include and exclude lists per world");
                module.onCommand(denial,null,"rtpq",new String[]{"destination","lobby","exclude","other","none"});check(module.require("lobby").targets().get(1).excluded().isEmpty(),"Command clears exclusions explicitly");
                module.onCommand(denial,null,"rtpq",new String[]{"effect","lobby","SOUL_HELIX","2"});check(module.require("lobby").effect().shape()==RtpqAnimation.Shape.HELIX&&module.require("lobby").effect().particle()==Particle.SOUL&&module.require("lobby").effectSeconds()==2,"Commands choose particle animation and duration");
                module.onCommand(denial,null,"rtpq",new String[]{"effect","lobby","SPIRAL","3"});
                check(module.require("lobby").effect().shape()==RtpqAnimation.Shape.SPIRAL&&module.require("lobby").effect().particle()==Particle.SOUL,"Shape command preserves particle: Soul Spiral");
                module.onCommand(denial,null,"rtpq",new String[]{"particle","lobby","minecraft:cherry_leaves"});
                check(module.require("lobby").effect().shape()==RtpqAnimation.Shape.SPIRAL&&module.require("lobby").effect().particle()==Particle.CHERRY_LEAVES,"Particle command preserves shape: Cherry Spiral");
                module.onCommand(denial,null,"rtpq",new String[]{"particledata","lobby","color","00AAFF"});
                check(module.require("lobby").effect().color()==0x00aaff,"Command changes particle data");
                check(module.onTabComplete(denial,null,"rtpq",new String[]{"particle","lobby",""}).size()==Particle.values().length,"Every server particle has tab completion");
                module.onCommand(denial,null,"rtpq",new String[]{"enabled","lobby","off"});check(module.placeholder(null,"count_lobby").equals("0"),"Disabled zone stops accepting queued players");
                check(module.onTabComplete(denial,null,"rtpq",new String[]{"effect","lobby","CH"}).equals(List.of("CHERRY_SWIRL")),"Animation names have tab completion");
                Block lava=mock(Block.class);when(lava.getType()).thenReturn(Material.LAVA);check(RtpqSearch.unsafe(lava),"Lava landing rejected");when(lava.getType()).thenReturn(Material.WATER);check(RtpqSearch.unsafe(lava),"Water landing rejected");when(lava.getType()).thenReturn(Material.SHORT_GRASS);check(!RtpqSearch.unsafe(lava),"Grass does not make the search overly restrictive");
                when(lava.getType()).thenReturn(Material.AIR);var waterlogged=mock(org.bukkit.block.data.Waterlogged.class);when(waterlogged.isWaterlogged()).thenReturn(true);when(lava.getBlockData()).thenReturn(waterlogged);check(RtpqSearch.unsafe(lava),"Waterlogged landing block rejected");
                try(var items=mockConstruction(org.bukkit.inventory.ItemStack.class,(item,ctx)->{
                    var meta=mock(org.bukkit.inventory.meta.ItemMeta.class);when(item.getItemMeta()).thenReturn(meta);when(item.getType()).thenReturn((Material)ctx.arguments().getFirst());
                    var data=mock(org.bukkit.persistence.PersistentDataContainer.class);when(meta.getPersistentDataContainer()).thenReturn(data);Map<NamespacedKey,String> tags=new HashMap<>();
                    doAnswer(call->{tags.put(call.getArgument(0),call.getArgument(2));return null;}).when(data).set(any(NamespacedKey.class),eq(org.bukkit.persistence.PersistentDataType.STRING),anyString());
                    when(data.get(any(NamespacedKey.class),eq(org.bukkit.persistence.PersistentDataType.STRING))).thenAnswer(call->tags.get(call.getArgument(0)));
                })) {
                    BlockData particleBlock=mock(BlockData.class);bukkit.when(()->Bukkit.createBlockData(anyString())).thenReturn(particleBlock);
                    for(var particle:Particle.values()) {
                        Object payload=RtpqAnimation.defaults().particle(particle).prepare(new Location(lobby,2,65,2)).apply(new Location(lobby,1,64,1));
                        check(particle.getDataType()==Void.class?payload==null:particle.getDataType().isInstance(payload),"Compatible payload for "+particle);
                    }
                    List<org.bukkit.inventory.Inventory> opened=new ArrayList<>();Map<org.bukkit.inventory.Inventory,org.bukkit.inventory.ItemStack[]> contents=new IdentityHashMap<>();
                    bukkit.when(()->Bukkit.createInventory(any(org.bukkit.inventory.InventoryHolder.class),anyInt(),any(net.kyori.adventure.text.Component.class))).thenAnswer(call->{var inv=mock(org.bukkit.inventory.Inventory.class);org.bukkit.inventory.InventoryHolder holder=call.getArgument(0);int size=call.getArgument(1);when(inv.getHolder()).thenReturn(holder);when(inv.getSize()).thenReturn(size);var slots=new org.bukkit.inventory.ItemStack[size];contents.put(inv,slots);doAnswer(set->{slots[(int)set.getArgument(0)]=set.getArgument(1);return null;}).when(inv).setItem(anyInt(),any());return inv;});
                    Player admin=mock(Player.class);when(admin.getUniqueId()).thenReturn(UUID.randomUUID());when(admin.hasPermission("strafesmpcore.rtpq.admin")).thenReturn(true);when(admin.openInventory(any(org.bukkit.inventory.Inventory.class))).thenAnswer(call->{opened.add(call.getArgument(0));return null;});
                    module.onCommand(admin,null,"rtpq",new String[]{"edit","lobby"});check(opened.size()==1&&contents.get(opened.getFirst())[12]!=null&&contents.get(opened.getFirst())[16]!=null,"Zone GUI contains corner blocks and destination editor");
                    var holder=opened.getFirst().getHolder();var actions=holder.getClass().getDeclaredField("actions");actions.setAccessible(true);((Map<Integer,Runnable>)actions.get(holder)).get(16).run();check(opened.size()==2&&contents.get(opened.getLast())[0]!=null&&contents.get(opened.getLast())[49]!=null,"Destination GUI lists configured worlds and Add World");
                    holder=opened.getLast().getHolder();actions=holder.getClass().getDeclaredField("actions");actions.setAccessible(true);((Map<Integer,Runnable>)actions.get(holder)).get(0).run();check(contents.get(opened.getLast())[10]!=null&&contents.get(opened.getLast())[12]!=null&&contents.get(opened.getLast())[14]!=null,"Destination settings expose bounds, allowed regions and exclusions");
                    module.onCommand(admin,null,"rtpq",new String[]{"edit","lobby"});
                    holder=opened.getLast().getHolder();((Map<Integer,Runnable>)actions.get(holder)).get(29).run();
                    holder=opened.getLast().getHolder();((Map<Integer,Runnable>)actions.get(holder)).get(10).run();
                    check(module.require("lobby").effect().shape()==RtpqAnimation.Shape.SWIRL&&module.require("lobby").effect().particle()==Particle.CHERRY_LEAVES,"Shape GUI preserves particle");
                    holder=opened.getLast().getHolder();((Map<Integer,Runnable>)actions.get(holder)).get(30).run();
                    int displayed=0;
                    while(true) {
                        var inventory=opened.getLast();holder=inventory.getHolder();var current=(Map<Integer,Runnable>)actions.get(holder);
                        for(int slot=0;slot<45;slot++)if(contents.get(inventory)[slot]!=null)displayed++;
                        if(!current.containsKey(50))break;current.get(50).run();
                    }
                    check(displayed==Particle.values().length,"Paginated GUI lists every server particle");
                    ((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).get(53).run();
                    ((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).get(32).run();
                    check(((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).keySet().containsAll(List.of(10,11,12,13,14,15,16,17)),"GUI exposes every required particle data setting");
                    markerLifecycle(module,bukkit,scheduler,admin,lobby,pulse,opened,actions);
                }
            }
        }
    }
    @SuppressWarnings("unchecked") private static void markerLifecycle(RtpqModule module,MockedStatic<Bukkit> bukkit,BukkitScheduler scheduler,Player admin,World lobby,Runnable pulse,List<org.bukkit.inventory.Inventory> opened,java.lang.reflect.Field actions)throws Exception {
        List<Runnable> pending=new ArrayList<>();when(scheduler.runTask(eq(module.plugin()),any(Runnable.class))).thenAnswer(call->{pending.add(call.getArgument(1));return mock(org.bukkit.scheduler.BukkitTask.class);});
        Runnable drain=()->{while(!pending.isEmpty())pending.removeFirst().run();};
        when(admin.getWorld()).thenReturn(lobby);when(admin.getLocation()).thenReturn(new Location(lobby,10.5,65,10.5));when(admin.isOnline()).thenReturn(true);
        module.onCommand(admin,null,"rtpq",new String[]{"create","markers"});
        List<org.bukkit.inventory.ItemStack> given=new ArrayList<>();var inventory=mock(org.bukkit.inventory.PlayerInventory.class);when(admin.getInventory()).thenReturn(inventory);
        when(inventory.addItem(any(org.bukkit.inventory.ItemStack[].class))).thenAnswer(call->{given.addAll(Arrays.asList((org.bukkit.inventory.ItemStack[])call.getRawArguments()[0]));return new HashMap<Integer,org.bukkit.inventory.ItemStack>();});
        module.blocks(admin,module.require("markers"));var marker=given.getFirst();
        check(marker.getType()==RtpqModule.MARKER_MATERIAL&&marker.getItemMeta().getPersistentDataContainer().get(new NamespacedKey(module.plugin(),"rtpq_marker"),org.bukkit.persistence.PersistentDataType.STRING).equals("markers"),"GUI/command supplies solid visible marker blocks bound to the zone");
        Map<String,Block> physical=new HashMap<>();when(lobby.isChunkLoaded(anyInt(),anyInt())).thenReturn(true);
        when(lobby.getBlockAt(anyInt(),anyInt(),anyInt())).thenAnswer(call->physical.get(call.getArgument(0)+","+call.getArgument(1)+","+call.getArgument(2)));
        Block first=markerBlock(lobby,10,65,10);physical.put("10,65,10",first);
        var placed=place(marker,admin,first);module.placing(placed);
        check(module.require("markers").area().isEmpty(),"Placement waits for protection plugins to finish");drain.run();
        check(module.require("markers").area().count()==1&&module.require("markers").contains(10.5,65.5,10.5),"One placed marker adds exactly its cell");
        verify(first).setType(RtpqModule.MARKER_MATERIAL,false);
        var standing=new Location(lobby,10.5,66,10.5);
        check(module.containsPlayer(module.require("markers"),standing),"Standing on a solid marker counts as inside the zone");
        check(!module.containsPlayer(module.require("markers"),new Location(lobby,10.5,66.2,10.5))&&!module.containsPlayer(module.require("markers"),new Location(lobby,11.5,66,10.5)),"Standing detection excludes jumping above or standing beside the marker");
        check(module.pointAtFeet("markers",standing).equals(new RtpqZone.Point("lobby",10,65,10)),"Remove Here selects the solid marker under the player's feet");
        first.setType(Material.AIR,false);check(!module.containsPlayer(module.require("markers"),standing),"A missing solid marker cannot queue players standing above its old location");first.setType(RtpqModule.MARKER_MATERIAL,false);
        var display=RtpqModule.class.getDeclaredMethod("displayPoint",World.class,RtpqAnimation.Point.class);display.setAccessible(true);
        var visible=(RtpqAnimation.Point)display.invoke(module,lobby,new RtpqAnimation.Point(10.5,65.5,10.5));
        check(visible.y()==66.5,"Departure particles rise above solid markers");
        when(admin.getGameMode()).thenReturn(GameMode.SURVIVAL);when(admin.getLocation()).thenReturn(standing);
        var view=mock(org.bukkit.inventory.InventoryView.class);when(view.getTopInventory()).thenAnswer(call->opened.getLast());when(admin.getOpenInventory()).thenReturn(view);
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(admin));bukkit.when(()->Bukkit.getPlayer(admin.getUniqueId())).thenReturn(admin);
        module.update(module.require("markers").targets(module.require("lobby").targets()));
        for(int i=0;i<10;i++)pulse.run();
        check(module.placeholder(null,"count_markers").equals("1"),"Queue scan accepts players standing on solid markers");
        module.leftZone(new PlayerMoveEvent(admin,standing,new Location(lobby,10.6,66,10.5)));
        check(module.placeholder(null,"count_markers").equals("1"),"Moving on the same solid marker keeps the player queued");
        module.leftZone(new PlayerMoveEvent(admin,standing,new Location(lobby,11.5,66,10.5)));
        check(module.placeholder(null,"count_markers").equals("0"),"Stepping off solid markers immediately removes queued players");
        check(module.inQueueArea(new Location(lobby,10.5,66.05,10.5),false),"Safe landing search excludes standing space above source markers");
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
        Block second=markerBlock(lobby,10,67,10);physical.put("10,67,10",second);module.placing(place(marker,admin,second));drain.run();
        check(module.require("markers").area().count()==2&&!module.require("markers").contains(10.5,66.5,10.5),"Placing a second marker never fills the space between them");
        Block cancelled=markerBlock(lobby,11,65,10);var cancelledPlacement=place(marker,admin,cancelled);module.placing(cancelledPlacement);cancelledPlacement.setCancelled(true);drain.run();
        check(module.require("markers").area().count()==2,"Cancelled placement cannot add a zone cell");
        Player denied=mock(Player.class);var unauthorized=place(marker,denied,markerBlock(lobby,12,65,10));module.placing(unauthorized);drain.run();
        check(unauthorized.isCancelled()&&module.require("markers").area().count()==2,"Marker placement requires admin permission");
        var overlap=place(marker,admin,markerBlock(lobby,2,65,2));module.placing(overlap);check(overlap.isCancelled(),"Placed markers cannot take a cell from another zone");
        var deniedBreak=mock(org.bukkit.event.block.BlockBreakEvent.class);when(deniedBreak.getBlock()).thenReturn(first);when(deniedBreak.getPlayer()).thenReturn(denied);module.breaking(deniedBreak);verify(deniedBreak).setCancelled(true);
        check(module.require("markers").area().count()==2,"Non-admin break leaves the zone intact");
        var broken=mock(org.bukkit.event.block.BlockBreakEvent.class);when(broken.getBlock()).thenReturn(second);when(broken.getPlayer()).thenReturn(admin);module.breaking(broken);second.setType(Material.AIR,false);drain.run();
        check(module.require("markers").area().count()==1,"Admin break removes only the broken marker");
        module.onCommand(admin,null,"rtpq",new String[]{"add","markers","12","65","10"});
        check(module.require("markers").contains(12.5,65.5,10.5)&&!module.require("markers").contains(11.5,65.5,10.5),"Coordinate command adds one virtual cell without filling gaps");
        module.onCommand(admin,null,"rtpq",new String[]{"remove","markers","12","65","10"});
        check(module.require("markers").area().count()==1,"Coordinate command removes one cell");
        // A virtual cell has no physical marker to remove; represent its empty world block.
        Block air=markerBlock(lobby,12,65,10);air.setType(Material.AIR,false);physical.put("12,65,10",air);
        module.reload();check(module.require("markers").area().count()==1&&!module.require("lobby").area().hasLegacy(),"Placed shapes survive save/reload without acquiring enclosing corners");
        check(module.containsPlayer(module.require("markers"),standing),"Physical marker ownership survives reload for standing detection");
        Block ordinary=markerBlock(lobby,13,65,10);physical.put("13,65,10",ordinary);
        module.onCommand(admin,null,"rtpq",new String[]{"add","markers","13","65","10"});
        module.onCommand(admin,null,"rtpq",new String[]{"remove","markers","13","65","10"});pulse.run();
        check(ordinary.getType()==RtpqModule.MARKER_MATERIAL,"Removing a virtual cell never deletes ordinary concrete in the world");
        var shape=module.require("markers").area();var deadlines=RtpqModule.class.getDeclaredField("next");deadlines.setAccessible(true);
        long originalDeadline=((Map<String,Long>)deadlines.get(module)).get("markers");
        module.onCommand(admin,null,"rtpq",new String[]{"markers","markers","hide"});pulse.run();
        check(!module.require("markers").markersVisible()&&first.getType()==Material.AIR&&module.require("markers").area().equals(shape),"Hide command removes physical markers without changing the saved shape");
        check(((Map<String,Long>)deadlines.get(module)).get("markers")==originalDeadline,"Visibility changes preserve the continuous countdown");
        when(admin.getLocation()).thenReturn(new Location(lobby,10.5,65,10.5));bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(admin));
        for(int i=0;i<10;i++)pulse.run();
        check(module.placeholder(null,"count_markers").equals("1"),"Hidden markers still queue players inside their saved spaces");
        module.reload();pulse.run();check(!module.require("markers").markersVisible()&&first.getType()==Material.AIR,"Hidden state and marker ownership persist across reload");
        when(lobby.getPlayers()).thenReturn(List.of(admin));when(admin.getBoundingBox()).thenReturn(new org.bukkit.util.BoundingBox(10.2,65,10.2,10.8,66.8,10.8));
        module.onCommand(admin,null,"rtpq",new String[]{"markers","markers","show"});pulse.run();
        check(module.require("markers").markersVisible()&&first.getType()==Material.AIR,"Showing markers defers solid placement while a player occupies the cell");
        when(lobby.getPlayers()).thenReturn(List.of());pulse.run();
        check(first.getType()==RtpqModule.MARKER_MATERIAL,"Deferred marker appears once the player moves clear");
        module.onCommand(admin,null,"rtpq",new String[]{"edit","markers"});
        ((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).get(24).run();pulse.run();
        check(!module.require("markers").markersVisible()&&first.getType()==Material.AIR,"GUI toggle hides placed marker blocks");
        module.reload();check(!module.require("markers").markersVisible(),"GUI visibility changes stay saved");
        first.setType(Material.STONE,false);module.markerVisibility("markers",true);pulse.run();
        check(first.getType()==Material.STONE,"Showing markers preserves an unrelated block replacing a hidden marker");
        first.setType(Material.AIR,false);module.onCommand(admin,null,"rtpq",new String[]{"markers","markers","show"});pulse.run();
        check(first.getType()==RtpqModule.MARKER_MATERIAL,"Show command restores markers into empty cells");
        module.markerVisibility("markers",false);pulse.run();
        Block additional=markerBlock(lobby,14,65,10);physical.put("14,65,10",additional);module.placing(place(marker,admin,additional));drain.run();pulse.run();
        check(additional.getType()==Material.AIR&&module.require("markers").contains(14.5,65.5,10.5),"Markers placed while hidden inherit the hidden setting and remain in the zone");
        module.markerVisibility("markers",true);pulse.run();when(lobby.isChunkLoaded(anyInt(),anyInt())).thenReturn(false);
        module.markerVisibility("markers",false);pulse.run();
        check(first.getType()==RtpqModule.MARKER_MATERIAL,"Hiding markers does not force-load an unloaded chunk");
        module.reload();when(lobby.isChunkLoaded(anyInt(),anyInt())).thenReturn(true);
        var visibleChunk=mock(Chunk.class);var visibleLoad=mock(org.bukkit.event.world.ChunkLoadEvent.class);when(visibleLoad.getWorld()).thenReturn(lobby);when(visibleLoad.getChunk()).thenReturn(visibleChunk);module.markerChunkLoaded(visibleLoad);pulse.run();
        check(first.getType()==Material.AIR&&additional.getType()==Material.AIR,"Chunk load applies saved hidden state after reload");
        module.markerVisibility("markers",true);pulse.run();
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of());
        check(module.onTabComplete(admin,null,"rtpq",new String[]{"markers","markers",""}).equals(List.of("hide","show","toggle")),"Marker visibility modes have tab completion");
        var before=module.require("markers");module.onCommand(admin,null,"rtpq",new String[]{"edit","markers"});
        ((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).get(22).run();
        ((Map<Integer,Runnable>)actions.get(opened.getLast().getHolder())).get(11).run();
        check(module.require("markers").area().isEmpty()&&module.require("markers").effect().equals(before.effect())&&module.require("markers").targets().equals(before.targets()),"Clear Shape confirmation preserves other zone settings");
        module.reload();when(lobby.isChunkLoaded(anyInt(),anyInt())).thenReturn(false);pulse.run();
        check(first.getType()==RtpqModule.MARKER_MATERIAL,"Cleanup avoids force-loading unloaded chunks after restart");
        when(lobby.isChunkLoaded(anyInt(),anyInt())).thenReturn(true);var chunk=mock(Chunk.class);when(chunk.getX()).thenReturn(0);when(chunk.getZ()).thenReturn(0);
        var load=mock(org.bukkit.event.world.ChunkLoadEvent.class);when(load.getWorld()).thenReturn(lobby);when(load.getChunk()).thenReturn(chunk);module.markerChunkLoaded(load);pulse.run();
        check(first.getType()==Material.AIR,"Solid marker cleanup survives reload and resumes on chunk load");
        check(module.onTabComplete(admin,null,"rtpq",new String[]{""}).containsAll(List.of("add","remove","clear")),"Block editing commands have tab completion");
    }
    private static Block markerBlock(World world,int x,int y,int z){
        Block block=mock(Block.class);when(block.getLocation()).thenReturn(new Location(world,x,y,z));when(block.getWorld()).thenReturn(world);
        var type=new java.util.concurrent.atomic.AtomicReference<>(RtpqModule.MARKER_MATERIAL);when(block.getType()).thenAnswer(call->type.get());doAnswer(call->{type.set(call.getArgument(0));return null;}).when(block).setType(any(Material.class),anyBoolean());return block;
    }
    private static org.bukkit.event.block.BlockPlaceEvent place(org.bukkit.inventory.ItemStack marker,Player player,Block block){
        var event=mock(org.bukkit.event.block.BlockPlaceEvent.class);when(event.getItemInHand()).thenReturn(marker);when(event.getPlayer()).thenReturn(player);when(event.getBlockPlaced()).thenReturn(block);
        var cancelled=new java.util.concurrent.atomic.AtomicBoolean();when(event.isCancelled()).thenAnswer(call->cancelled.get());doAnswer(call->{cancelled.set(call.getArgument(0));return null;}).when(event).setCancelled(anyBoolean());return event;
    }
}
