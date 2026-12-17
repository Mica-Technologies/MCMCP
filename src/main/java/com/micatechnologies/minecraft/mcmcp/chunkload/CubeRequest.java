package com.micatechnologies.minecraft.mcmcp.chunkload;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;
import javax.annotation.Nullable;

/**
 * Which cubes of a hold's columns a call wants loaded, in a Cubic Chunks world (#252).
 *
 * <p>A cubic world keeps its blocks in 16-cubed cubes, and loading a column loads none of them. A call
 * that loads therefore says which y it needs: a box's own y range, the same for every column, or the
 * cubes its cells are in, column by column. A read of y 0 to 31 loads two cubes a column, never the
 * world's height, which in a cubic world is millions of cubes.
 *
 * <p>Cubes ride on their column's hold: the hold caps count columns, as they always have, and a cube
 * counts toward none of them. What bounds a tall box is {@code chunks.maxCubesPerCall}, checked with
 * {@link #refusal} before anything loads, and the load budget, which a cube load is charged to at
 * {@link #CUBES_PER_LOAD} to the load.
 *
 * <p>Cube coordinates are kept as a column key and a cube y, never packed into one {@code long}: x, y and
 * z of a cube each need 22 bits at the full 30,000,000 blocks either way, and 66 bits do not fit.
 *
 * <p>Pure: no Minecraft class.
 */
public final class CubeRequest {

    /**
     * Cube loads one load of the budget buys. A vanilla column is sixteen sections read in one go; a cube
     * is one section, with a lookup of its own in the save. Charged one for one, a read of 64 columns 256
     * blocks tall cost 1,024 loads against the 400 a caller has a minute, and took minutes a piece.
     */
    public static final int CUBES_PER_LOAD = 8;

    private final int minCubeY;
    private final int maxCubeY;
    /** Per column, its cube ys ascending; null when every column has minCubeY to maxCubeY. */
    @Nullable
    private final Map<Long, int[]> byColumn;

    private CubeRequest(int minCubeY, int maxCubeY, @Nullable Map<Long, int[]> byColumn) {
        this.minCubeY = minCubeY;
        this.maxCubeY = maxCubeY;
        this.byColumn = byColumn;
    }

    /** The cubes from block y {@code y1} to {@code y2}, either way round, in every column. */
    public static CubeRequest blocks(int y1, int y2) {
        return new CubeRequest(Math.min(y1, y2) >> 4, Math.max(y1, y2) >> 4, null);
    }

    /**
     * The cubes {@code cells} are in, each {@code {x, y, z}}: per column only the cubes it has a cell in.
     * Arithmetic shift, so block y -1 is cube -1, not 0.
     */
    public static CubeRequest cells(Iterable<int[]> cells) {
        Builder builder = new Builder();
        for (int[] cell : cells) {
            builder.cell(cell[0], cell[1], cell[2]);
        }
        return builder.build();
    }

    /**
     * Gathers the exact cubes a call reaches, from cells, whole cubes (a section key's x, y and z) and
     * boxes, for a call whose reach is not one box: a list of ops, a copy's two boxes, a target's
     * sections. Each column keeps only the cubes something in it reaches.
     *
     * <p>Bounded: past {@link #MAX_LISTED} cubes a box is counted rather than listed, so a box a
     * billion blocks tall costs nothing to describe, and the request it builds is over every
     * {@code chunks.maxCubesPerCall} and refused before anything loads.
     */
    public static final class Builder {

        private final Map<Long, TreeSet<Integer>> found = new HashMap<>();
        private long listed;
        private long uncounted;
        /** The cube y range of the boxes counted without listing, for the refusal's words. */
        private int uncountedMin = Integer.MAX_VALUE;
        private int uncountedMax = Integer.MIN_VALUE;

        /** Whether nothing was gathered: no cell, cube, section or box. */
        public boolean isEmpty() {
            return found.isEmpty() && uncounted == 0L;
        }

        /** The cube holding block {@code x, y, z}. Arithmetic shift: y -1 is cube -1. */
        public Builder cell(int x, int y, int z) {
            return cube(x >> 4, y >> 4, z >> 4);
        }

        /** Cube {@code cubeY} of column {@code chunkX, chunkZ}: a section key's x, y and z. */
        public Builder cube(int chunkX, int cubeY, int chunkZ) {
            if (found.computeIfAbsent(ChunkKeys.of(chunkX, chunkZ), key -> new TreeSet<>()).add(cubeY)) {
                listed++;
            }
            return this;
        }

        /** The cubes of a target's sections: a section is one cube. */
        public Builder sections(Iterable<com.micatechnologies.minecraft.mcmcp.regions.SectionKey> keys) {
            for (com.micatechnologies.minecraft.mcmcp.regions.SectionKey key : keys) {
                cube(key.chunkX(), key.y, key.chunkZ());
            }
            return this;
        }

