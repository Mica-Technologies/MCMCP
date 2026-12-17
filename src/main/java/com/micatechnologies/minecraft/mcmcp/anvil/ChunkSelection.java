package com.micatechnologies.minecraft.mcmcp.anvil;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Which chunks of a region an import, an export or a regeneration touches (#260): an optional box of
 * chunks, and an optional mask in blocks a chunk must lie wholly inside.
 *
 * <p>The mask is the one that protects neighbours: a strip next to built land is given as, say,
 * {@code maxX: -6657}, and a chunk with even one column past it is left out, so a whole-chunk write
 * never reaches over the line.
 *
 * <p>Pure.
 */
public final class ChunkSelection {

    /** The most chunks one export call reads: four regions. */
    public static final int MAX_EXPORT_CHUNKS = 4096;

    private final long minChunkX;
    private final long maxChunkX;
    private final long minChunkZ;
    private final long maxChunkZ;
    private final long minX;
    private final long maxX;
    private final long minZ;
    private final long maxZ;

    private ChunkSelection(long minChunkX, long maxChunkX, long minChunkZ, long maxChunkZ, long minX, long maxX,
                           long minZ, long maxZ) {
        this.minChunkX = minChunkX;
        this.maxChunkX = maxChunkX;
        this.minChunkZ = minChunkZ;
        this.maxChunkZ = maxChunkZ;
        this.minX = minX;
        this.maxX = maxX;
        this.minZ = minZ;
        this.maxZ = maxZ;
    }

    /**
     * @param box  {@code {x, z, toX, toZ}} in chunks, or null for every chunk
     * @param only {@code {minX, maxX, minZ, maxZ}} in blocks, each null when not bounded that way;
     *             null for no mask
     * @throws IllegalArgumentException when the mask is empty (a minimum above its maximum)
     */
    public static ChunkSelection of(@Nullable int[] box, @Nullable Integer[] only) {
        long minCX = Long.MIN_VALUE;
        long maxCX = Long.MAX_VALUE;
        long minCZ = Long.MIN_VALUE;
        long maxCZ = Long.MAX_VALUE;
        if (box != null) {
            minCX = Math.min(box[0], box[2]);
            maxCX = Math.max(box[0], box[2]);
            minCZ = Math.min(box[1], box[3]);
            maxCZ = Math.max(box[1], box[3]);
        }
        long[] mask = {Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE};
        if (only != null) {
            for (int i = 0; i < 4; i++) {
                if (i < only.length && only[i] != null) {
                    mask[i] = only[i];
                }
            }
            if (mask[0] > mask[1] || mask[2] > mask[3]) {
                throw new IllegalArgumentException("'only' leaves nothing: a minimum is above its maximum.");
            }
        }
        return new ChunkSelection(minCX, maxCX, minCZ, maxCZ, mask[0], mask[1], mask[2], mask[3]);
    }

    /** Whether a chunk is chosen: inside the box, and every one of its columns inside the mask. */
    public boolean selects(int chunkX, int chunkZ) {
        if (chunkX < minChunkX || chunkX > maxChunkX || chunkZ < minChunkZ || chunkZ > maxChunkZ) {
            return false;
        }
        long west = (long) chunkX * 16L;
        long north = (long) chunkZ * 16L;
        return west >= minX && west + 15L <= maxX && north >= minZ && north + 15L <= maxZ;
    }

    /** Whether the mask cuts anything off: for a result to say so. */
    public boolean masked() {
        return minX != Long.MIN_VALUE || maxX != Long.MAX_VALUE || minZ != Long.MIN_VALUE || maxZ != Long.MAX_VALUE;
    }

    /** The region a chunk is in, x or z. */
    public static int regionOf(int chunk) {
        return chunk >> 5;
    }

    /**
     * The regions a box of chunks touches, rows of z in order, each {@code {rx, rz}}.
     *
     * @throws IllegalArgumentException when that is more than {@code max}
     */
    public static List<int[]> regions(int x, int z, int toX, int toZ, int max) {
        int minRX = regionOf(Math.min(x, toX));
        int maxRX = regionOf(Math.max(x, toX));
        int minRZ = regionOf(Math.min(z, toZ));
        int maxRZ = regionOf(Math.max(z, toZ));
        long count = ((long) maxRX - minRX + 1L) * ((long) maxRZ - minRZ + 1L);
        if (count > max) {
            throw new IllegalArgumentException("That box touches " + count + " region files; one job takes at most "
                + max + ".");
        }
        List<int[]> regions = new ArrayList<>();
        for (int rz = minRZ; rz <= maxRZ; rz++) {
            for (int rx = minRX; rx <= maxRX; rx++) {
                regions.add(new int[] {rx, rz});
            }
        }
        return regions;
    }

    /** How many chunks a box of chunks holds, without overflow. */
    public static long count(int x, int z, int toX, int toZ) {
        return (Math.abs((long) toX - x) + 1L) * (Math.abs((long) toZ - z) + 1L);
    }
}
