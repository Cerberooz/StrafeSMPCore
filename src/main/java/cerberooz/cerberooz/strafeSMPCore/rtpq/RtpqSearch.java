package cerberooz.cerberooz.strafeSMPCore.rtpq;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.*;

/** Tick-budgeted shared search, with async chunk loading and bounded region-constrained retries. */
final class RtpqSearch implements AutoCloseable {
    private final RtpqModule module;
    final RtpqZone zone;
    final List<UUID> players;
    private final Consumer<List<Location>> done;
    private final Map<String,Chunk> tickets=new HashMap<>();
    private final List<Location> landings=new ArrayList<>();
    private World world;
    private RtpqZone.Target target;
    private RtpqRegions.Area area;
    private Location center;
    private int attempts,nearbyAttempts;
    private boolean loading,closed;
    private final long deadline=System.nanoTime()+60_000_000_000L;
    RtpqSearch(RtpqModule module,RtpqZone zone,List<UUID> players,Consumer<List<Location>> done){this.module=module;this.zone=zone;this.players=List.copyOf(players);this.done=done;}
    void step() {
        if(closed||loading)return;
        if(System.nanoTime()>deadline){finish(List.of());return;}
        if(center==null) {
            if(attempts++>=48){finish(List.of());return;}
            target=zone.targets().get(ThreadLocalRandom.current().nextInt(zone.targets().size()));world=Bukkit.getWorld(target.world());if(world==null)return;
            area=RtpqRegions.resolve(world,target,Bukkit.getPluginManager().isPluginEnabled("WorldGuard"));if(area==null)return;
            var rect=area.sampling().get(ThreadLocalRandom.current().nextInt(area.sampling().size()));
            int x=ThreadLocalRandom.current().nextInt(rect.minX(),rect.maxX()+1),z=ThreadLocalRandom.current().nextInt(rect.minZ(),rect.maxZ()+1);
            if(module.inQueueArea(new Location(world,x+.5,world.getMinHeight(),z+.5),true))return;
            column(world,x,z,landing->{if(landing!=null){center=landing;landings.add(landing);}});
        } else {
            if(landings.size()>=players.size()){finish(List.copyOf(landings));return;}
            int radius=module.scatterRadius();
            if(nearbyAttempts++>=Math.max(128,players.size()*16)){finish(List.of());return;}
            int x=ThreadLocalRandom.current().nextInt(Math.max(target.minX(),center.getBlockX()-radius),Math.min(target.maxX(),center.getBlockX()+radius)+1),
                z=ThreadLocalRandom.current().nextInt(Math.max(target.minZ(),center.getBlockZ()-radius),Math.min(target.maxZ(),center.getBlockZ()+radius)+1);
            if(!target.bounds(x,z)||landings.stream().anyMatch(l->l.getBlockX()==x&&l.getBlockZ()==z))return;
            column(world,x,z,landing->{if(landing!=null&&Math.abs(landing.getY()-center.getY())<=12)landings.add(landing);});
        }
    }
    private void column(World selected,int x,int z,Consumer<Location> result) {
        if(!selected.getWorldBorder().isInside(new Location(selected,x+.5,selected.getSeaLevel(),z+.5)))return;
        String key=selected.getUID()+":"+(x>>4)+":"+(z>>4);
        if(tickets.containsKey(key)){result.accept(surface(selected,x,z));return;}
        if(tickets.size()>=64){finish(List.of());return;}
        loading=true;
        selected.getChunkAtAsync(x>>4,z>>4,true).orTimeout(15,java.util.concurrent.TimeUnit.SECONDS).whenComplete((chunk,error)->module.main(()->{
            loading=false;if(closed)return;
            if(error!=null||chunk==null){result.accept(null);return;}
            chunk.addPluginChunkTicket(module.plugin());tickets.put(key,chunk);
            result.accept(surface(selected,x,z));
        }));
    }
    Location surface(World selected,int x,int z) {
        int highest=selected.getHighestBlockYAt(x,z,HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if(selected.getEnvironment()==World.Environment.NETHER)highest=Math.min(highest,120);
        for(int y=Math.min(highest,selected.getMaxHeight()-3);y>=Math.max(selected.getMinHeight(),highest-96);y--) {
            Block ground=selected.getBlockAt(x,y,z);
            if(ground.isLiquid())return null;
            if(!ground.getType().isSolid()||tree(ground.getType()))continue;
            Block feet=selected.getBlockAt(x,y+1,z),head=selected.getBlockAt(x,y+2,z);
            if(unsafe(ground)||!feet.isPassable()||!head.isPassable()||unsafe(feet)||unsafe(head))return null;
            Location landing=new Location(selected,x+.5,y+1.05,z+.5);
            if(!area.permits(x,y+1,z)||!area.permits(x,y+2,z)||module.inQueueArea(landing,false))return null;
            return landing;
        }
        return null;
    }
    static boolean unsafe(Block block) {
        if(block.isLiquid()||block.getBlockData() instanceof Waterlogged water&&water.isWaterlogged())return true;
        return switch(block.getType()) {
            case WATER,LAVA,FIRE,SOUL_FIRE,CACTUS,MAGMA_BLOCK,POWDER_SNOW,CAMPFIRE,SOUL_CAMPFIRE,SWEET_BERRY_BUSH,WITHER_ROSE,POINTED_DRIPSTONE->true;
            default->false;
        };
    }
    private static boolean tree(Material type){String name=type.name();return name.endsWith("_LEAVES")||name.endsWith("_LOG")||name.endsWith("_WOOD")||name.endsWith("_STEM")||name.endsWith("_HYPHAE");}
    boolean valid(Location location) {
        if(location.getWorld()!=world||!target.bounds(location.getBlockX(),location.getBlockZ())||!world.isChunkLoaded(location.getBlockX()>>4,location.getBlockZ()>>4))return false;
        Block feet=world.getBlockAt(location.getBlockX(),location.getBlockY(),location.getBlockZ()),head=feet.getRelative(0,1,0),floor=feet.getRelative(0,-1,0);
        return world.getWorldBorder().isInside(location)&&floor.getType().isSolid()&&!unsafe(floor)&&feet.isPassable()&&head.isPassable()&&!unsafe(feet)&&!unsafe(head)&&area.permits(feet.getX(),feet.getY(),feet.getZ())&&area.permits(head.getX(),head.getY(),head.getZ());
    }
    private void finish(List<Location> result){if(closed)return;done.accept(result);}
    @Override public void close(){if(closed)return;closed=true;for(Chunk chunk:tickets.values())chunk.removePluginChunkTicket(module.plugin());tickets.clear();}
}