        /** Every cube a block box overlaps, corners either way round. */
        public Builder box(int x1, int y1, int z1, int x2, int y2, int z2) {
            int minCX = Math.min(x1, x2) >> 4;
            int maxCX = Math.max(x1, x2) >> 4;
            int minCY = Math.min(y1, y2) >> 4;
            int maxCY = Math.max(y1, y2) >> 4;
            int minCZ = Math.min(z1, z2) >> 4;
            int maxCZ = Math.max(z1, z2) >> 4;
            long count = ((long) maxCX - minCX + 1L) * ((long) maxCY - minCY + 1L) * ((long) maxCZ - minCZ + 1L);
            if (listed + count > MAX_LISTED) {
                uncounted += count;
                uncountedMin = Math.min(uncountedMin, minCY);
                uncountedMax = Math.max(uncountedMax, maxCY);
                return this;
            }
            for (int cx = minCX; cx <= maxCX; cx++) {
                for (int cz = minCZ; cz <= maxCZ; cz++) {
                    for (int cy = minCY; cy <= maxCY; cy++) {
                        cube(cx, cy, cz);
                    }
                }
            }
            return this;
        }

        public CubeRequest build() {
            int min = uncountedMin;
            int max = uncountedMax;
            Map<Long, int[]> byColumn = new HashMap<>();
            for (Map.Entry<Long, TreeSet<Integer>> entry : found.entrySet()) {
                int[] ys = new int[entry.getValue().size()];
                int i = 0;
                for (int y : entry.getValue()) {
                    ys[i++] = y;
                }
                byColumn.put(entry.getKey(), ys);
                min = Math.min(min, ys[0]);
                max = Math.max(max, ys[ys.length - 1]);
            }
            // Nothing listed asks for nothing: no range is derived from it.
            CubeRequest request = isEmpty() ? new CubeRequest(0, -1, Collections.<Long, int[]>emptyMap())
                : new CubeRequest(min, max, byColumn);
            request.uncounted = uncounted;
            return request;
        }
    }

    /**
     * The most cubes a {@link Builder} lists before it only counts: sixteen times the highest
     * {@code chunks.maxCubesPerCall} may be set to, so anything past it is refused whatever the setting.
     */
    public static final long MAX_LISTED = 1L << 20;

    /** Cubes a {@link Builder} counted without listing; anything above 0 is over every limit. */
    private long uncounted;

    /** How many cubes of {@code column} this asks for. */
    public long count(long column) {
        if (byColumn != null) {
            int[] ys = byColumn.get(column);
            return ys == null ? 0L : ys.length;
        }
        return Math.max(0L, (long) maxCubeY - minCubeY + 1L);
    }

    /** How many cubes this asks for over {@code columns}, in a long: a tall box over many columns passes an int. */
    public long count(Collection<Long> columns) {
        if (byColumn == null) {
            return count(0L) * columns.size();
        }
        long total = uncounted;
        for (long column : columns) {
            total += count(column);
        }
        return total;
    }

    /** The most cubes this asks for in any one column. */
    public long mostPerColumn() {
        if (byColumn == null) {
            return count(0L);
        }
        long most = uncounted;
        for (int[] ys : byColumn.values()) {
            most = Math.max(most, ys.length);
        }
        return most;
    }

    /**
     * The cube ys of {@code column} this asks for, lowest first; empty for none. Builds the list, so only
     * for a request already held to {@code chunks.maxCubesPerCall} by {@link #refusal}.
     */
    public int[] cubeYs(long column) {
        if (byColumn != null) {
            int[] ys = byColumn.get(column);
            return ys == null ? new int[0] : ys.clone();
        }
        long span = count(column);
        if (span > Integer.MAX_VALUE) {
            throw new IllegalStateException("A span of " + span + " cubes was listed without being checked");
        }
        int[] ys = new int[(int) span];
        for (int i = 0; i < ys.length; i++) {
            ys[i] = minCubeY + i;
        }
        return ys;
    }

    /** Block y of the bottom of the lowest cube asked for. */
    public int minBlockY() {
        return minCubeY << 4;
    }

    /** Block y of the top of the highest cube asked for. */
    public int maxBlockY() {
        return (maxCubeY << 4) + 15;
    }

    /**
     * Why a hold over {@code columns} asking for this is refused under {@code limit} cubes, in words a
     * caller can act on; null when it fits.
     */
    @Nullable
    public String refusal(Collection<Long> columns, int limit) {
        long cubes = count(columns);
        if (cubes <= limit) {
            return null;
        }
        String shape = byColumn == null
            ? columns.size() + " column(s) by " + count(0L) + " cube(s) each, y " + minBlockY() + " to " + maxBlockY()
            : columns.size() + " column(s), y " + minBlockY() + " to " + maxBlockY();
        return "This would load up to " + cubes + " cubes (" + shape + "); one call loads at most " + limit
            + " at once (chunks.maxCubesPerCall). Nothing was loaded. Give a narrower y range or a smaller box, "
            + "or split the call.";
    }

    /**
     * The columns a piece of a tiled read may have so that its cubes stay within {@code limit}:
     * {@code tileChunks}, or fewer for a tall box; 0 when one column alone asks for more than the limit.
     */
    public static int tileChunks(int tileChunks, long perColumn, int limit) {
        if (perColumn <= 0L) {
            return tileChunks;
        }
        if (perColumn > limit) {
            return 0;
        }
        return (int) Math.max(1L, Math.min(tileChunks, limit / perColumn));
    }

    /** Load-budget units that {@code cubeLoads} cube loads cost, rounded up. */
    public static int loadsFor(long cubeLoads) {
        return (int) Math.min(Integer.MAX_VALUE, (cubeLoads + CUBES_PER_LOAD - 1L) / CUBES_PER_LOAD);
    }
}
