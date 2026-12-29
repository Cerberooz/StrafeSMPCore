package cerberooz.cerberooz.strafeSMPCore.region;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.WorldEditPlugin;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.RegionResultSet;
import com.sk89q.worldguard.protection.flags.BooleanFlag;
import com.sk89q.worldguard.protection.flags.registry.SimpleFlagRegistry;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.logging.Logger;

import static org.mockito.Mockito.*;

/** Real WorldGuard flag priority/inheritance; mock only the platform and world. */
final class RegionFlagsVerification {
    private static int assertions;

    static int run() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("RegionFlagsVerification"));
        WorldGuard api = mock(WorldGuard.class, RETURNS_DEEP_STUBS);
        SimpleFlagRegistry registry = new SimpleFlagRegistry();
        RegionQuery query = mock(RegionQuery.class);
        var weWorld = mock(com.sk89q.worldedit.world.World.class);
        World world = mock(World.class);
        Block source = block(world, 0), target = block(world, 1);
        when(source.getType()).thenReturn(Material.WATER);
        try (var guard = mockStatic(WorldGuard.class); var we = mockStatic(WorldEditPlugin.class)) {
            we.when(WorldEditPlugin::getInstance).thenReturn(mock(WorldEditPlugin.class));
            try (var adapter = mockStatic(BukkitAdapter.class)) {
                guard.when(WorldGuard::getInstance).thenReturn(api);
                when(api.getFlagRegistry()).thenReturn(registry);
                when(api.getPlatform().getRegionContainer().createQuery()).thenReturn(query);
                adapter.when(() -> BukkitAdapter.adapt(any(Location.class))).thenAnswer(call -> {
                    Location at = call.getArgument(0);
                    return new com.sk89q.worldedit.util.Location(weWorld, Vector3.at(at.getX(), at.getY(), at.getZ()));
                });
                RegionFlags flags = RegionFlags.register(plugin);
                BooleanFlag water = (BooleanFlag) registry.get("water-griefing"), tnt = (BooleanFlag) registry.get("tnt-block-break");
                var decay = (RegionFlags.DecayFlag) registry.get("player-build-decay");
                check(water != null && tnt != null && water.getDefault() == null && tnt.getDefault() == null,
                        "Flags register with no global default or RegionPlus opt-in requirement");
                when(query.getApplicableRegions(any())).thenReturn(result());
                check(flags.waterGriefing(target) == null && !flags.tntProtected(target), "Unset flags add no restrictions");
                check(flags.decaySeconds(target) == 0 && decay.unmarshal(false) == 0
                        && decay.unmarshal(300) == 300 && decay.unmarshal("true") == null
                        && Boolean.FALSE.equals(decay.marshal(0)) && decay.unmarshal(decay.marshal(300)) == 300,
                        "Decay accepts seconds and false, rejecting ambiguous true");
                ProtectedRegion low = region("low"), high = region("high");
                low.setFlag(water, false); high.setFlag(water, true); high.setPriority(10);
                low.setFlag(tnt, true); high.setFlag(tnt, false);
                low.setFlag(decay, 300); high.setFlag(decay, 0);
                when(query.getApplicableRegions(any())).thenReturn(result(low, high));
                check(Boolean.TRUE.equals(flags.waterGriefing(target)) && !flags.tntProtected(target),
                        "Higher-priority flag values override lower-priority regions");
                check(flags.decaySeconds(target) == 0, "Higher-priority false disables inherited decay");
                high.setFlag(decay, 60);
                check(flags.decaySeconds(target) == 60, "Higher-priority decay duration wins");
                high.setParent(low); high.setFlag(water, null); high.setFlag(tnt, null);
                check(Boolean.FALSE.equals(flags.waterGriefing(target)) && flags.tntProtected(target), "Flags inherit from parent regions");
                high.setParent(null); high.setPriority(0); high.setFlag(water, true); high.setFlag(tnt, false);
                high.setFlag(decay, 0);
                check(Boolean.FALSE.equals(flags.waterGriefing(target)) && flags.tntProtected(target),
                        "Equal-priority conflicts use the restrictive value");
                check(flags.decaySeconds(target) == 0, "Decay disable wins equal-priority conflicts");
                when(query.getApplicableRegions(any())).thenAnswer(call -> {
                    com.sk89q.worldedit.util.Location at = call.getArgument(0);
                    return at.x() == 0 ? result(high) : result(low);
                });
                BlockFromToEvent flow = new BlockFromToEvent(source, target);
                flags.flow(flow);
                check(flow.isCancelled(), "Water is blocked at the destination even when allowed at its source");
                doReturn(result(high)).when(query).getApplicableRegions(any());
                flow = new BlockFromToEvent(source, target); flags.flow(flow);
                check(!flow.isCancelled(), "Explicit true permits water in an ordinary WorldGuard region");
                flow.setCancelled(true); flags.flow(flow);
                check(flow.isCancelled(), "Custom flags never undo a prior cancellation");
                when(source.getType()).thenReturn(Material.LAVA);
                flow = new BlockFromToEvent(source, target); flags.flow(flow);
                check(!flow.isCancelled(), "Water flag does not restrict lava");
                doReturn(result(low)).when(query).getApplicableRegions(any());
                checkExplosion(flags, mock(TNTPrimed.class), target, true, "TNT loses only protected blocks");
                checkExplosion(flags, mock(ExplosiveMinecart.class), target, true, "TNT minecarts use the same flag");
                checkExplosion(flags, mock(Creeper.class), target, false, "TNT flag leaves creeper explosions alone");
                RegionFlags again = RegionFlags.register(plugin);
                check(registry.get("water-griefing") == water && again.tntProtected(target), "Re-registration reuses compatible registry flags");
            }
        } catch (Exception error) { throw new AssertionError(error); }
        return assertions;
    }

    private static void checkExplosion(RegionFlags flags, org.bukkit.entity.Entity entity, Block target, boolean removed, String message) {
        EntityExplodeEvent event = mock(EntityExplodeEvent.class);
        when(event.getEntity()).thenReturn(entity);
        var blocks = new ArrayList<>(List.of(target));
        when(event.blockList()).thenReturn(blocks);
        flags.explosion(event);
        check(blocks.isEmpty() == removed, message);
        verify(event, never()).setCancelled(anyBoolean());
    }

    private static Block block(World world, int x) {
        Block block = mock(Block.class);
        when(block.getLocation()).thenReturn(new Location(world, x, 70, 0));
        return block;
    }
    private static ProtectedRegion region(String id) { return new ProtectedCuboidRegion(id, BlockVector3.at(-10, 0, -10), BlockVector3.at(10, 100, 10)); }
    private static RegionResultSet result(ProtectedRegion... regions) { return new RegionResultSet(new LinkedHashSet<>(List.of(regions)), null); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); assertions++; }
}
