package cerberooz.cerberooz.strafeSMPCore.combatbody;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.WorldEditPlugin;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.*;
import com.sk89q.worldguard.bukkit.listener.WorldGuardEntityListener;
import com.sk89q.worldguard.protection.RegionResultSet;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.regions.GlobalProtectedRegion;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import java.util.*;
import java.util.logging.Logger;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.plugin.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.mockito.MockedStatic;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real WorldGuard spawn listener, flags and Bukkit handler dispatch; mocked platform only. */
public final class CombatBodySpawnVerification {
    private static int checks;

    public static void main(String[] args) throws Exception {
        try (Fixture f = new Fixture()) {
            RegisteredListener peer = new RegisteredListener(new Listener(){}, (listener,event) -> {},
                EventPriority.HIGH, mock(Plugin.class), false);
            CreatureSpawnEvent.getHandlerList().register(peer);
            CreatureSpawnEvent ordinary = f.event(f.other, CreatureSpawnEvent.SpawnReason.CUSTOM);
            f.fire(ordinary); check(ordinary.isCancelled(), "WorldGuard normally denies a custom mannequin spawn");
            try (var scope = f.bypass.begin()) {
                check(CreatureSpawnEvent.getHandlerList().getRegisteredListeners()[1] == peer,
                    "Other plugins keep their original order relative to WorldGuard");
                scope.track(f.body);
                CreatureSpawnEvent body = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(body); check(!body.isCancelled(), "Exact in-flight combat body bypasses mob-spawning deny");
                CreatureSpawnEvent unrelated = f.event(f.other, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(unrelated); check(unrelated.isCancelled(), "Other mannequins do not inherit the exemption");
                LivingEntity pig = mock(LivingEntity.class); when(pig.getWorld()).thenReturn(f.world); when(pig.getType()).thenReturn(EntityType.PIG);
                CreatureSpawnEvent normal = f.event(pig, CreatureSpawnEvent.SpawnReason.NATURAL);
                f.fire(normal); check(normal.isCancelled(), "Normal mobs still obey the spawn flag");
                CreatureSpawnEvent before = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM); before.setCancelled(true);
                f.fire(before); check(before.isCancelled(), "A cancellation predating WorldGuard is preserved");
                CreatureSpawnEvent natural = f.event(f.body, CreatureSpawnEvent.SpawnReason.NATURAL);
                f.fire(natural); check(natural.isCancelled(), "Only CUSTOM spawns qualify");
                f.config.activityHaltToggle = true;
                CreatureSpawnEvent halted = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(halted); check(halted.isCancelled(), "WorldGuard emergency activity halt remains effective");
                f.config.activityHaltToggle = false;
                f.worldConfig.blockCreatureSpawn.add(f.mappedType);
                CreatureSpawnEvent banned = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(banned); check(banned.isCancelled(), "World-level explicit entity bans remain effective");
                f.worldConfig.blockCreatureSpawn.clear();
                f.region.setFlag(Flags.DENY_SPAWN, Set.of(f.mappedType));
                CreatureSpawnEvent deniedType = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(deniedType); check(deniedType.isCancelled(), "Region deny-spawn remains effective");
                f.region.setFlag(Flags.DENY_SPAWN,null);
                RegisteredListener blocker = new RegisteredListener(new Listener(){}, (listener,event) -> ((CreatureSpawnEvent)event).setCancelled(true),
                    EventPriority.HIGHEST, mock(Plugin.class), false);
                CreatureSpawnEvent.getHandlerList().register(blocker);
                CreatureSpawnEvent blocked = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
                f.fire(blocked); check(blocked.isCancelled(), "Another plugin can still block the combat mannequin");
                CreatureSpawnEvent.getHandlerList().unregister(blocker);
                var virtual = mock(com.sk89q.worldguard.protection.ApplicableRegionSet.class);
                when(virtual.isVirtual()).thenReturn(true);
                when(f.query.getApplicableRegions(any())).thenReturn(virtual);
                check(!CombatBodySpawnBypass.Access.onlyMobSpawningDenied(f.guard, f.event(f.body,CreatureSpawnEvent.SpawnReason.CUSTOM)),
                    "Missing/failed region data never grants an exemption");
                when(f.query.getApplicableRegions(any())).thenThrow(new IllegalStateException("regions unavailable"));
                try {
                    CombatBodySpawnBypass.Access.onlyMobSpawningDenied(f.guard, f.event(f.body,CreatureSpawnEvent.SpawnReason.CUSTOM));
                    throw new AssertionError("Unavailable region query must not allow spawning");
                } catch (IllegalStateException expected) {
                    check(expected.getMessage().equals("regions unavailable"), "Unavailable region data cannot grant an exemption");
                }
            }
            CreatureSpawnEvent.getHandlerList().unregister(peer);
            doAnswer(call -> f.regions()).when(f.query).getApplicableRegions(any());
            CreatureSpawnEvent after = f.event(f.body, CreatureSpawnEvent.SpawnReason.CUSTOM);
            f.fire(after); check(after.isCancelled(), "Scope cleanup removes the exemption after spawn");
            try (var a=f.bypass.begin(); var b=f.bypass.begin()) {
                a.track(f.body); b.track(f.other);
                check(CreatureSpawnEvent.getHandlerList().getRegisteredListeners().length==1, "Repeated/nested spawns do not multiply WorldGuard listeners");
            }
            f.bypass.close();
            check(Arrays.asList(CreatureSpawnEvent.getHandlerList().getRegisteredListeners()).contains(f.original), "Closing restores the original WorldGuard listener");
            try(var scope=f.bypass.begin()) {scope.track(f.body);}
            HandlerList.unregisterAll(f.guard);
            f.bypass.close();
            check(CreatureSpawnEvent.getHandlerList().getRegisteredListeners().length==0, "WorldGuard disable does not resurrect removed listeners");
            try(var scope=f.bypass.begin()) {scope.track(f.body);}
            check(CreatureSpawnEvent.getHandlerList().getRegisteredListeners().length==0, "No matching listener means no global event un-cancellation");
            when(f.manager.getPlugin("WorldGuard")).thenReturn(null);
            try(var scope=f.bypass.begin()) {scope.track(f.body);}
            check(CreatureSpawnEvent.getHandlerList().getRegisteredListeners().length==0, "WorldGuard remains optional");
        }
        System.out.println("Combat mannequin spawn verification passed: "+checks+" checks (real WorldGuard listener and flag resolution)");
    }

    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin=mock(JavaPlugin.class);
        final WorldGuardPlugin guard=mock(WorldGuardPlugin.class);
        final WorldGuard api=mock(WorldGuard.class,RETURNS_DEEP_STUBS);
        final BukkitConfigurationManager config=mock(BukkitConfigurationManager.class);
        final BukkitWorldConfiguration worldConfig=mock(BukkitWorldConfiguration.class);
        final GlobalProtectedRegion region=new GlobalProtectedRegion("arena");
        final RegionQuery query=mock(RegionQuery.class);
        final World world=mock(World.class);
        final com.sk89q.worldedit.world.entity.EntityType mappedType=mock(com.sk89q.worldedit.world.entity.EntityType.class);
        final Mannequin body=mock(Mannequin.class), other=mock(Mannequin.class);
        final PluginManager manager=mock(PluginManager.class);
        final MockedStatic<Bukkit> bukkit=mockStatic(Bukkit.class);
        final MockedStatic<WorldGuard> global=mockStatic(WorldGuard.class);
        final MockedStatic<WorldGuardPlugin> guards=mockStatic(WorldGuardPlugin.class);
        final MockedStatic<WorldEditPlugin> worldEdit=mockStatic(WorldEditPlugin.class);
        final MockedStatic<BukkitAdapter> adapter;
        final CombatBodySpawnBypass bypass;
        final RegisteredListener original;
        Fixture() {
            worldEdit.when(WorldEditPlugin::getInstance).thenReturn(mock(WorldEditPlugin.class));
            adapter=mockStatic(BukkitAdapter.class);
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            when(manager.getPlugin("WorldGuard")).thenReturn(guard);
            when(guard.isEnabled()).thenReturn(true); when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(Logger.getLogger("CombatBodySpawnVerification"));
            guards.when(WorldGuardPlugin::inst).thenReturn(guard); global.when(WorldGuard::getInstance).thenReturn(api);
            when(guard.getConfigManager()).thenReturn(config); when(config.get("world")).thenReturn(worldConfig);
            config.useRegionsCreatureSpawnEvent=true;worldConfig.useRegions=true;worldConfig.blockPluginSpawning=true;
            worldConfig.blockCreatureSpawn=new HashSet<>();
            when(world.getName()).thenReturn("world");
            for(Mannequin entity:List.of(body,other)) {when(entity.getWorld()).thenReturn(world);when(entity.getType()).thenReturn(EntityType.MANNEQUIN);}
            adapter.when(()->BukkitAdapter.adapt(any(EntityType.class))).thenReturn(mappedType);
            var weWorld=mock(com.sk89q.worldedit.world.World.class);
            adapter.when(()->BukkitAdapter.adapt(any(Location.class))).thenReturn(new com.sk89q.worldedit.util.Location(weWorld,Vector3.at(0,70,0)));
            when(api.getPlatform().getRegionContainer().createQuery()).thenReturn(query);
            when(query.getApplicableRegions(any())).thenAnswer(call->regions());
            region.setFlag(Flags.MOB_SPAWNING,StateFlag.State.DENY);
            WorldGuardEntityListener listener=new WorldGuardEntityListener(guard);
            original=new RegisteredListener(listener,(ignored,event)->listener.onCreatureSpawn((CreatureSpawnEvent)event),EventPriority.HIGH,guard,true);
            CreatureSpawnEvent.getHandlerList().register(original);
            bypass=new CombatBodySpawnBypass(plugin);
        }
        RegionResultSet regions(){return new RegionResultSet(new LinkedHashSet<>(List.of(region)),null);}
        CreatureSpawnEvent event(LivingEntity entity,CreatureSpawnEvent.SpawnReason reason){
            when(entity.getLocation()).thenReturn(new Location(world,0,70,0));
            return new CreatureSpawnEvent(entity,reason);
        }
        void fire(CreatureSpawnEvent event) throws EventException {
            for(RegisteredListener handler:CreatureSpawnEvent.getHandlerList().getRegisteredListeners())handler.callEvent(event);
        }
        public void close(){bypass.close();HandlerList.unregisterAll(guard);adapter.close();worldEdit.close();guards.close();global.close();bukkit.close();}
    }
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);checks++;}
}
