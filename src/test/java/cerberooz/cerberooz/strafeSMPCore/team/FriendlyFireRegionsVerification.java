package cerberooz.cerberooz.strafeSMPCore.team;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.bukkit.WorldEditPlugin;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.math.Vector3;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.RegionResultSet;
import com.sk89q.worldguard.domains.Association;
import com.sk89q.worldguard.protection.flags.RegionGroup;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.flags.registry.SimpleFlagRegistry;
import com.sk89q.worldguard.protection.regions.GlobalProtectedRegion;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.logging.Logger;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real WorldGuard registry/flag resolution, mocked platform and Bukkit only. */
public final class FriendlyFireRegionsVerification {
    private static int assertions;

    private static final class Fixture implements AutoCloseable {
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final WorldGuardPlugin dependency = mock(WorldGuardPlugin.class);
        final WorldGuard api = mock(WorldGuard.class, RETURNS_DEEP_STUBS);
        final SimpleFlagRegistry registry = new SimpleFlagRegistry();
        final RegionQuery query = mock(RegionQuery.class);
        final World world = mock(World.class);
        final Player a = mock(Player.class), b = mock(Player.class);
        final LocalPlayer subjectA = mock(LocalPlayer.class), subjectB = mock(LocalPlayer.class);
        final PluginManager manager = mock(PluginManager.class);
        final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        final MockedStatic<WorldGuard> guard = mockStatic(WorldGuard.class);
        final MockedStatic<WorldEditPlugin> worldEdit = mockStatic(WorldEditPlugin.class);
        final MockedStatic<BukkitAdapter> adapter;
        ApplicableRegionSet atA = result(), atB = result();

        Fixture() {
            WorldEditPlugin we = mock(WorldEditPlugin.class);
            worldEdit.when(WorldEditPlugin::getInstance).thenReturn(we);
            adapter = mockStatic(BukkitAdapter.class);
            when(plugin.isEnabled()).thenReturn(true); when(dependency.isEnabled()).thenReturn(true);
            when(plugin.getLogger()).thenReturn(Logger.getLogger("FriendlyFireRegionVerification"));
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            when(manager.getPlugin("WorldGuard")).thenReturn(dependency);
            guard.when(WorldGuard::getInstance).thenReturn(api);
            when(api.getFlagRegistry()).thenReturn(registry);
            when(api.getPlatform().getRegionContainer().createQuery()).thenReturn(query);
            when(a.getLocation()).thenAnswer(call -> new Location(world, 0, 70, 0));
            when(b.getLocation()).thenAnswer(call -> new Location(world, 4, 70, 0));
            when(dependency.wrapPlayer(a)).thenReturn(subjectA); when(dependency.wrapPlayer(b)).thenReturn(subjectB);
            when(subjectA.getAssociation(anyList())).thenReturn(Association.NON_MEMBER);
            when(subjectB.getAssociation(anyList())).thenReturn(Association.NON_MEMBER);
            var weWorld = mock(com.sk89q.worldedit.world.World.class);
            adapter.when(() -> BukkitAdapter.adapt(any(Location.class))).thenAnswer(call -> {
                Location at = call.getArgument(0);
                return new com.sk89q.worldedit.util.Location(weWorld, Vector3.at(at.getX(), at.getY(), at.getZ()));
            });
            when(query.getApplicableRegions(any())).thenAnswer(call -> {
                com.sk89q.worldedit.util.Location at = call.getArgument(0);
                return at.x() == 0 ? atA : atB;
            });
        }

        FriendlyFireRegions register() { return FriendlyFireRegions.register(plugin); }
        StateFlag flag() { return (StateFlag) registry.get(FriendlyFireRegions.FLAG_NAME); }
        ProtectedRegion arena(String id) {
            ProtectedRegion region = new ProtectedCuboidRegion(id, BlockVector3.at(-10, 0, -10), BlockVector3.at(10, 100, 10));
            region.setFlag(flag(), StateFlag.State.ALLOW); return region;
        }
        void together(ProtectedRegion... regions) { atA = result(regions); atB = result(regions); }
        @Override public void close() { adapter.close(); worldEdit.close(); guard.close(); bukkit.close(); }
    }

