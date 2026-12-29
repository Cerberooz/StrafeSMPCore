package cerberooz.cerberooz.strafeSMPCore.module;

import com.fastasyncworldedit.core.extent.processor.lighting.RelightMode;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.function.mask.InverseSingleBlockTypeMask;
import com.sk89q.worldedit.extent.Extent;
import com.sk89q.worldedit.world.block.BlockType;
import com.sk89q.worldedit.world.block.BlockTypes;
import org.bukkit.World;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** FAWE owns asynchronous world edits; no Bukkit block/player API is called from this worker. */
final class MoleAsyncBuilder implements AutoCloseable {
    private final ExecutorService worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(1), runnable -> { Thread thread = new Thread(runnable, "Strafe-mole-FAWE"); thread.setDaemon(true); return thread; },
        new ThreadPoolExecutor.AbortPolicy());

    CompletableFuture<Boolean> build(World world, MoleChamberGeometry bounds, AtomicBoolean cancelled) {
        // Capture the adapter on the owning server thread before dispatching immutable geometry.
        var extent = BukkitAdapter.adapt(world);
        try {
            return CompletableFuture.supplyAsync(() -> {
                boolean complete = true;
                try (var session = WorldEdit.getInstance().newEditSessionBuilder().world(extent).limitUnlimited()
                        .changeSetNull().fastMode(true).relightMode(RelightMode.OPTIMAL).build()) {
                    // Enforced by FAWE's destination processor, including atypical bedrock outside vanilla layers.
                    session.setMask(new InverseSingleBlockTypeMask(session, BlockTypes.BEDROCK));
                    // The mask must not leave an unexpected bedrock block inside either player's air pocket.
                    if (!airPocketsClear(session, bounds, BlockTypes.BEDROCK, cancelled)) return false;
                    for (int index = 0; index < bounds.volume(); index++) {
                        if (cancelled.get()) { complete = false; break; }
                        var state = switch (bounds.material(index)) {
                            case OBSIDIAN -> BlockTypes.OBSIDIAN.getDefaultState();
                            case AIR -> BlockTypes.AIR.getDefaultState();
                            default -> BlockTypes.STONE.getDefaultState();
                        };
                        session.setBlock(BlockVector3.at(bounds.blockX(index), bounds.blockY(index), bounds.blockZ(index)), state);
                    }
                    // EditSession.close flushes FAWE's queue. Completion is published only AFTER it returns.
                } catch (Exception error) { throw new CompletionException(error); }
                return complete && !cancelled.get();
            }, worker);
        } catch (RejectedExecutionException stopped) { return CompletableFuture.failedFuture(stopped); }
    }

    static boolean airPocketsClear(Extent extent, MoleChamberGeometry bounds, BlockType bedrock, AtomicBoolean cancelled) {
        for (boolean first : new boolean[]{true, false}) {
            int x = bounds.x() + bounds.pocketX(first), y = bounds.y() + bounds.height() / 2, z = bounds.z() + bounds.width() / 2;
            for (int dx = -1; dx <= 1; dx++) for (int dy = 0; dy < 3; dy++) for (int dz = -1; dz <= 1; dz++) {
                if (cancelled.get() || extent.getBlock(BlockVector3.at(x + dx, y + dy, z + dz)).getBlockType() == bedrock) return false;
            }
        }
        return true;
    }

    @Override public void close() { worker.shutdown(); }
}
