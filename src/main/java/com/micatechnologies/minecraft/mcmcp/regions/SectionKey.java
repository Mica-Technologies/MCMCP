package com.micatechnologies.minecraft.mcmcp.regions;

/**
 * One 16 x 16 x 16 section, as a map key: its section x, y and z ({@code >> 4} of a cell's), in full
 * (#253). A cubic world's section y runs past the 12 bits a packed long kept for it.
 *
 * <p>Immutable, and ordered bottom up (y, then x, then z), which is the order a write takes sections in.
 * Pure: no Minecraft class.
 */
public final class SectionKey implements Comparable<SectionKey> {

    public final int x;
    public final int y;
    public final int z;

    public SectionKey(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    /** The section holding a cell. */
    public static SectionKey ofCell(int x, int y, int z) {
        return new SectionKey(x >> 4, y >> 4, z >> 4);
    }

    /** The chunk x the section is in. */
    public int chunkX() {
        return x;
    }

    /** The chunk z the section is in. */
    public int chunkZ() {
        return z;
    }

    @Override
    public int hashCode() {
        return CellKey.hash(x, y, z);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof SectionKey)) {
            return false;
        }
        SectionKey that = (SectionKey) other;
        return that.x == x && that.y == y && that.z == z;
    }

    @Override
    public int compareTo(SectionKey other) {
        int c = Integer.compare(y, other.y);
        if (c != 0) {
            return c;
        }
        c = Integer.compare(x, other.x);
        return c != 0 ? c : Integer.compare(z, other.z);
    }

    @Override
    public String toString() {
        return "section " + x + "," + y + "," + z;
    }
}
