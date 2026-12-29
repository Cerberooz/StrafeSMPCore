package cerberooz.cerberooz.strafeSMPCore.battle;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;

/** Surveys the starting terrain during chunk preload and checks live blocks for rescues. */
final class ArenaFloor {
    private static final int BELOW_SURFACE = 3;
    private static final Set<Material> TREE_BLOCKS = EnumSet.noneOf(Material.class);

    static {
        for (Material material : Material.values()) {
            String name = material.name();
            if (name.endsWith("_LEAVES") || name.endsWith("_LOG") || name.endsWith("_WOOD")
                || name.endsWith("_STEM") || name.endsWith("_HYPHAE") || name.endsWith("_WART_BLOCK")
                || name.endsWith("MANGROVE_ROOTS") || name.endsWith("_MUSHROOM_BLOCK") || material == Material.MUSHROOM_STEM) {
                TREE_BLOCKS.add(material);
            }
        }
    }

    private final World world;
    private final int bottom, top, minX, maxX, minZ, maxZ;
    private final double centerX, centerZ, rescueHalfSize;
    private final List<Location> startingSpawns = new ArrayList<>();
    private int lowestSurface;

    ArenaFloor(ArenaCellService.CellLease lease) {
        world = lease.world();
        bottom = world.getMinHeight();
        top = world.getMaxHeight();
        lowestSurface = top;
        double half = lease.playableSize() / 2.0;
        centerX = lease.centerX();
        centerZ = lease.centerZ();
        rescueHalfSize = half - .3;
        minX = (int) Math.ceil(centerX - half - .5);
        maxX = (int) Math.floor(centerX + half - .5);
        minZ = (int) Math.ceil(centerZ - half - .5);
        maxZ = (int) Math.floor(centerZ + half - .5);
    }

    void sampleChunk(int chunkX, int chunkZ) {
        int startX = chunkX << 4, startZ = chunkZ << 4;
        for (int x = Math.max(minX, startX); x <= Math.min(maxX, startX + 15); x++) {
            for (int z = Math.max(minZ, startZ); z <= Math.min(maxZ, startZ + 15); z++) {
                Block ground = groundAt(x, z);
                if (ground != null) lowestSurface = Math.min(lowestSurface, ground.getY());
            }
        }
    }

    double height(double progress) {
        int target = lowestSurface == top ? bottom : Math.max(bottom, lowestSurface - BELOW_SURFACE);
        return bottom + (target - bottom) * progress;
    }

    void rememberSpawn(Location spawn) {
        startingSpawns.add(spawn.clone());
    }

    Location rescueLocation(Location origin, double floorY) {
        Location surface = surfaceNear(origin, floorY, 8);
        if (surface == null) surface = surfaceNear(new Location(world, centerX, 0, centerZ), floorY, 12);
        for (Location spawn : startingSpawns) {
            if (surface != null) break;
            surface = surfaceNear(spawn, floorY, 2);
        }
        if (surface != null) {
            surface.setYaw(origin.getYaw());
            surface.setPitch(origin.getPitch());
        }
        return surface;
    }

    private Location surfaceNear(Location origin, double floorY, int radius) {
        int baseX = origin.getBlockX(), baseZ = origin.getBlockZ();
        for (int ring = 0; ring <= radius; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    int x = baseX + dx, z = baseZ + dz;
                    if (Math.abs(x + .5 - centerX) > rescueHalfSize || Math.abs(z + .5 - centerZ) > rescueHalfSize
                        || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
                    Block ground = groundAt(x, z);
                    if (ground == null || ground.getY() + 1 <= floorY || ground.getY() + 2 >= top
                        || unsafeSpawnBlock(ground)) continue;
                    Block feet = ground.getRelative(0, 1, 0), head = ground.getRelative(0, 2, 0);
                    if (!feet.isPassable() || !head.isPassable() || unsafeSpawnBlock(feet) || unsafeSpawnBlock(head)) continue;
                    return new Location(world, x + .5, ground.getY() + 1.05, z + .5);
                }
            }
        }
        return null;
    }

    private Block groundAt(int x, int z) {
        int highest = world.getHighestBlockYAt(x, z, HeightMap.OCEAN_FLOOR);
        for (int y = Math.min(highest, top - 1); y >= bottom; y--) {
            Block block = world.getBlockAt(x, y, z);
            Material type = block.getType();
            if (type.isSolid() && !TREE_BLOCKS.contains(type)) return block;
        }
        return null;
    }

    static boolean unsafeSpawnBlock(Block block) {
        if (block.getBlockData() instanceof Waterlogged waterlogged && waterlogged.isWaterlogged()) return true;
        return switch (block.getType()) {
            case WATER, LAVA, FIRE, SOUL_FIRE, CACTUS, MAGMA_BLOCK, POWDER_SNOW, SWEET_BERRY_BUSH,
                CAMPFIRE, SOUL_CAMPFIRE, POINTED_DRIPSTONE, WITHER_ROSE -> true;
            default -> block.isLiquid();
        };
    }
}
