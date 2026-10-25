package cerberooz.cerberooz.strafeSMPCore.recipes;

import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.*;
import org.bukkit.inventory.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;

/** Loaded stands only, bounded work per tick, with every input revalidated before committing. */
final class RecipeBrewing implements Listener,AutoCloseable {
    private final JavaPlugin plugin;
    private final RecipeEngine engine;
    private final Map<Key,Job> stands=new LinkedHashMap<>();
    private final LinkedHashMap<ChunkKey,Chunk> discovery=new LinkedHashMap<>();
    private final Map<ChunkKey,Set<Key>> standsByChunk=new HashMap<>();
    private final LinkedHashSet<Key> roundRobin=new LinkedHashSet<>();
    private final ArrayDeque<World> seedWorlds=new ArrayDeque<>();
    private Chunk[] seedChunks;
    private int seedOffset;
    private BukkitTask task;
    private BrewEvent committing;
    private BrewingStandFuelEvent fuelling;
    private long generation;
    private boolean closed;
    RecipeBrewing(JavaPlugin plugin,RecipeEngine engine) {
        this.plugin=plugin;
        this.engine=engine;
    }
    void changed() {
        generation++;
        resetJobs();
        clearTracking();
        if(closed||!engine.hasBrewing()) {
            stopWatching();
            return;
        }
        if(task==null) {
            Bukkit.getPluginManager().registerEvents(this,plugin);
            task=Bukkit.getScheduler().runTaskTimer(plugin,this::tick,1,1);
        }
        seedWorlds.addAll(Bukkit.getWorlds());
    }
    private void clearTracking() {
        stands.clear();discovery.clear();standsByChunk.clear();roundRobin.clear();
        seedWorlds.clear();seedChunks=null;seedOffset=0;
    }
    private void seedDiscovery() {
        if(discovery.size()>=64)return;
        if(seedChunks==null&&!seedWorlds.isEmpty()) {
            World world=seedWorlds.remove();
            if(Bukkit.getWorld(world.getUID())!=world)return;
            // Take one world's loaded-chunk snapshot at a time; queue work in bounded batches.
            seedChunks=world.getLoadedChunks();seedOffset=0;
        }
        if(seedChunks==null)return;
        int budget=Math.min(32,64-discovery.size());
        for(int i=0;i<budget&&seedOffset<seedChunks.length;i++) {
            Chunk chunk=seedChunks[seedOffset++];
            if(chunk.isLoaded())discover(chunk);
        }
        if(seedOffset>=seedChunks.length){seedChunks=null;seedOffset=0;}
    }
    private void resetJobs() {
        for(var entry:stands.entrySet()) {
            if(entry.getValue()==null)continue;
            BrewingStand stand=stand(entry.getKey());
            if(stand!=null){stand.setBrewingTime(0);stand.update(false,false);}
        }
    }
    private void stopWatching() {
        if(task!=null){task.cancel();task=null;}
        HandlerList.unregisterAll(this);
    }
    private void discover(Chunk chunk){if(discovery.size()<10000)discovery.putIfAbsent(ChunkKey.of(chunk),chunk);}
    private void track(Inventory inventory) {if(inventory instanceof BrewerInventory brewer&&engine.hasBrewing()){BrewingStand holder=brewer.getHolder();if(holder!=null)track(holder);}}
    private void track(BrewingStand stand) {Key key=Key.of(stand.getBlock());if(stands.size()<10000&&!stands.containsKey(key)){stands.put(key,null);roundRobin.add(key);standsByChunk.computeIfAbsent(key.chunk(),ignored->new HashSet<>()).add(key);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void open(InventoryOpenEvent event){track(event.getInventory());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void move(InventoryMoveItemEvent event){track(event.getSource());track(event.getDestination());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void interact(PlayerInteractEvent event){if(engine.hasBrewing()&&event.getClickedBlock()!=null&&event.getClickedBlock().getType()==Material.BREWING_STAND&&event.getClickedBlock().getState(false) instanceof BrewingStand stand)track(stand);}
    @EventHandler public void load(ChunkLoadEvent event){if(engine.hasBrewing())discover(event.getChunk());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void unload(ChunkUnloadEvent event){
        ChunkKey chunkKey=ChunkKey.of(event.getChunk());
        Set<Key> keys=standsByChunk.remove(chunkKey);
        if(keys!=null)for(Key key:keys){
            if(stands.remove(key)!=null){BrewingStand stand=stand(key);if(stand!=null){stand.setBrewingTime(0);stand.update(false,false);}}
            roundRobin.remove(key);
        }
        discovery.remove(chunkKey);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void fuel(BrewingStandFuelEvent event){if(engine.hasBrewing()&&event!=fuelling&&engine.brewingResults(event.getBlock().getWorld(),((BrewingStand)event.getBlock().getState(false)).getInventory()).stream().anyMatch(Objects::nonNull))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void brew(BrewEvent event){if(event!=committing&&engine.hasBrewing()&&engine.brewingResults(event.getBlock().getWorld(),event.getContents()).stream().anyMatch(Objects::nonNull))event.setCancelled(true);}
    private void tick() {
        if(closed||!engine.hasBrewing())return;
        seedDiscovery();
        for(int i=0;i<4&&!discovery.isEmpty();i++){var entry=discovery.pollFirstEntry();Chunk chunk=entry.getValue();if(chunk.isLoaded())for(BlockState state:chunk.getTileEntities())if(state instanceof BrewingStand stand)track(stand);}
        if(stands.isEmpty())return;
        long tickGeneration=generation;
        int budget=Math.min(64,roundRobin.size());
        for(int i=0;i<budget;i++) {
            if(closed||generation!=tickGeneration||roundRobin.isEmpty())return;
            Key key=roundRobin.removeFirst();if(!stands.containsKey(key))continue;
            process(key);
            if(closed||generation!=tickGeneration)return;
            if(stands.containsKey(key))roundRobin.add(key);
        }
    }
    private BrewingStand stand(Key key){World world=Bukkit.getWorld(key.world);if(world==null||!world.isChunkLoaded(key.x>>4,key.z>>4))return null;BlockState state=world.getBlockAt(key.x,key.y,key.z).getState(false);return state instanceof BrewingStand stand?stand:null;}
    private void process(Key key) {
        long currentGeneration=generation;
        BrewingStand stand=stand(key);if(stand==null){stands.remove(key);Set<Key> keys=standsByChunk.get(key.chunk());if(keys!=null){keys.remove(key);if(keys.isEmpty())standsByChunk.remove(key.chunk());}return;}
        BrewerInventory inventory=stand.getInventory();List<RecipeDefinition> definitions=engine.brewingResults(stand.getWorld(),inventory);
        if(definitions.stream().noneMatch(Objects::nonNull)){if(stands.get(key)!=null){stand.setBrewingTime(0);stand.update(false,false);stands.put(key,null);}return;}
        Job job=stands.get(key);ItemStack[] inputs=new ItemStack[4];for(int i=0;i<4;i++){ItemStack item=inventory.getItem(i);inputs[i]=item==null?null:item.clone();}
        int tick=Bukkit.getCurrentTick();
        if(job==null||!Arrays.equals(job.inputs,inputs)) {
            int duration=definitions.stream().filter(Objects::nonNull).mapToInt(RecipeDefinition::cookingTicks).max().orElse(200);
            job=new Job(inputs,tick+duration);stands.put(key,job);
        }
        // Keep the native cycle away from completion; BrewEvent also fails closed for custom batches.
        stand.setBrewingTime(72000);stand.update(false,false);
        if(stand.getFuelLevel()<1) {
            int duration=definitions.stream().filter(Objects::nonNull).mapToInt(RecipeDefinition::cookingTicks).max().orElse(200);
            job=new Job(inputs,tick+duration);stands.put(key,job);
            ItemStack fuel=inventory.getFuel();if(fuel==null||fuel.getType()!=Material.BLAZE_POWDER||engine.isCustomItem(fuel))return;
            fuel=fuel.clone();BrewingStandFuelEvent fuelEvent=new BrewingStandFuelEvent(stand.getBlock(),fuel.clone(),20);
            try{fuelling=fuelEvent;Bukkit.getPluginManager().callEvent(fuelEvent);}finally{fuelling=null;}
            if(closed||generation!=currentGeneration||!stands.containsKey(key))return;
            ItemStack currentFuel=inventory.getFuel();
            if(fuelEvent.isCancelled()||fuelEvent.getFuelPower()<1||!Objects.equals(currentFuel,fuel)||stand.getBlock().getType()!=Material.BREWING_STAND)return;
            if(fuelEvent.isConsuming()){ItemStack next=fuel.clone();next.setAmount(next.getAmount()-1);inventory.setFuel(next.getAmount()==0?null:next);}
            stand.setFuelLevel(Math.min(20,fuelEvent.getFuelPower()));stand.update(false,false);
            // Fuel-less waiting does not count toward a completed brewing cycle.
            job=new Job(inputs,tick+duration);stands.put(key,job);
        }
        if(tick-job.deadline<0)return;
        List<ItemStack> results=new ArrayList<>(3);for(int slot=0;slot<3;slot++)results.add(definitions.get(slot)==null?inputs[slot]:definitions.get(slot).result());
        BrewEvent event=new BrewEvent(stand.getBlock(),inventory,results,stand.getFuelLevel());
        try{committing=event;Bukkit.getPluginManager().callEvent(event);}finally{committing=null;}
        if(closed||generation!=currentGeneration||!stands.containsKey(key))return;
        boolean unchanged=stand.getBlock().getType()==Material.BREWING_STAND&&stand.getFuelLevel()>0;
        for(int slot=0;slot<4;slot++)unchanged&=Objects.equals(inputs[slot],inventory.getItem(slot));
        if(results.size()!=3)unchanged=false;
        else for(int slot=0;slot<3;slot++)if(definitions.get(slot)!=null)unchanged&=Objects.equals(results.get(slot),definitions.get(slot).result());
        if(event.isCancelled()||!unchanged){stands.put(key,new Job(inputs,tick+20));return;}
        // Everything below is one server-thread transaction, with no scheduled continuation between consume and output.
        for(int slot=0;slot<3;slot++)if(definitions.get(slot)!=null)inventory.setItem(slot,definitions.get(slot).result());
        ItemStack reagent=inventory.getIngredient().clone();reagent.setAmount(reagent.getAmount()-1);inventory.setIngredient(reagent.getAmount()==0?null:reagent);
        stand.setFuelLevel(Math.max(0,stand.getFuelLevel()-1));stand.setBrewingTime(0);stand.update(false,false);stands.put(key,null);
    }
    @Override public void close(){closed=true;generation++;stopWatching();resetJobs();clearTracking();}
    private record Key(UUID world,int x,int y,int z){static Key of(Block block){return new Key(block.getWorld().getUID(),block.getX(),block.getY(),block.getZ());}ChunkKey chunk(){return new ChunkKey(world,x>>4,z>>4);}}
    private record ChunkKey(UUID world,int x,int z){static ChunkKey of(Chunk chunk){return new ChunkKey(chunk.getWorld().getUID(),chunk.getX(),chunk.getZ());}}
    private record Job(ItemStack[] inputs,int deadline){}
}

