package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.team.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.*;
import org.bukkit.potion.*;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.*;
import org.bukkit.util.BoundingBox;
import org.mockito.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.mockito.Mockito.*;

/** Real chamber/journal lifecycle, mocked Bukkit and external protection boundaries. */
public final class MolerDreamVerification {
    private static int checks;
    private static final UUID WORLD = UUID.nameUUIDFromBytes("mole-test".getBytes());
    private static final NamespacedKey READY_AT = new NamespacedKey("strafesmpcore", "molers_dream_ready_at");

    public static void main(String[] args) throws Exception {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            Registry<org.bukkit.block.BlockType> blockRegistry = Registry.BLOCK;
            Registry<Sound> soundRegistry = Registry.SOUNDS;
            doReturn(null).when(blockRegistry).getOrThrow(any(net.kyori.adventure.key.Key.class));
            doReturn(null).when(soundRegistry).getOrThrow(any(net.kyori.adventure.key.Key.class));
            Map<String,org.bukkit.block.BlockType> blocks = new HashMap<>();
            doAnswer(call -> {
                NamespacedKey key = call.getArgument(0);
                return blocks.computeIfAbsent(key.getKey(), name -> {
                    var block = mock(org.bukkit.block.BlockType.class);
                    when(block.getHardness()).thenReturn(name.equals("bedrock") ? -1f : 1f);
                    when(block.isSolid()).thenReturn(!name.equals("air") && !name.equals("water") && !name.equals("lava"));
                    return block;
                });
            }).when(Registry.BLOCK).get(any(NamespacedKey.class));
            Map<String, PotionEffectType> effectTypes = new HashMap<>();
            doAnswer(call -> {
                net.kyori.adventure.key.Key key = call.getArgument(0);
                return effectTypes.computeIfAbsent(key.value(), ignored -> mock(PotionEffectType.class));
            }).when(Registry.MOB_EFFECT).getOrThrow(any(net.kyori.adventure.key.Key.class));
            if (args.length > 0 && args[0].equals("bedrock")) {
                bedrockSafety();
            } else if (args.length > 0 && args[0].equals("effects")) {
                castEffects(); castFeedbackAndRange();
            } else if (args.length > 0 && args[0].equals("geometry")) {
                geometry();
            } else if (args.length > 0 && args[0].equals("protection")) {
                optionalProtection();
            } else {
                geometry(); bedrockSafety(); assets(); castEffects(); castFeedbackAndRange(); optionalProtection();
                permanentConstruction(); permanentCancellation(); permanentRecovery(); permanentTargets(); entryHorn(); slotSwitching(); cooldownReset(); cooldownResetCommand();
            }
        }
        System.out.println("Moler's Dream verification passed: " + checks + " checks (mocked server/protection boundaries; real journal)");
    }

    private static final class Fixture implements AutoCloseable {
        final Path root;
        final JavaPlugin plugin = mock(StrafeSMPCore.class);
        final BattleService battles = mock(BattleService.class);
        final World world = mock(World.class);
        final YamlConfiguration config = new YamlConfiguration();
        final Messages messages = mock(Messages.class);
        final TeamService teams = mock(TeamService.class);
        final TeamAllianceService alliances = mock(TeamAllianceService.class);
        final Map<UUID,Player> players = new LinkedHashMap<>();
        final Map<UUID,Mob> mobs = new LinkedHashMap<>();
        final Map<UUID,Location> locations = new HashMap<>();
        final Map<UUID,Map<NamespacedKey,Object>> data = new HashMap<>();
        final Map<String,Material> terrain;
        final Map<String,Block> blocks = new HashMap<>();
        final Map<String,Chest> chests = new HashMap<>();
        final Queue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
        final List<Entity> loot = new ArrayList<>();
        final List<Chunk> chunks = new ArrayList<>();
        final Map<String,Map<NamespacedKey,Object>> chunkData = new HashMap<>();
        final ItemStack tool = mock(ItemStack.class);
        final MockedStatic<Bukkit> bukkit;
        final MockedConstruction<MoleProtectionBridge> bridgeConstruction;
        final MockedConstruction<MoleAsyncBuilder> buildConstruction;
        final MoleProtectionBridge.Permit permit = mock(MoleProtectionBridge.Permit.class);
        final MolerDreamController controller;
        final Thread owner = Thread.currentThread();
        boolean failSecond, failFirst, simulatingAsync, failMobTeleport, redirectCasterAfterMobTeleport;
        int mainWrites;
        CompletableFuture<Boolean> heldBuild;
        Player first, second;
        int writes;

        Fixture() throws Exception { this(null,null); }
        Fixture(Path root, Map<String,Material> previous) throws Exception {
            this.root = root == null ? Files.createTempDirectory("strafe-moler-") : root;
            terrain = previous == null ? new HashMap<>() : previous;
            config.set("items.molers_dream.mole.preparation-timeout-seconds",120);
            config.set("items.molers_dream.mole.work-budget-ms",4);
            config.set("items.molers_dream.mole.cast-seconds",0);
            when(plugin.getName()).thenReturn("StrafeSMPCore"); when(plugin.namespace()).thenReturn("strafesmpcore"); when(plugin.getDataFolder()).thenReturn(this.root.toFile());
            when(plugin.getConfig()).thenReturn(config); when(plugin.isEnabled()).thenReturn(true);
            when(((StrafeSMPCore)plugin).getBattles()).thenReturn(battles);
            when(battles.canEnterSurvivalAbility(any(Player.class))).thenReturn(true);
            when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
            Server server = mock(Server.class); BukkitScheduler scheduler = mock(BukkitScheduler.class);
            when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
            when(server.isPrimaryThread()).thenAnswer(call -> Thread.currentThread() == owner);
            when(scheduler.runTask(eq(plugin),any(Runnable.class))).thenAnswer(call -> {callbacks.add(call.getArgument(1));return mock(BukkitTask.class);});
            when(scheduler.runTaskTimer(eq(plugin),any(Runnable.class),anyLong(),anyLong())).thenReturn(mock(BukkitTask.class));
            when(world.getUID()).thenReturn(WORLD); when(world.getName()).thenReturn("world"); when(world.getPVP()).thenReturn(true);
            when(world.getMinHeight()).thenReturn(-64); when(world.getMaxHeight()).thenReturn(320);
            when(world.getSpawnLocation()).thenReturn(new Location(world,0,64,0));
            WorldBorder border = mock(WorldBorder.class); when(border.isInside(any(Location.class))).thenReturn(true); when(world.getWorldBorder()).thenReturn(border);
            when(world.isChunkLoaded(anyInt(),anyInt())).thenReturn(true);
            when(world.getChunkAtAsync(anyInt(),anyInt(),anyBoolean())).thenAnswer(call -> {
                Chunk chunk=mock(Chunk.class);when(chunk.getX()).thenReturn(call.getArgument(0));when(chunk.getZ()).thenReturn(call.getArgument(1));
                var pdc=mock(PersistentDataContainer.class);
                var values=chunkData.computeIfAbsent(call.getArgument(0)+","+call.getArgument(1),ignored -> new HashMap<>());
                when(chunk.getPersistentDataContainer()).thenReturn(pdc);
                when(pdc.getOrDefault(any(NamespacedKey.class),any(PersistentDataType.class),any())).thenAnswer(c -> values.getOrDefault(c.getArgument(0),c.getArgument(2)));
                doAnswer(c -> {values.put(c.getArgument(0),c.getArgument(2));return null;}).when(pdc).set(any(NamespacedKey.class),any(PersistentDataType.class),any());
                doAnswer(c -> {values.remove(c.getArgument(0));return null;}).when(pdc).remove(any(NamespacedKey.class));
                when(chunk.getPluginChunkTickets()).thenReturn(List.of());when(chunk.isEntitiesLoaded()).thenReturn(true);
                chunks.add(chunk);return CompletableFuture.completedFuture(chunk);
            });
            when(world.getBlockAt(any(Location.class))).thenAnswer(call -> {Location at=call.getArgument(0);return block(at.getBlockX(),at.getBlockY(),at.getBlockZ());});
            when(world.getBlockAt(anyInt(),anyInt(),anyInt())).thenAnswer(call -> block(call.getArgument(0),call.getArgument(1),call.getArgument(2)));
            when(world.getNearbyEntities(any(BoundingBox.class))).thenAnswer(call -> {
                BoundingBox box=call.getArgument(0);List<Entity> found=new ArrayList<>(loot);
                for(Player player:players.values()){Location at=locations.get(player.getUniqueId());if(box.contains(at.toVector()))found.add(player);}
                for(Mob mob:mobs.values())if(mob.isValid()&&!mob.isDead()&&box.contains(mob.getLocation().toVector()))found.add(mob);
                return found;
            });
            when(world.getNearbyPlayers(any(Location.class),anyDouble())).thenAnswer(call -> new ArrayList<>(players.values()));
            when(teams.alliances()).thenReturn(alliances);
            when(permit.regionClear(any(World.class), any(MoleChamberGeometry.class))).thenReturn(true);
            when(permit.valid()).thenReturn(true);when(permit.pvp(any(Location.class))).thenReturn(true);when(permit.build(any(Location.class))).thenReturn(true);
            bukkit=mockStatic(Bukkit.class);
            var plugins=mock(org.bukkit.plugin.PluginManager.class);when(plugins.isPluginEnabled("FastAsyncWorldEdit")).thenReturn(true);
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            bukkit.when(() -> Bukkit.getWorld(WORLD)).thenReturn(world);
            bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenAnswer(call -> players.get(call.getArgument(0)));
            bukkit.when(() -> Bukkit.getEntity(any(UUID.class))).thenAnswer(call -> {
                UUID id=call.getArgument(0);return players.containsKey(id)?players.get(id):mobs.get(id);
            });
            bukkit.when(() -> Bukkit.createBlockData(anyString())).thenAnswer(call -> blockData(Material.matchMaterial(call.getArgument(0))));
            bridgeConstruction=mockConstruction(MoleProtectionBridge.class,(bridge,context) -> {
                when(bridge.permit(any(Player.class),any(Player.class))).thenReturn(permit);
                when(bridge.mobPermit(any(Player.class),any(Mob.class))).thenReturn(permit);
                when(bridge.pvpEligible(any(Player.class))).thenReturn(true);
                when(bridge.teleport(any(Player.class),any(Location.class))).thenAnswer(call -> {
                    Player player=call.getArgument(0);if(failSecond&&player==second || failFirst&&player==first)return false;
                    locations.put(player.getUniqueId(),((Location)call.getArgument(1)).clone());return true;
                });
            });
            buildConstruction=mockConstruction(MoleAsyncBuilder.class,(builder,context) -> {
                when(builder.build(any(World.class),any(MoleChamberGeometry.class),any(java.util.concurrent.atomic.AtomicBoolean.class))).thenAnswer(call -> {
                    if(heldBuild!=null)return heldBuild;
                    MoleChamberGeometry bounds=call.getArgument(1);applyAsync(bounds,bounds.volume());
                    return CompletableFuture.completedFuture(true);
                });
            });
            controller=new MolerDreamController(plugin,messages,teams,item -> item == tool,() -> config);
            waitFor(() -> (boolean)get(controller,"loaded"));
        }
        Player player(String name,int x) {
            Player player=mock(Player.class);UUID id=UUID.randomUUID();when(player.getUniqueId()).thenReturn(id);when(player.getName()).thenReturn(name);
            when(player.isOnline()).thenAnswer(call -> players.containsKey(id));when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
            when(player.getWorld()).thenReturn(world);when(player.getLocation()).thenAnswer(call -> locations.get(id).clone());
            when(player.canSee(any(Player.class))).thenReturn(true);when(player.hasLineOfSight(any(Entity.class))).thenReturn(true);
            when(player.getPassengers()).thenReturn(List.of());PlayerInventory inventory=mock(PlayerInventory.class);
            when(inventory.getItemInMainHand()).thenReturn(tool);when(player.getInventory()).thenReturn(inventory);
            var pdc=mock(PersistentDataContainer.class);Map<NamespacedKey,Object> values=new HashMap<>();data.put(id,values);
            when(player.getPersistentDataContainer()).thenReturn(pdc);
            when(pdc.getOrDefault(any(NamespacedKey.class),any(PersistentDataType.class),any())).thenAnswer(call -> values.getOrDefault(call.getArgument(0),call.getArgument(2)));
            doAnswer(call -> {values.put(call.getArgument(0),call.getArgument(2));return null;}).when(pdc).set(any(NamespacedKey.class),any(PersistentDataType.class),any());
            doAnswer(call -> {values.remove(call.getArgument(0));return null;}).when(pdc).remove(any(NamespacedKey.class));
            players.put(id,player);locations.put(id,new Location(world,x,64,100));return player;
        }
        <T extends Mob> T mob(Class<T> type,int x){return mob(type,x,UUID.randomUUID());}
        <T extends Mob> T mob(Class<T> type,int x,UUID id){
            T mob=mock(type);when(mob.getUniqueId()).thenReturn(id);when(mob.getWorld()).thenReturn(world);
            when(mob.getLocation()).thenAnswer(call -> locations.get(id).clone());when(mob.isValid()).thenAnswer(call -> mobs.containsKey(id));
            when(mob.getPassengers()).thenReturn(List.of());when(mob.getWidth()).thenReturn(.6);when(mob.getHeight()).thenReturn(1.95);
            when(mob.teleport(any(Location.class),eq(PlayerTeleportEvent.TeleportCause.PLUGIN))).thenAnswer(call -> {
                if(failMobTeleport)return false;locations.put(id,((Location)call.getArgument(0)).clone());
                if(redirectCasterAfterMobTeleport)locations.put(first.getUniqueId(),new Location(world,100,64,100));
                return true;
            });
            mobs.put(id,mob);locations.put(id,new Location(world,x,64,100));return mob;
        }
        void activate() {first=player("Moler",100);second=player("Target",102);cast(first,second);}
        void applyAsync(MoleChamberGeometry bounds,int count){
            for (int i = 0; i < count; i++) {
                String at=key(bounds.blockX(i), bounds.blockY(i), bounds.blockZ(i));
                if(terrain.get(at)!=Material.BEDROCK) terrain.put(at,bounds.material(i));
            }
        }
        void cast(Player a,LivingEntity b) {
            var event=mock(PlayerInteractEntityEvent.class);when(event.getPlayer()).thenReturn(a);when(event.getRightClicked()).thenReturn(b);when(event.getHand()).thenReturn(EquipmentSlot.HAND);
            controller.interact(event);
        }
        BlockData blockData(Material material) {BlockData data=mock(BlockData.class);when(data.getMaterial()).thenReturn(material);when(data.getAsString()).thenReturn(material.getKey().toString());return data;}
        String key(int x,int y,int z){return x+","+y+","+z;}
        Material material(String key,int y){return terrain.getOrDefault(key,y>=64?Material.AIR:Material.STONE);}
        Block block(int x,int y,int z) {
            String key=key(x,y,z);
            return blocks.computeIfAbsent(key,k -> {
                Block block=mock(Block.class);when(block.getX()).thenReturn(x);when(block.getY()).thenReturn(y);when(block.getZ()).thenReturn(z);when(block.getWorld()).thenReturn(world);
                when(block.getLocation()).thenAnswer(call -> new Location(world,x,y,z));when(block.getType()).thenAnswer(call -> material(k,y));
                when(block.getBlockData()).thenAnswer(call -> blockData(material(k,y)));
                when(block.isLiquid()).thenAnswer(call -> material(k,y)==Material.WATER||material(k,y)==Material.LAVA);
                when(block.isPassable()).thenAnswer(call -> material(k,y)==Material.AIR);
                when(block.getState(false)).thenAnswer(call -> chests.containsKey(k)?chests.get(k):mock(BlockState.class));
                doAnswer(call -> {terrain.put(k,call.getArgument(0));writes++;if(!simulatingAsync)mainWrites++;return null;}).when(block).setType(any(Material.class),eq(false));
                doAnswer(call -> {terrain.put(k,((BlockData)call.getArgument(0)).getMaterial());writes++;if(!simulatingAsync)mainWrites++;return null;}).when(block).setBlockData(any(BlockData.class),eq(false));
                return block;
            });
        }
        void tick() throws Exception {
            pump();int before=mainWrites;invoke(controller,"tick");check(mainWrites-before<=128,"global main-thread block mutation budget per tick");pump();
        }
        void pump(){Runnable callback;while((callback=callbacks.poll())!=null)callback.run();}
        void waitFor(BooleanSupplier ready) throws Exception {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(120);
            while(!ready.getAsBoolean()&&System.nanoTime()<deadline){tick();Thread.sleep(1);}
            if(!ready.getAsBoolean())throw new AssertionError("fixture timeout; live="+live().size()+", phase="+(live().isEmpty()?"none":get(chamber(),"phase")));
        }
        Map<?,?> live(){return (Map<?,?>)get(controller,"live");}
        Object chamber(){return live().values().iterator().next();}
        void success() throws Exception {waitFor(() -> data.get(first.getUniqueId()).containsKey(READY_AT));}
        void leave(){for(Player player:players.values())locations.put(player.getUniqueId(),new Location(world,100,64,100));}
        void sweep() throws Exception {for(Object c:new ArrayList<>(live().values()))set(c,"nextSweep",0L);tick();}
        @Override public void close() throws Exception {
            controller.close();
            ((ExecutorService)get(get(controller,"journal"),"writer")).awaitTermination(5,TimeUnit.SECONDS);
            buildConstruction.close();bridgeConstruction.close();bukkit.close();
        }
    }

    private static void geometry() {
        var g=new MoleChamberGeometry(-7,-4,-7);Map<Material,Integer> counts=new EnumMap<>(Material.class);
        for(int i=0;i<MoleChamberGeometry.VOLUME;i++){
            counts.merge(g.material(i),1,Integer::sum);check(g.index(g.blockX(i),g.blockY(i),g.blockZ(i))==i,"geometry index roundtrip");
        }
        check(counts.get(Material.OBSIDIAN)==14128&&counts.get(Material.AIR)==54&&counts.get(Material.STONE)==33470,"enlarged two-block shell and two 3x3x3 air pockets");
        check(!g.overlaps(new MoleChamberGeometry(31,-4,-7))&&g.overlaps(new MoleChamberGeometry(30,-4,-7)),"bounds overlap is precise");
        int left=g.spawn(null,true).getBlockX(),right=g.spawn(null,false).getBlockX();
        check(right-left==7,"new pocket centres are seven blocks apart");
        for(int x=left+2;x<=right-2;x++)check(g.material(g.index(x,g.y()+g.height()/2,g.z()+g.width()/2))==Material.STONE,"exactly four stone blocks separate pocket edges");
        var previous=new MoleChamberGeometry(-7,-4,-7,19,11,2);
        check(previous.volume()==3971&&previous.spawn(null,false).getX()-previous.spawn(null,true).getX()==4,"previous chamber geometry remains unchanged for recovery");
        for(int x=-32;x<=32;x++)for(int z=-32;z<=32;z++){
            var aligned=MoleChamberGeometry.centered(x,0,z);
            int chunks=((aligned.maxX()>>4)-(aligned.x()>>4)+1)*((aligned.maxZ()>>4)-(aligned.z()>>4)+1);
            check(chunks<=9,"larger chamber retains at most nine chunks including negative coordinates");
            check(Math.abs(aligned.x()+MoleChamberGeometry.WIDTH/2-x)<=5&&Math.abs(aligned.z()+MoleChamberGeometry.WIDTH/2-z)<=5,"chunk alignment shifts centre by at most five blocks");
        }
        for(int x=0;x<g.width();x++)for(int y=0;y<g.height();y++)for(int z=0;z<g.width();z++){
            if(x<2||x>=g.width()-2||y<2||y>=g.height()-2||z<2||z>=g.width()-2)
                check(g.material(g.index(g.x()+x,g.y()+y,g.z()+z))==Material.OBSIDIAN,"all six faces are two blocks thick");
        }
    }
    private static void bedrockSafety() throws Exception {
        World world=mock(World.class);when(world.getEnvironment()).thenReturn(World.Environment.NORMAL);
        when(world.getMinHeight()).thenReturn(-64);when(world.getMaxHeight()).thenReturn(320);
        check(MoleChamberGeometry.safeCenterY(world,0).orElseThrow()==0,"ordinary Y=0 arena height is preserved");
        for (int requested : new int[]{Integer.MIN_VALUE,-64,-60,-50,-32,0,300,Integer.MAX_VALUE}) {
            var g=MoleChamberGeometry.centered(0,MoleChamberGeometry.safeCenterY(world,requested).orElseThrow(),0);
            check(g.y()>=-48 && g.y()+g.height()<=320,"entire overworld shell stays above bedrock buffer and below build ceiling");
        }
        when(world.getEnvironment()).thenReturn(World.Environment.NETHER);when(world.getMinHeight()).thenReturn(0);when(world.getMaxHeight()).thenReturn(256);
        for (int requested : new int[]{Integer.MIN_VALUE,0,4,16,32,95,120,127,128,200,Integer.MAX_VALUE}) {
            var g=MoleChamberGeometry.centered(0,MoleChamberGeometry.safeCenterY(world,requested).orElseThrow(),0);
            check(g.y()>=16 && g.y()+g.height()<=112,"entire Nether shell avoids both bedrock floor and roof");
        }
        when(world.getEnvironment()).thenReturn(World.Environment.THE_END);
        check(MoleChamberGeometry.safeCenterY(world,0).orElseThrow()==32,"End and zero-min-height worlds remain clear of void floor");
        when(world.getMaxHeight()).thenReturn(40);
        check(MoleChamberGeometry.safeCenterY(world,0).isEmpty(),"undersized worlds cannot silently bypass minimum bedrock clearance");
        var bedrock=mock(com.sk89q.worldedit.world.block.BlockType.class,RETURNS_DEEP_STUBS);
        var stone=mock(com.sk89q.worldedit.world.block.BlockType.class,RETURNS_DEEP_STUBS);
        when(bedrock.getInternalId()).thenReturn(1);when(stone.getInternalId()).thenReturn(2);
        var mask=new com.sk89q.worldedit.function.mask.InverseSingleBlockTypeMask(mock(com.sk89q.worldedit.extent.Extent.class),bedrock);
        var current=mock(com.sk89q.worldedit.world.block.BlockState.class);when(current.getBlockType()).thenReturn(bedrock);
        check(!mask.test(current),"native FAWE destination mask excludes bedrock");
        when(current.getBlockType()).thenReturn(stone);
        check(mask.test(current),"native mask still permits ordinary terrain");
        var extent=mock(com.sk89q.worldedit.extent.Extent.class);
        when(extent.getBlock(any(com.sk89q.worldedit.math.BlockVector3.class))).thenReturn(current);
        var bounds=MoleChamberGeometry.centered(0,0,0);var cancelled=new java.util.concurrent.atomic.AtomicBoolean();
        check(MoleAsyncBuilder.airPocketsClear(extent,bounds,bedrock,cancelled),"ordinary air pockets pass bedrock-only safety check");
        verify(extent,times(54)).getBlock(any(com.sk89q.worldedit.math.BlockVector3.class));checks++;
        var blocked=mock(com.sk89q.worldedit.world.block.BlockState.class);when(blocked.getBlockType()).thenReturn(bedrock);
        for(boolean first:new boolean[]{true,false}) {
            var spawn=bounds.spawn(null,first);
            var obstacle=com.sk89q.worldedit.math.BlockVector3.at(spawn.getBlockX(),spawn.getBlockY()+1,spawn.getBlockZ());
            when(extent.getBlock(any(com.sk89q.worldedit.math.BlockVector3.class))).thenAnswer(call -> obstacle.equals(call.getArgument(0))?blocked:current);
            check(!MoleAsyncBuilder.airPocketsClear(extent,bounds,bedrock,cancelled),"bedrock obstructing either participant pocket prevents entry");
        }
        cancelled.set(true);clearInvocations(extent);
        check(!MoleAsyncBuilder.airPocketsClear(extent,bounds,bedrock,cancelled),"cancelled cast stops pocket check before world reads");
        verify(extent,never()).getBlock(any(com.sk89q.worldedit.math.BlockVector3.class));checks++;
        try (Fixture f=new Fixture()) {
            f.config.set("items.molers_dream.mole.center-y",-64);set(f.controller,"settings",null);
            f.first=f.player("DeepCaster",100);f.second=f.player("DeepTarget",102);
            f.locations.put(f.first.getUniqueId(),new Location(f.world,100,-60,100));f.locations.put(f.second.getUniqueId(),new Location(f.world,102,-60,100));
            f.cast(f.first,f.second);Object c=f.chamber();var g=(MoleChamberGeometry)get(c,"bounds");
            check(g.y()==-48,"deep caster and low configured Y move entire arena upward before WorldGuard volume checks");f.success();
            check(f.first.getLocation().getY()==-32 && f.first.getLocation().getY()>-60,"deep caster enters raised arena above original location");
        }
        try (Fixture f=new Fixture()) {
            when(f.world.getEnvironment()).thenReturn(World.Environment.NETHER);when(f.world.getMinHeight()).thenReturn(0);when(f.world.getMaxHeight()).thenReturn(256);
            f.activate();var g=(MoleChamberGeometry)get(f.chamber(),"bounds");
            check(g.y()==16,"default Nether arena is raised clear of bedrock floor");f.success();
            check(f.first.getLocation().getY()==32,"Nether entry uses adjusted centre");
        }
    }
    private static void assets() throws Exception {
        Path root=Path.of("src/main/resources/custom-items/pack/assets/strafesmpcore");
        var image=javax.imageio.ImageIO.read(root.resolve("textures/item/molers_dream.png").toFile());
        check(image.getWidth()==32&&image.getHeight()==32&&image.getColorModel().hasAlpha(),"texture is exactly 32x32 with alpha");
        var model=com.google.gson.JsonParser.parseString(Files.readString(root.resolve("models/item/molers_dream.json"))).getAsJsonObject();
        check(model.getAsJsonArray("elements").size()==14,"model uses 14 simple cuboids");
        check(Files.readString(root.resolve("items/molers_dream.json")).contains("strafesmpcore:item/molers_dream"),"item model uses dedicated namespace");
    }
    private static Object invoke(Object target,String name,Class<?>[] types,Object...args) throws Exception {
        Method method=target.getClass().getDeclaredMethod(name,types);method.setAccessible(true);return method.invoke(target,args);
    }
    private static void permanentConstruction() throws Exception {
        try (Fixture f = new Fixture()) {
            // A single block read or entity query would reintroduce a terrain/occupancy scan.
            when(f.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenThrow(new AssertionError("unexpected main-thread block read"));
            f.loot.add(mock(Item.class));
            f.terrain.put("100,0,100", Material.BEDROCK);
            f.terrain.put("101,0,100", Material.LAVA);
            f.terrain.put("102,0,100", Material.CHEST);
            when(f.permit.build(any(Location.class))).thenReturn(false);
            when(f.world.getWorldBorder().isInside(any(Location.class))).thenReturn(false);
            f.activate(); Object c = f.chamber(); f.success();
            check(f.live().isEmpty() && ((Map<?,?>)get(f.controller,"pending")).isEmpty(), "successful permanent room releases cast slots");
            check(((Map<?,?>)get(f.controller,"pins")).isEmpty() && ((Map<?,?>)get(f.controller,"index")).isEmpty(), "successful room releases chunk tickets and footprint tracking");
            check(f.mainWrites == 0, "terrain construction never uses Bukkit block writes");
            verify(f.world, never()).getNearbyEntities(any(BoundingBox.class));
            verify(f.permit, never()).build(any(Location.class)); checks += 2;
            var journal = (MoleChamberJournal)get(f.controller,"journal");
            var record = journal.load().get(5,TimeUnit.SECONDS).stream().filter(r -> r.id().equals(get(c,"id"))).findFirst().orElseThrow();
            check(record.format()==2 && record.original()==null && record.anchors().isEmpty(), "successful journal contains cooldown metadata without snapshots or return anchors");
            try (var files=Files.list(f.root.resolve("mole-chambers"))) { check(files.noneMatch(p -> p.toString().endsWith(".terrain.gz")), "permanent rooms never write terrain snapshots"); }
            int writes=f.writes; f.leave(); for(int i=0;i<5;i++)f.tick();
            check(f.writes==writes && f.terrain.get("100,0,100")==Material.BEDROCK, "leaving room never restores terrain or changes preserved bedrock");
            // New players may activate at the same footprint while the previous players are still underground.
            f.activate(); f.success();
            check(f.live().isEmpty(), "permanent footprints can be reused and do not exhaust room capacity");
        }
        try (Fixture f = new Fixture()) {
            when(f.permit.regionClear(any(World.class),any(MoleChamberGeometry.class))).thenReturn(false);
            f.activate();
            check(f.live().isEmpty(), "all WorldGuard-overlapping candidates reject before loading or building");
            verify(f.messages).sendWithoutPrefix(f.first,"custom-items.mole.protected",Map.of());
            verify(f.buildConstruction.constructed().getFirst(), never()).build(any(),any(),any()); checks += 2;
        }
        try (Fixture f = new Fixture()) {
            var attempts=new java.util.concurrent.atomic.AtomicInteger();
            when(f.permit.regionClear(any(World.class),any(MoleChamberGeometry.class)))
                .thenAnswer(call -> attempts.incrementAndGet()>=9);
            f.activate(); check((int)get(f.chamber(),"candidate")==9,"search reaches ninth non-overlapping WorldGuard location"); f.success();
        }
        try (Fixture f = new Fixture()) {
            f.config.set("items.molers_dream.mole.cast-seconds",5); set(f.controller,"settings",null);
            f.activate(); Object c=f.chamber(); set(c,"castReadyAt",System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
            f.waitFor(() -> get(c,"phase").toString().equals("ENTERING"));
            check(f.first.getLocation().getY()==64,"completed fast construction still waits for minimum cast time");
            set(c,"castReadyAt",System.nanoTime()-1);f.success();
        }
    }
    private static void permanentCancellation() throws Exception {
        try (Fixture f = new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            var bounds=(MoleChamberGeometry)get(c,"bounds");f.applyAsync(bounds,20);
            f.locations.put(f.second.getUniqueId(),new Location(f.world,151,64,100));f.tick();
            check(((java.util.concurrent.atomic.AtomicBoolean)get(c,"cancelBuild")).get(),"escape cancels FAWE work");
            check(!((Map<?,?>)get(f.controller,"pins")).isEmpty(),"pending FAWE flush retains its required chunk tickets");
            f.heldBuild.complete(false);f.waitFor(() -> f.live().isEmpty());
            check(((Map<?,?>)get(f.controller,"pins")).isEmpty() && f.mainWrites==0,"cancelled construction releases tickets without restoration");
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"cancelled construction consumes no cooldown");
            check(f.terrain.get(f.key(bounds.x(),bounds.y(),bounds.z()))==Material.OBSIDIAN,"partial terrain remains permanently after cancellation");
        }
        try (Fixture f = new Fixture()) {
            f.failSecond=true;f.activate();f.waitFor(() -> f.live().isEmpty() && f.first.getLocation().getY()==64);
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"partial entry returns caster without cooldown");
            check(f.mainWrites==0,"partial-entry cleanup does not restore blocks");
        }
        try (Fixture f = new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            when(f.permit.regionClear(any(World.class),any(MoleChamberGeometry.class))).thenReturn(false);
            f.heldBuild.complete(true); f.waitFor(() -> f.live().isEmpty());
            check(f.first.getLocation().getY()==64,"changed WorldGuard overlap cancels entry after build");
        }
    }
    private static void permanentRecovery() throws Exception {
        Path root;UUID owner;long expiry;
        try(Fixture f=new Fixture()) {
            root=f.root;f.activate();f.success();owner=f.first.getUniqueId();expiry=(long)f.data.get(owner).get(READY_AT);
        }
        try(Fixture f=new Fixture(root,null)) {
            check(((Map<?,?>)get(f.controller,"durableCooldowns")).get(owner).equals(expiry),"restart preserves successful player-wide cooldown");
            check(f.live().isEmpty() && ((Map<?,?>)get(f.controller,"pins")).isEmpty(),"restart does not restore or pin completed permanent rooms");
        }
        Path legacy=Files.createTempDirectory("strafe-moler-legacy-");UUID id=UUID.randomUUID(), a=UUID.randomUUID(),b=UUID.randomUUID();
        var bounds=MoleChamberGeometry.centered(100,0,100);
        var anchor=new MolerDreamController.Anchor(WORLD,100,64,100,0,0);
        var previous=new MolerDreamController.Saved(1,id,WORLD,a,b,bounds,"RESTORING",null,Map.of(a,anchor,b,anchor),42,Set.of());
        try(var journal=new MoleChamberJournal(legacy.resolve("mole-chambers"))) {
            journal.save(previous).get(5,TimeUnit.SECONDS);
        }
        Path snapshot=legacy.resolve("mole-chambers").resolve(id+".terrain.gz");Files.writeString(snapshot,"obsolete snapshot is not read");
        try(Fixture f=new Fixture(legacy,null)) {
            f.waitFor(() -> !Files.exists(snapshot));
            var records=((MoleChamberJournal)get(f.controller,"journal")).load().get(5,TimeUnit.SECONDS);
            check(records.getFirst().format()==2 && records.getFirst().anchors().size()==2,"legacy migration retains interrupted-entry anchors and removes old terrain snapshot");
            check(f.live().isEmpty() && f.mainWrites==0,"old interrupted chambers never replay terrain restoration");
        }
    }
    private static void entryHorn() throws Exception {
        String horn="minecraft:item.goat_horn.sound.5";
        try (Fixture f=new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            // Sound must originate where the moving target actually disappeared, rather than its click-time anchor.
            f.locations.put(f.second.getUniqueId(),new Location(f.world,128,64,100));
            Player boundary=f.player("Boundary",160),outside=f.player("Outside",161),oldAnchor=f.player("OldAnchor",70);
            Player diagonal=f.player("Diagonal",160),vertical=f.player("Vertical",128),above=f.player("Above",128),other=f.player("OtherWorld",128);
            f.locations.put(diagonal.getUniqueId(),new Location(f.world,160,64,132));
            f.locations.put(vertical.getUniqueId(),new Location(f.world,128,96,100));
            f.locations.put(above.getUniqueId(),new Location(f.world,128,96.01,100));
            World otherWorld=mock(World.class);f.locations.put(other.getUniqueId(),new Location(otherWorld,128,64,100));
            f.tick();
            verify(f.first,never()).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),anyFloat(),anyFloat());checks++;
            var bounds=(MoleChamberGeometry)get(c,"bounds");f.applyAsync(bounds,bounds.volume());f.heldBuild.complete(true);f.success();
            Location departure=new Location(f.world,128,64,100);
            Location casterArrival=f.first.getLocation(),targetArrival=f.second.getLocation();
            verify(f.first,times(1)).playSound(eq(casterArrival),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));
            verify(f.second,times(1)).playSound(eq(targetArrival),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));
            verify(boundary,times(1)).playSound(eq(departure),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));
            verify(vertical,times(1)).playSound(eq(departure),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));checks+=4;
            for(Player excluded:List.of(outside,oldAnchor,diagonal,above,other)) {
                verify(excluded,never()).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),anyFloat(),anyFloat());checks++;
            }
        }
        try (Fixture f=new Fixture()) {
            f.config.set("items.molers_dream.mole.center-y",48);set(f.controller,"settings",null);
            f.activate();f.success();
            check(f.first.getLocation().distanceSquared(new Location(f.world,102,64,100))<32*32,"test participants remain within origin listening radius");
            verify(f.first,times(1)).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));
            verify(f.second,times(1)).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),eq(1f),eq(1f));checks+=2;
        }
        for(boolean failFirst:List.of(false,true)) try (Fixture f=new Fixture()) {
            f.failFirst=failFirst;f.failSecond=!failFirst;f.activate();f.waitFor(() -> f.live().isEmpty());
            verify(f.first,never()).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),anyFloat(),anyFloat());
            verify(f.second,never()).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),anyFloat(),anyFloat());checks+=2;
        }
        try (Fixture f=new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            f.locations.put(f.second.getUniqueId(),new Location(f.world,151,64,100));f.tick();f.heldBuild.complete(false);f.waitFor(() -> f.live().isEmpty());
            verify(f.first,never()).playSound(any(Location.class),eq(horn),eq(SoundCategory.RECORDS),anyFloat(),anyFloat());checks++;
        }
    }
    private static void slotSwitching() throws Exception {
        try (Fixture f=new Fixture()) {
            f.activate();when(f.first.getInventory().getItemInMainHand()).thenReturn(mock(ItemStack.class));
            f.success();
            check(f.first.getLocation().getY()==0,"switching items immediately after selection still completes player cast");
            check(f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"completed cast still starts player-wide cooldown with another item held");
        }
        try (Fixture f=new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            when(f.first.getInventory().getItemInMainHand()).thenReturn(null);f.tick();
            check(!(boolean)get(c,"abortRequested") && !((java.util.concurrent.atomic.AtomicBoolean)get(c,"cancelBuild")).get(),"empty-hand slot does not cancel in-progress FAWE work");
            var bounds=(MoleChamberGeometry)get(c,"bounds");f.applyAsync(bounds,bounds.volume());f.heldBuild.complete(true);f.success();
            check(f.second.getLocation().getY()==0 && get(c,"castEffects")==null,"both participants teleport and target effects clear while caster has empty hands");
        }
        try (Fixture f=new Fixture()) {
            f.activate();Object c=f.chamber();set(c,"castReadyAt",System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
            f.waitFor(() -> get(c,"phase").toString().equals("ENTERING"));
            when(f.first.getInventory().getItemInMainHand()).thenReturn(mock(ItemStack.class));
            set(c,"castReadyAt",System.nanoTime()-1);f.success();
            check(f.first.getLocation().getY()==0,"switching after arena completion does not cancel teleport windup");
        }
        try (Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.second=f.player("Target",102);
            when(f.first.getInventory().getItemInMainHand()).thenReturn(mock(ItemStack.class));f.cast(f.first,f.second);
            check(f.live().isEmpty(),"starting a cast still requires the actual pickaxe in the main hand");
        }
        try (Fixture f=new Fixture()) {
            f.heldBuild=new CompletableFuture<>();f.activate();Object c=f.chamber();f.waitFor(() -> (boolean)get(c,"editing"));
            when(f.first.getInventory().getItemInMainHand()).thenReturn(mock(ItemStack.class));
            f.locations.put(f.second.getUniqueId(),new Location(f.world,151,64,100));f.tick();
            check((boolean)get(c,"abortRequested"),"range escape still cancels after switching items");
            f.heldBuild.complete(false);f.waitFor(() -> f.live().isEmpty());
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"range cancellation after slot switch consumes no cooldown");
        }
    }
    private static void cooldownReset() throws Exception {
        Path root; UUID owner;
        try (Fixture f=new Fixture()) {
            root=f.root;f.activate();f.success();owner=f.first.getUniqueId();
            CompletableFuture<Void> reset=f.controller.resetCooldown(f.first);f.waitFor(reset::isDone);reset.join();
            check(!f.data.get(owner).containsKey(READY_AT),"reset clears persistent player cooldown");
            check(!((Map<?,?>)get(f.controller,"durableCooldowns")).containsKey(owner),"reset clears cooldown recovered from journal");
            verify(f.first).setCooldown(new NamespacedKey("strafesmpcore","molers_dream"),0);checks++;
            var saved=((MoleChamberJournal)get(f.controller,"journal")).load().get(5,TimeUnit.SECONDS);
            check(saved.stream().noneMatch(r -> r.owner().equals(owner) && r.cooldownExpiry()>0),"reset durably clears previous chamber cooldowns");
            int builds=f.buildConstruction.constructed().size();f.leave();f.cast(f.first,f.second);f.success();
            check(f.buildConstruction.constructed().size()==builds,"reset permits immediate reuse through same controller");
            reset=f.controller.resetCooldown(f.first);f.waitFor(reset::isDone);reset.join();
        }
        try (Fixture f=new Fixture(root,null)) {
            check(!((Map<?,?>)get(f.controller,"durableCooldowns")).containsKey(owner),"reset cooldown does not return after restart");
        }
        try (Fixture f=new Fixture()) {
            f.activate();Object c=f.chamber();set(c,"castReadyAt",System.nanoTime()+TimeUnit.MINUTES.toNanos(1));
            f.waitFor(() -> get(c,"phase").toString().equals("ENTERING") && !(boolean)get(c,"saving"));
            set(c,"castReadyAt",System.nanoTime()-1);invoke(f.controller,"transfer",new Class<?>[]{c.getClass()},c);
            CompletableFuture<Void> reset=f.controller.resetCooldown(f.first);f.waitFor(reset::isDone);reset.join();
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"late successful-entry callback cannot reapply reset cooldown");
            check(!((Map<?,?>)get(f.controller,"durableCooldowns")).containsKey(f.first.getUniqueId()),"late entry save cannot resurrect in-memory reset");
        }
        try (Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.data.get(f.first.getUniqueId()).put(READY_AT,System.currentTimeMillis()+300000);
            f.controller.resetCooldown(f.first).join();
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT),"reset also clears cooldown existing only in player data");
        }
    }
    private static void cooldownResetCommand() throws Exception {
        try (Fixture f=new Fixture()) {
            Player admin=f.player("Admin",100), target=f.player("Target",102);when(admin.hasPermission("strafesmpcore.admin")).thenReturn(true);
            CustomItemsModule module=mock(CustomItemsModule.class);when(module.enabled()).thenReturn(true);
            when(module.resetMolerCooldown(any(Player.class))).thenReturn(CompletableFuture.completedFuture(null));
            var command=new cerberooz.cerberooz.strafeSMPCore.command.StrafeSMPCoreCommand(f.plugin,null,f.teams,f.messages,module);
            command.onCommand(admin,null,"strafe",new String[]{"items","resetcooldown"});f.pump();
            verify(module).resetMolerCooldown(admin);
            verify(f.messages).sendWithoutPrefix(admin,"custom-items.mole.cooldown-reset",Map.of("player","Admin"));checks+=2;
            f.bukkit.when(() -> Bukkit.getPlayerExact("Target")).thenReturn(target);
            command.onCommand(admin,null,"strafe",new String[]{"items","resetcooldown","Target"});f.pump();
            verify(module).resetMolerCooldown(target);checks++;
            var console=mock(org.bukkit.command.CommandSender.class);when(console.hasPermission("strafesmpcore.admin")).thenReturn(true);
            command.onCommand(console,null,"strafe",new String[]{"items","resetcooldown"});
            verify(f.messages).sendWithoutPrefix(console,"custom-items.mole.reset-usage");checks++;
            command.onCommand(target,null,"strafe",new String[]{"items","resetcooldown"});
            verify(f.messages).send(target,"no-permission");checks++;
            check(command.onTabComplete(admin,null,"strafe",new String[]{"items","reset"}).contains("resetcooldown"),"reset subcommand completes for admins");
            f.bukkit.when(Bukkit::getOnlinePlayers).thenReturn(List.of(admin,target));
            check(command.onTabComplete(admin,null,"strafe",new String[]{"items","resetcooldown","ta"}).equals(List.of("Target")),"target completion ignores player-name case");
            when(module.resetMolerCooldown(target)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("storage failed")));
            command.onCommand(admin,null,"strafe",new String[]{"items","resetcooldown","Target"});f.pump();
            verify(f.messages).sendWithoutPrefix(admin,"custom-items.mole.reset-failed",Map.of("player","Target"));checks++;
        }
    }
    private static void permanentTargets() throws Exception {
        for (GameMode mode : List.of(GameMode.CREATIVE, GameMode.SPECTATOR, GameMode.ADVENTURE)) {
            try (Fixture f=new Fixture()) {
                f.first=f.player("Caster",100);f.second=f.player("Target",102);when(f.first.getGameMode()).thenReturn(mode);f.cast(f.first,f.second);
                check(f.live().isEmpty(),"caster must remain in Survival");
            }
        }
        try (Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.second=f.player("Target",104);f.cast(f.first,f.second);
            check(f.live().isEmpty(),"initial targeting still requires three-block reach");
        }
        try (Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.second=f.player("Target",102);when(f.battles.canEnterSurvivalAbility(f.second)).thenReturn(false);f.cast(f.first,f.second);
            check(f.live().isEmpty(),"queued or participating players remain invalid targets");
        }
        try (Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.second=f.player("Target",102);when(f.first.hasLineOfSight(f.second)).thenReturn(false);f.cast(f.first,f.second);
            check(f.live().isEmpty(),"initial targeting still requires line of sight");
        }
        try(Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);Mob mob=f.mob(Zombie.class,102);f.cast(f.first,mob);f.success();
            check(mob.getLocation().getY()==0 && f.live().isEmpty(),"mob target enters permanent room and room tracking is released");
            verify(mob,never()).setAI(anyBoolean());checks++;
        }
    }
    private static Map<PotionEffectType, PotionEffect> potionState(LivingEntity target) {
        Map<PotionEffectType, PotionEffect> state = new HashMap<>();
        when(target.getPotionEffect(any(PotionEffectType.class))).thenAnswer(call -> state.get(call.getArgument(0)));
        when(target.addPotionEffect(any(PotionEffect.class))).thenAnswer(call -> {
            PotionEffect effect = call.getArgument(0); state.put(effect.getType(), effect); return true;
        });
        doAnswer(call -> { state.remove(call.getArgument(0)); return null; }).when(target).removePotionEffect(any(PotionEffectType.class));
        return state;
    }
    private static void castEffects() {
        LivingEntity target = mock(LivingEntity.class);
        Map<PotionEffectType, PotionEffect> state = potionState(target);
        MoleCastEffects effects = new MoleCastEffects(target);
        effects.refresh();
        check(state.size() == 2 && state.containsKey(PotionEffectType.DARKNESS) && state.containsKey(PotionEffectType.SLOWNESS), "both cast effects apply");
        check(state.values().stream().allMatch(e -> e.getAmplifier() == 0 && e.getDuration() == 60), "level one effects expire within three seconds without refresh");
        state.replaceAll((type, effect) -> new PotionEffect(type, 20, 0, false, false, true));
        effects.refresh();
        check(state.values().stream().allMatch(e -> e.getDuration() == 60), "preparation refreshes owned effects");
        effects.close(); effects.close(); effects.refresh();
        check(state.isEmpty(), "cleanup is idempotent and closed casts cannot reapply effects");
        PotionEffect existing = new PotionEffect(PotionEffectType.SLOWNESS, 600, 2);
        state.put(PotionEffectType.SLOWNESS, existing);
        effects = new MoleCastEffects(target); effects.refresh(); effects.close();
        check(state.size() == 1 && state.get(PotionEffectType.SLOWNESS) == existing, "pre-existing stronger effects survive cleanup unchanged");
        state.clear(); effects = new MoleCastEffects(target); effects.refresh();
        EntityPotionEffectEvent change = mock(EntityPotionEffectEvent.class);
        when(change.getModifiedType()).thenReturn(PotionEffectType.SLOWNESS);
        effects.changed(change);
        effects.refresh(); effects.close();
        check(state.size() == 1 && state.containsKey(PotionEffectType.SLOWNESS), "external refresh with identical properties relinquishes ownership");
        state.clear(); effects = new MoleCastEffects(target); effects.refresh();
        when(change.isCancelled()).thenReturn(true); effects.changed(change); effects.close();
        check(state.isEmpty(), "cancelled external changes do not prevent own cleanup");
        when(target.addPotionEffect(any(PotionEffect.class))).thenReturn(false);
        effects = new MoleCastEffects(target); effects.refresh(); effects.close();
        check(state.isEmpty(), "denied effect application is not owned or removed");
    }
    private static void castFeedbackAndRange() throws Exception {
        try (Fixture f = new Fixture()) {
            f.activate(); Object c = f.chamber();
            verify(f.messages).sendWithoutPrefix(f.first, "custom-items.mole.preparing", Map.of());
            verify(f.messages).sendWithoutPrefix(f.second, "custom-items.mole.target-selected", Map.of()); checks += 2;
            check((double)get(c, "tetherSquared") == 2500, "default escape radius is fifty blocks");
            f.locations.put(f.second.getUniqueId(), new Location(f.world, 150, 64, 100));
            check((boolean)invoke(f.controller, "castEligible", new Class<?>[]{c.getClass()}, c), "exactly fifty blocks remains valid");
            f.locations.put(f.second.getUniqueId(), new Location(f.world, 150.01, 64, 100));
            invoke(f.controller, "updateCast", new Class<?>[]{c.getClass()}, c);
            check(get(c, "castEffects") == null && !(boolean)get(c, "targetNotified"), "escape clears effects and target notification state");
            verify(f.messages).sendWithoutPrefix(f.second, "custom-items.mole.target-escaped", Map.of()); checks++;
            check(!f.data.get(f.first.getUniqueId()).containsKey(READY_AT), "escape does not consume cooldown");
        }
        try (Fixture f = new Fixture()) {
            f.activate(); Object c = f.chamber();
            Map<PotionEffectType, PotionEffect> effects = potionState(f.second);
            ((MoleCastEffects)get(c, "castEffects")).refresh();
            invoke(f.controller, "transfer", new Class<?>[]{c.getClass()}, c);
            check(effects.isEmpty() && get(c, "castEffects") == null, "both successful teleports immediately remove cast effects before journal completion");
            verify(f.messages, never()).sendWithoutPrefix(f.second, "custom-items.mole.target-escaped", Map.of()); checks++;
        }
        try (Fixture f = new Fixture()) {
            f.activate(); Object c = f.chamber();
            Map<PotionEffectType, PotionEffect> effects = potionState(f.second);
            ((MoleCastEffects)get(c, "castEffects")).refresh();
            f.failSecond = true; invoke(f.controller, "transfer", new Class<?>[]{c.getClass()}, c);
            check(effects.isEmpty() && get(c, "castEffects") == null, "partial teleport failure removes effects");
        }
        try (Fixture f = new Fixture()) {
            f.activate(); Object c = f.chamber();
            Map<PotionEffectType, PotionEffect> effects = potionState(f.second);
            ((MoleCastEffects)get(c, "castEffects")).refresh();
            PlayerQuitEvent quit = mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(f.second); f.controller.quit(quit);
            check(effects.isEmpty() && get(c, "castEffects") == null, "target disconnect removes effects");
        }
        try (Fixture f = new Fixture()) {
            f.activate(); Object c = f.chamber();
            Map<PotionEffectType, PotionEffect> effects = potionState(f.second);
            ((MoleCastEffects)get(c, "castEffects")).refresh(); f.controller.close();
            check(effects.isEmpty() && get(c, "castEffects") == null, "shutdown releases effects and entity reference");
        }
    }
    private static void optionalProtection() throws Exception {
        try(Fixture f=new Fixture()){
            var bridge=f.bridgeConstruction.constructed().getFirst();set(bridge,"plugin",f.plugin);
            when(bridge.permit(any(Player.class),any(Player.class))).thenCallRealMethod();
            when(bridge.mobPermit(any(Player.class),any(Mob.class))).thenCallRealMethod();
            f.first=f.player("Caster",100);f.second=f.player("Target",102);
            var permit=bridge.permit(f.first,f.second);
            check(permit!=null&&permit.valid()&&permit.pvp(f.first.getLocation())&&permit.build(new Location(f.world,100,0,100)),"absent WorldGuard permits normal wilderness use");
            when(f.world.getPVP()).thenReturn(false);check(!permit.pvp(f.first.getLocation()),"no-WorldGuard fallback still respects disabled world PvP");
            var mob=f.mob(Zombie.class,102);var mobPermit=bridge.mobPermit(f.first,mob);
            check(mobPermit!=null&&mobPermit.pvp(mob.getLocation()),"PvE fallback does not mistake disabled PvP for mob protection");
            when(f.world.getPVP()).thenReturn(true);
            when(f.plugin.getServer().getSpawnRadius()).thenReturn(16);when(f.plugin.getServer().getWorlds()).thenReturn(List.of(f.world));
            check(!permit.build(new Location(f.world,0,0,0)),"vanilla spawn build protection remains enforced without WorldGuard");
            check(permit.build(new Location(f.world,100,0,100)),"wilderness outside vanilla spawn protection stays usable");
            f.cast(f.first,f.second);f.success();check(f.first.getLocation().getY()==0,"player cast completes with real absent-WorldGuard permit");
            var broken=mock(org.bukkit.plugin.Plugin.class);when(broken.isEnabled()).thenReturn(false);
            when(Bukkit.getPluginManager().getPlugin("WorldGuard")).thenReturn(broken);
            check(!permit.valid()&&!mobPermit.valid(),"installing a protection plugin invalidates existing fallback permits");
            check(bridge.permit(f.first,f.second)==null&&bridge.mobPermit(f.first,mob)==null,"disabled installed WorldGuard never falls back to unrestricted casts");
            when(broken.isEnabled()).thenReturn(true);
            check(bridge.permit(f.first,f.second)==null,"unreadable installed WorldGuard API fails closed instead of bypassing protection");
        }
        try(Fixture f=new Fixture()) {
            var bridge=f.bridgeConstruction.constructed().getFirst();set(bridge,"plugin",f.plugin);
            f.first=f.player("Caster",100);f.second=f.player("Target",102);
            var guard=mock(org.bukkit.plugin.Plugin.class);when(guard.isEnabled()).thenReturn(true);
            when(Bukkit.getPluginManager().getPlugin("WorldGuard")).thenReturn(guard);
            // A real permit must not need the legacy point-query fields at all for cast eligibility.
            var players=bridge.new Permit(guard,null,null,f.first,f.second);
            var mobs=bridge.new Permit(guard,null,null,f.first,null,true,false);
            check(players.pvp(f.first.getLocation()) && players.pvp(f.second.getLocation()),"player casts use world PvP rather than separate WorldGuard point flags");
            check(mobs.pvp(f.first.getLocation()),"mob casts follow the same region-only WorldGuard placement policy");
            when(f.world.getPVP()).thenReturn(false);
            check(!players.pvp(f.first.getLocation()),"WorldGuard installation never bypasses world PvP being disabled");
            check(mobs.pvp(f.first.getLocation()),"disabled player PvP does not disable PvE");
            when(guard.isEnabled()).thenReturn(false);
            check(!players.pvp(f.first.getLocation()) && !mobs.pvp(f.first.getLocation()),"unavailable WorldGuard still fails closed");
        }
        try(Fixture f=new Fixture()) {
            f.first=f.player("Caster",100);f.second=f.player("ProtectedTarget",102);
            when(f.bridgeConstruction.constructed().getFirst().pvpEligible(f.second)).thenReturn(false);
            f.cast(f.first,f.second);check(f.live().isEmpty(),"PvPManager-protected players still cannot be targeted");
        }
        try(Fixture f=new Fixture()){
            when(f.permit.pvp(any(Location.class))).thenReturn(false);f.activate();
            verify(f.messages).sendWithoutPrefix(f.first,"custom-items.mole.protected", Map.of());checks++;
        }
        try(Fixture f=new Fixture()){
            var bridge=f.bridgeConstruction.constructed().getFirst();when(bridge.permit(any(Player.class),any(Player.class))).thenReturn(null);f.activate();
            verify(f.messages).sendWithoutPrefix(f.first,"custom-items.mole.protection-unavailable", Map.of());
            verify(f.messages,never()).sendWithoutPrefix(f.first,"custom-items.mole.protected", Map.of());checks+=2;
        }
    }
    private static Object get(Object object,String field){try{Field f=object.getClass().getDeclaredField(field);f.setAccessible(true);return f.get(object);}catch(Exception e){throw new AssertionError(e);}}
    private static void set(Object object,String field,Object value)throws Exception{Field f=object.getClass().getDeclaredField(field);f.setAccessible(true);f.set(object,value);}
    private static void invoke(Object object,String name)throws Exception{Method m=object.getClass().getDeclaredMethod(name);m.setAccessible(true);m.invoke(object);}
    private static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
}