    public static void main(String[] args) throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.manager.getPlugin("WorldGuard")).thenReturn(null);
            clearInvocations(f.api);
            expect(!f.register().allows(f.a, f.b), "absent WorldGuard keeps protection");
            verifyNoInteractions(f.api); assertions++;
            // Load the public bridge with ALL WorldGuard/WorldEdit classes unavailable.
            // This catches accidental optional-API references outside the isolated adapter.
            ClassLoader isolated = new ClassLoader(FriendlyFireRegions.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("com.sk89q.worldguard.") || name.startsWith("com.sk89q.worldedit."))
                        throw new ClassNotFoundException(name);
                    if (!name.startsWith(FriendlyFireRegions.class.getName())) return super.loadClass(name, resolve);
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        try (var bytes = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                            if (bytes == null) throw new ClassNotFoundException(name);
                            byte[] code = bytes.readAllBytes(); loaded = defineClass(name, code, 0, code.length);
                        } catch (java.io.IOException error) { throw new ClassNotFoundException(name, error); }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            };
            Class<?> bridge = Class.forName(FriendlyFireRegions.class.getName(), true, isolated);
            Object absent = bridge.getMethod("register", JavaPlugin.class).invoke(null, f.plugin);
            expect(Boolean.FALSE.equals(bridge.getMethod("allows", Player.class, Player.class).invoke(absent, f.a, f.b)),
                "optional bridge runs even when WorldGuard/WorldEdit API classes cannot load");
        }
        try (Fixture f = new Fixture()) {
            FriendlyFireRegions policy = f.register();
            expect(f.flag() != null && f.flag().getDefault() == null, "onLoad registers opt-in flag");
            expect(!policy.allows(f.a, f.b), "unset flag never bypasses");
            ProtectedRegion arena = f.arena("arena"); f.together(arena);
            expect(policy.allows(f.a, f.b) && policy.allows(f.b, f.a), "common allowed arena enables both directions");
            expect(!policy.allows(f.a, null), "unknown/offline source cannot bypass");
            arena.setFlag(f.flag(), StateFlag.State.DENY);
            expect(!policy.allows(f.a, f.b), "deny immediately restores protection without local cache");
            arena.setFlag(f.flag(), StateFlag.State.ALLOW); f.atB = result();
            expect(!policy.allows(f.a, f.b), "one player outside cannot bypass");
            f.atB = result(f.arena("other"));
            expect(!policy.allows(f.a, f.b), "separate allowed regions cannot enable cross-arena attacks");
            f.together(arena); when(f.b.getLocation()).thenReturn(new Location(mock(World.class), 4, 70, 0));
            expect(!policy.allows(f.a, f.b), "same region names in different worlds cannot bypass");
        }
        try (Fixture f = new Fixture()) {
            FriendlyFireRegions policy = f.register();
            ProtectedRegion arena = f.arena("arena"), deny = f.arena("deny");
            deny.setFlag(f.flag(), StateFlag.State.DENY); f.together(arena, deny);
            expect(!policy.allows(f.a, f.b), "equal-priority overlapping deny wins");
            arena.setPriority(10); f.together(arena, deny);
            expect(policy.allows(f.a, f.b), "higher priority allow follows WorldGuard resolution");
            deny.setPriority(20); f.together(arena, deny);
            expect(!policy.allows(f.a, f.b), "higher priority deny wins");
            f.together(arena); arena.setFlag(f.flag().getRegionGroupFlag(), RegionGroup.MEMBERS);
            expect(!policy.allows(f.a, f.b), "membership-scoped flag does not grant outsiders exemption");
            when(f.subjectA.getAssociation(anyList())).thenReturn(Association.MEMBER);
            expect(!policy.allows(f.a, f.b), "both subjects must qualify for group flag");
            when(f.subjectB.getAssociation(anyList())).thenReturn(Association.MEMBER);
            expect(policy.allows(f.a, f.b), "matching region group allows both subjects");
        }
        try (Fixture f = new Fixture()) {
            FriendlyFireRegions policy = f.register();
            ProtectedRegion parent = f.arena("parent"), child = f.arena("child");
            child.setFlag(f.flag(), null); child.setParent(parent); f.together(child);
            expect(policy.allows(f.a, f.b), "shared physical child inherits allowed flag");
            GlobalProtectedRegion global = new GlobalProtectedRegion("__global__");
            global.setFlag(f.flag(), StateFlag.State.ALLOW);
            f.atA = f.atB = new RegionResultSet(new LinkedHashSet<>(), global);
            expect(!policy.allows(f.a, f.b), "global alone is not a physical flagged arena");
            f.together(parent); when(f.b.getLocation()).thenReturn(new Location(f.world, 11, 70, 0));
            expect(!policy.allows(f.a, f.b), "physical boundary verified even if region provider returns stale result");
        }
        try (Fixture f = new Fixture()) {
            FriendlyFireRegions policy = f.register(); f.together(f.arena("arena"));
            when(f.dependency.isEnabled()).thenReturn(false);
            expect(!policy.allows(f.a, f.b), "disabled dependency fails closed");
            when(f.dependency.isEnabled()).thenReturn(true); when(f.plugin.isEnabled()).thenReturn(false);
            expect(!policy.allows(f.a, f.b), "disabled Core fails closed");
            when(f.plugin.isEnabled()).thenReturn(true);
            ApplicableRegionSet virtual = mock(ApplicableRegionSet.class); when(virtual.isVirtual()).thenReturn(true); f.atB = virtual;
            expect(!policy.allows(f.a, f.b), "virtual unavailable/permissive result fails closed");
            doThrow(new IllegalStateException("fixture region data unavailable")).when(f.query).getApplicableRegions(any());
            expect(!policy.allows(f.a, f.b) && !policy.allows(f.a, f.b), "query failures fail closed repeatedly");
        }
        try (Fixture f = new Fixture()) {
            StateFlag existing = new StateFlag(FriendlyFireRegions.FLAG_NAME, false); f.registry.register(existing);
            FriendlyFireRegions policy = f.register();
            expect(f.flag() == existing, "compatible registration conflict reuses exact registry flag");
            f.together(f.arena("arena")); expect(policy.allows(f.a, f.b), "reused flag works");
        }
        try (Fixture f = new Fixture()) {
            f.registry.register(new StringFlag(FriendlyFireRegions.FLAG_NAME));
            expect(!f.register().allows(f.a, f.b), "incompatible flag conflict fails closed");
        }
        try (Fixture f = new Fixture()) {
            f.registry.setInitialized(true);
            expect(!f.register().allows(f.a, f.b), "late registration fails closed instead of disabling Core");
        }
        System.out.println("Friendly-fire region verification passed: " + assertions + " assertions (real WorldGuard flags; mocked platform)");
    }

    private static RegionResultSet result(ProtectedRegion... regions) { return new RegionResultSet(new LinkedHashSet<>(List.of(regions)), null); }
    private static void expect(boolean value, String message) { if (!value) throw new AssertionError(message); assertions++; }
}
