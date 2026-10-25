package cerberooz.cerberooz.strafeSMPCore.recipes;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.BrewingStand;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import java.lang.reflect.*;
import java.util.*;
import static org.mockito.Mockito.*;

/** Exercises the real tracker without loading chunks or touching inventories. */
public final class BrewingTrackingVerification {
    private static int checks;
    public static void main(String[] args) throws Exception {
        RecipeEngine engine = mock(RecipeEngine.class); when(engine.hasBrewing()).thenReturn(true);
        RecipeBrewing brewing = new RecipeBrewing(mock(JavaPlugin.class), engine);
        World world = mock(World.class); when(world.getUID()).thenReturn(UUID.randomUUID());
        for (int x : new int[]{1, 2, 17, 33, 34}) {
            Block block = mock(Block.class); when(block.getWorld()).thenReturn(world);
            when(block.getX()).thenReturn(x); when(block.getY()).thenReturn(70); when(block.getZ()).thenReturn(0);
            BrewingStand stand = mock(BrewingStand.class); when(stand.getBlock()).thenReturn(block);
            invoke(brewing, "track", BrewingStand.class, stand); invoke(brewing, "track", BrewingStand.class, stand);
        }
        check(size(brewing, "stands") == 5, "stand deduplication");
        check(size(brewing, "standsByChunk") == 3, "three indexed chunks");
        check(size(brewing, "roundRobin") == 5, "round robin deduplication");
        Chunk first = chunk(world, 0), second = chunk(world, 1), third = chunk(world, 2);
        for (Chunk chunk : List.of(first, first, second, third)) invoke(brewing, "discover", Chunk.class, chunk);
        check(size(brewing, "discovery") == 3, "discovery deduplication");
        ChunkUnloadEvent event = mock(ChunkUnloadEvent.class); when(event.getChunk()).thenReturn(first);
        brewing.unload(event);
        check(size(brewing, "stands") == 3, "only unloading chunk stands removed");
        check(size(brewing, "roundRobin") == 3, "no stale round robin keys");
        check(size(brewing, "standsByChunk") == 2, "unloaded chunk index removed");
        check(size(brewing, "discovery") == 2, "unloaded discovery removed");
        brewing.unload(event); check(size(brewing, "stands") == 3, "repeat unload is harmless");
        // A nonloaded stand disappearing during processing must also clean the chunk index.
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getWorld(world.getUID())).thenReturn(world);
            Object key = ((Map<?,?>) field(brewing, "stands")).keySet().iterator().next();
            invoke(brewing, "process", key.getClass(), key);
            check(size(brewing, "stands") == 2, "missing stand removed on processing");
        }
        brewing.close();
        for (String name : List.of("stands", "standsByChunk", "roundRobin", "discovery")) check(size(brewing, name) == 0, "close clears " + name);
        System.out.println("Brewing tracking verification passed: " + checks + " checks (mocked Bukkit)");
    }
    private static Chunk chunk(World world, int x) {
        Chunk chunk = mock(Chunk.class); when(chunk.getWorld()).thenReturn(world); when(chunk.getX()).thenReturn(x); return chunk;
    }
    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static int size(Object target, String name) throws Exception {
        Object value = field(target, name); return value instanceof Map<?,?> map ? map.size() : ((Collection<?>) value).size();
    }
    private static void invoke(Object target, String name, Class<?> type, Object arg) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, type); method.setAccessible(true); method.invoke(target, arg);
    }
    private static void check(boolean ok, String detail) { checks++; if (!ok) throw new AssertionError(detail); }
}
