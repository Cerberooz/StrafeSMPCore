package cerberooz.cerberooz.strafeSMPCore.module;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.util.BoundingBox;
import java.util.OptionalInt;

/** Persist dimensions so changing the default cannot reinterpret an existing terrain snapshot. */
record MoleChamberGeometry(int x, int y, int z, int width, int height, int shell) {
    static final int WIDTH = 38, HEIGHT = 33, SHELL = 2, VOLUME = WIDTH * HEIGHT * WIDTH;
    static final int MAX_CHUNKS = 9, MAX_CHUNK_TICKETS = MAX_CHUNKS * 4;
    static final int BEDROCK_BUFFER = 16;
    MoleChamberGeometry(int x, int y, int z) { this(x, y, z, WIDTH, HEIGHT, SHELL); }
    MoleChamberGeometry {
        // Earlier journals only contained x/y/z. Gson supplies zero for absent record fields.
        if (width == 0 && height == 0 && shell == 0) { width = 15; height = 9; shell = 1; }
        if (!(width == WIDTH && height == HEIGHT && shell == SHELL || width == 19 && height == 11 && shell == 2
                || width == 15 && height == 9 && shell == 1))
            throw new IllegalArgumentException("Unsupported mole chamber dimensions");
    }
    static MoleChamberGeometry centered(int x, int y, int z) {
        int minX = x - WIDTH / 2, minZ = z - WIDTH / 2;
        // Shift by at most five blocks to keep the enlarged chamber inside a 3x3 chunk footprint.
        minX -= Math.max(0, Math.floorMod(minX, 16) - (48 - WIDTH));
        minZ -= Math.max(0, Math.floorMod(minZ, 16) - (48 - WIDTH));
        return new MoleChamberGeometry(minX, y - HEIGHT / 2, minZ);
    }
    /** Protect the whole shell, rather than just its spawn points, from floor and Nether-roof bedrock. */
    static OptionalInt safeCenterY(World world, int requested) {
        int minimum = world.getMinHeight() + BEDROCK_BUFFER + HEIGHT / 2;
        int ceiling = world.getEnvironment() == World.Environment.NETHER
            ? Math.min(world.getMaxHeight(), 128) - BEDROCK_BUFFER : world.getMaxHeight();
        int maximum = ceiling - (HEIGHT + 1) / 2;
        return minimum > maximum ? OptionalInt.empty() : OptionalInt.of(Math.max(minimum, Math.min(maximum, requested)));
    }
    int volume() { return width * height * width; }
    int maxX() { return x + width - 1; }
    int maxZ() { return z + width - 1; }
    int blockX(int i) { return x + i % width; }
    int blockY(int i) { return y + i / (width * width); }
    int blockZ(int i) { return z + (i / width) % width; }
    int index(int bx, int by, int bz) { return ((by - y) * width + bz - z) * width + bx - x; }
    boolean contains(double bx, double by, double bz) {
        return bx >= x && bx < x + width && by >= y && by < y + height && bz >= z && bz < z + width;
    }
    boolean overlaps(MoleChamberGeometry other) {
        return x < other.x + other.width && x + width > other.x && y < other.y + other.height && y + height > other.y
            && z < other.z + other.width && z + width > other.z;
    }
    BoundingBox box() { return new BoundingBox(x, y, z, x + width, y + height, z + width); }
    Location block(World world, int i) { return new Location(world, blockX(i), blockY(i), blockZ(i)); }
    int pocketX(boolean first) {
        if (width == WIDTH) return width / 2 + (first ? -4 : 3);
        int offset = shell == 1 ? 4 : 2;
        return width / 2 + (first ? -offset : offset);
    }
    Location spawn(World world, boolean first) { return new Location(world, x + pocketX(first) + .5,
        y + height / 2, z + width / 2 + .5, first ? -90 : 90, 0); }
    Material material(int i) {
        int bx = i % width, by = i / (width * width), bz = i / width % width;
        if (bx < shell || bx >= width - shell || by < shell || by >= height - shell || bz < shell || bz >= width - shell) return Material.OBSIDIAN;
        int centre = width / 2;
        if (by >= height / 2 && by <= height / 2 + 2 && Math.abs(bz - centre) <= 1
                && (Math.abs(bx - pocketX(true)) <= 1 || Math.abs(bx - pocketX(false)) <= 1)) return Material.AIR;
        return Material.STONE;
    }
}
