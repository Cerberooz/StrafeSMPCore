package cerberooz.cerberooz.strafeSMPCore.module;

import cerberooz.cerberooz.strafeSMPCore.battle.ArenaCellService;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import java.lang.reflect.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockPhysicsEvent;
import static org.mockito.Mockito.*;

/** Boundary/overlap regressions and zero Location allocations for profiled physics handlers. */
public final class PhysicsHotPathVerification {
    static int checks;
    public static void main(String[] args) throws Exception {
        try (var registries=mockStatic(io.papermc.paper.registry.RegistryAccess.class)) {
            var access=mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            battle(); cells(); chambers();
        }
        System.out.println("Physics hot path verification passed: " + checks + " assertions");
    }
    static void battle() throws Exception {
        BattleService service=mock(BattleService.class,CALLS_REAL_METHODS);
        Set<Object> matches=new LinkedHashSet<>(); set(service,"activeMatches",matches);
        World world=world(),other=world();
        Block block=block(world,0,70,0);
        service.onBlockPhysics(event(block));
        verify(block,never()).getLocation();
        verify(block,never()).getWorld();
        check(true,"no active match needs no world/location lookup");
        Object match=mock(Class.forName(BattleService.class.getName()+"$Match"));
        set(match,"world",world); set(match,"center",new Location(world,0,70,0)); set(match,"arenaSize",64d);
        matches.add(match);
        for(int[] p:new int[][]{{0,0},{32,32},{-32,-32},{33,0},{0,-33},{-1,17}}) {
            Block b=block(world,p[0],-200,p[1]);
            Object viaBlock=call(service,"matchAtBlock",Block.class,b);
            Object viaLocation=call(service,"matchAt",Location.class,new Location(world,p[0],-200,p[1]));
            check(viaBlock==viaLocation,"block/location arena lookup agrees at "+Arrays.toString(p));
            check((viaBlock!=null)==(Math.abs(p[0])<=32&&Math.abs(p[1])<=32),"inclusive arena boundary is preserved");
            verify(b,never()).getLocation();
        }
        check(call(service,"matchAtBlock",Block.class,block(other,0,70,0))==null,"other worlds are not an arena");
        set(match,"finished",true);
        check(call(service,"matchAtBlock",Block.class,block(world,0,70,0))==null,"finished matches do not protect blocks");
        set(match,"finished",false); set(match,"center",null);
        check(call(service,"matchAtBlock",Block.class,block(world,0,70,0))==null,"matches without a center do not protect blocks");
    }
    static void cells() throws Exception {
        ArenaCellService service=mock(ArenaCellService.class,CALLS_REAL_METHODS);
        World world=world(),other=world(); set(service,"world",world);
        Map<Long,List<Object>> index=new HashMap<>(); set(service,"chunkIndex",index);
        Block b=block(world,-1,70,-1);
        check(!eventCancelled(service,b),"empty arena registry does not freeze ordinary blocks");
        verify(b,never()).getWorld();
        Object frozen=instance(ArenaCellService.class.getName()+"$Cell"); set(frozen,"state","RESETTING");
        index.put(chunk(-1,-1),new ArrayList<>(List.of(frozen)));
        check(eventCancelled(service,b),"negative chunk coordinates locate a resetting cell");
        check(!eventCancelled(service,block(other,-1,70,-1)),"same coordinates in another world stay unaffected");
        Object active=instance(ArenaCellService.class.getName()+"$Cell"); set(active,"state","IN_USE");
        index.get(chunk(-1,-1)).add(active);
        check(!eventCancelled(service,b),"an overlapping in-use cell takes precedence over a retired grid");
        index.get(chunk(-1,-1)).remove(active);
        for(String state:List.of("CAPTURING","RECAPTURING","EDITING","DISABLED")) {
            set(frozen,"state",state); check(eventCancelled(service,b),state+" retains frozen-cell protection");
        }
        check(!eventCancelled(service,block(world,16,70,-1)),"neighboring unindexed chunks stay unaffected");
        verify(b,never()).getLocation();
    }
    static boolean eventCancelled(ArenaCellService service,Block block) {
        BlockPhysicsEvent e=event(block); service.physics(e);
        try { verify(e).setCancelled(true); return true; } catch(AssertionError ignored) { return false; }
    }
    static void chambers() throws Exception {
        MolerDreamController service=mock(MolerDreamController.class,CALLS_REAL_METHODS);
        Map<Object,Set<Object>> index=new HashMap<>(); Map<UUID,Object> live=new HashMap<>();
        set(service,"index",index); set(service,"live",live);
        World world=world(); Block b=block(world,-1,40,-1);
        check(call(service,"atBlock",Block.class,b)==null,"no chambers means no block-world lookup");
        verify(b,never()).getWorld();
        String prefix=MolerDreamController.class.getName();
        Object chamber=instance(prefix+"$Chamber"); UUID id=UUID.randomUUID(); set(chamber,"id",id);
        Class<?> geometry=Class.forName(MolerDreamController.class.getPackageName()+".MoleChamberGeometry");
        var constructor=geometry.getDeclaredConstructor(int.class,int.class,int.class); constructor.setAccessible(true);
        set(chamber,"bounds",constructor.newInstance(-16,30,-16));
        Class<?> chunkType=Class.forName(prefix+"$ChunkKey");
        var key=chunkType.getDeclaredConstructors()[0]; key.setAccessible(true);
        Set<Object> candidates=new LinkedHashSet<>(List.of(chamber));
        for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)index.put(key.newInstance(world.getUID(),x,z),candidates);
        live.put(id,chamber);
        for(String phase:List.of("BUILDING","ENTERING","RESTORING","VERIFYING","ACTIVE","AUDITING")) {
            phase(chamber,phase);
            check((boolean)call(service,"lockedBlock",Block.class,b)==!Set.of("ACTIVE","AUDITING").contains(phase),
                    "chamber protection phase preserved: "+phase);
            check(call(service,"atBlock",Block.class,b)==call(service,"at",Location.class,new Location(world,-1,40,-1)),
                    "negative coordinates agree with location lookup");
        }
        check(call(service,"atBlock",Block.class,block(world,22,40,-1))==null,"chamber maximum X remains exclusive");
        check(call(service,"atBlock",Block.class,block(world,-1,63,-1))==null,"chamber maximum Y remains exclusive");
        check(call(service,"atBlock",Block.class,block(world,-17,40,-1))==null,"blocks before the chamber remain outside");
        check(call(service,"atBlock",Block.class,block(world(),-1,40,-1))==null,"chamber lookup stays world-specific");
        Object retired=instance(prefix+"$Chamber"); set(retired,"id",UUID.randomUUID());
        set(retired,"bounds",constructor.newInstance(-16,30,-16)); phase(retired,"RESTORING");
        candidates.clear(); candidates.add(retired); candidates.add(chamber); phase(chamber,"ACTIVE");
        check(!(boolean)call(service,"lockedBlock",Block.class,b),"live active chamber beats an overlapping retired chamber");
        live.clear(); candidates.remove(chamber);
        check((boolean)call(service,"lockedBlock",Block.class,b),"retired chamber still protects its terrain during restoration");
        BlockPhysicsEvent e=event(b); service.physics(e); verify(e).setCancelled(true);
        verify(b,never()).getLocation();
    }
    static World world() { World w=mock(World.class); when(w.getUID()).thenReturn(UUID.randomUUID());return w; }
    static Block block(World world,int x,int y,int z) {
        Block b=mock(Block.class); when(b.getWorld()).thenReturn(world);when(b.getX()).thenReturn(x);
        when(b.getY()).thenReturn(y);when(b.getZ()).thenReturn(z);
        when(b.getLocation()).thenThrow(new AssertionError("physics must not allocate a Location"));return b;
    }
    static BlockPhysicsEvent event(Block b) { var e=mock(BlockPhysicsEvent.class);when(e.getBlock()).thenReturn(b);return e; }
    static long chunk(int x,int z) { return ((long)x<<32)^(z&0xffffffffL); }
    static Object instance(String name) throws Exception {var c=Class.forName(name).getDeclaredConstructor();c.setAccessible(true);return c.newInstance();}
    static void set(Object target,String name,Object value) throws Exception {var f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    static Object call(Object target,String name,Class<?> parameter,Object value) throws Exception {var m=target.getClass().getDeclaredMethod(name,parameter);m.setAccessible(true);return m.invoke(target,value);}
    @SuppressWarnings({"rawtypes","unchecked"}) static void phase(Object target,String value) throws Exception {var f=target.getClass().getDeclaredField("phase");f.setAccessible(true);f.set(target,Enum.valueOf((Class)f.getType(),value));}
    static void check(boolean okay,String text) { if(!okay)throw new AssertionError(text);checks++; }
}
