package com.micatechnologies.minecraft.mcmcp.regions;

/**
 * One cell of a world, as a map or set key: its x, y and z in full (#253).
 *
 * <p>Cells used to be keyed by one {@code long}, packed as {@code BlockPos.toLong} packs them: 26 bits of x,
 * 12 of y, 26 of z. In a Cubic Chunks world two cells 4,096 blocks apart in y shared that key, so a write
 * or its undo could land on the wrong one, and writes were held to y -2,048 to 2,047. This key keeps every
 * int, so it is distinct for every cell any world has. Never pack a cell into a long again; a mod's own
 * packed position in NBT is the one exception, and it is that mod's format, not a key.
 *
 * <p>Immutable, and ordered bottom up (y, then x, then z) so a sorted list is in the order a write wants.
 * Pure: no Minecraft class. In tools, build it from a position's ints, never use a {@code BlockPos} (above
 * all a mutable one) as a key.
 */
public final class CellKey implements Comparable<CellKey> {

    public final int x;
    public final int y;
    public final int z;

    public CellKey(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public static CellKey of(int x, int y, int z) {
        return new CellKey(x, y, z);
    }

    /** A well-mixed hash of three ints: cells in a line or a plane must not pile into a few buckets. */
    static int hash(int x, int y, int z) {
        long h = x * 0x9E3779B97F4A7C15L + y * 0xC2B2AE3D27D4EB4FL + z * 0x165667B19E3779F9L;
        h ^= h >>> 31;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 29;
        return (int) (h ^ (h >>> 32));
    }

    @Override
    public int hashCode() {
        return hash(x, y, z);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof CellKey)) {
            return false;
        }
        CellKey that = (CellKey) other;
        return that.x == x && that.y == y && that.z == z;
    }

    @Override
    public int compareTo(CellKey other) {
        int c = Integer.compare(y, other.y);
        if (c != 0) {
            return c;
        }
        c = Integer.compare(x, other.x);
        return c != 0 ? c : Integer.compare(z, other.z);
    }

    @Override
    public String toString() {
        return x + "," + y + "," + z;
    }
}
