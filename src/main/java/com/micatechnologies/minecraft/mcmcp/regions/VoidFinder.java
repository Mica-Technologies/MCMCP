package com.micatechnologies.minecraft.mcmcp.regions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds the bodies of air and liquid buried under the ground of a box (#230): caves, a builder's
 * forgotten pocket under a brushed mountain, a lava lake under a lawn.
 *
 * <p>A survey that pulled every cell of every 64 x 64 column to the client, about 900,000 cells a
 * tile and 45 minutes in all, to work out a few numbers per column, is this: the server reads the box
 * once and answers with the bodies.
 *
 * <h2>The rules</h2>
 *
 * <ul>
 *   <li>A column's <em>ground</em> is the top of the highest run of {@code groundRun} solid cells,
 *       looking down from the top of the box: air, liquid and see-through cells (leaves, plants, what
 *       the caller listed) are not ground, so a canopy or a pond is looked through.</li>
 *   <li>A cell below its column's ground that is air, liquid or see-through is buried. Buried cells
 *       joined face to face are one body.</li>
 *   <li>A body's <em>cover</em> in a column is how far its highest cell there is under the ground:
 *       1 when it is right under the top block. Its thinnest cover is the least over its columns.</li>
 *   <li>A body <em>touches open air</em> when a cell beside it is open and not buried: it is a cave
 *       mouth, not a sealed pocket. It touches the box's edge when it reaches it, so it may go on
 *       outside; and unloaded cells when it reaches one.</li>
 * </ul>
 *
 * <p>Pure: a grid of cell kinds in, bodies out.
 */
public final class VoidFinder {

    /** Solid, and natural ground. */
    public static final byte NATURAL = 0;
    public static final byte AIR = 1;
    public static final byte LIQUID = 2;
    /** Looked through when finding the ground, and part of a body when buried. */
    public static final byte SEE = 3;
    public static final byte UNLOADED = 4;
    /** Solid, and something placed rather than grown: a body beside one touches a build. */
    public static final byte BUILT = 5;

    /** One buried body. Coordinates are grid offsets from the box's low corner. */
    public static final class Body {
        public int cells;
        public int liquidCells;
        public int minX = Integer.MAX_VALUE;
        public int minY = Integer.MAX_VALUE;
        public int minZ = Integer.MAX_VALUE;
        public int maxX = Integer.MIN_VALUE;
        public int maxY = Integer.MIN_VALUE;
        public int maxZ = Integer.MIN_VALUE;
        public int thinnestCover = Integer.MAX_VALUE;
        public boolean touchesOpenAir;
        public boolean touchesBoxEdge;
        public boolean touchesUnloaded;
        /** Grid indices of built cells beside it, at most {@link #MAX_BUILT}. */
        public final List<Integer> builtNeighbours = new ArrayList<>();
        /** The body's own cells' grid indices, kept only when asked for. */
        public int[] members;

        static final int MAX_BUILT = 64;
    }

    /** What a search found. */
    public static final class Result {
        /** Bodies of at least minCells, largest first. */
        public final List<Body> bodies = new ArrayList<>();
        /** Every buried cell, in any body. */
        public long buriedCells;
        /** Bodies found, of any size. */
        public int bodiesFound;
        /** Columns with no ground in the box. */
        public int columnsWithoutGround;
        /** Each column's ground top as a y offset, or -1 with none: index dx + sizeX * dz. */
        public int[] groundTops;
    }

    private final byte[] grid;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;

    private VoidFinder(byte[] grid, int sizeX, int sizeY, int sizeZ) {
        this.grid = grid;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
    }

    /** The grid index of a cell: x fastest, then z, then y, as the box reads. */
    public static int index(int x, int y, int z, int sizeX, int sizeZ) {
        return x + sizeX * (z + sizeZ * y);
    }

    /**
     * @param grid       one kind per cell, at {@link #index}
     * @param groundRun  how many solid cells in a row make ground, 1 or more
     * @param minCells   the smallest body listed; smaller ones are counted only
     * @param maxBodies  the most bodies listed
     * @param keepCells  whether each listed body keeps its cells, for a fill plan
     */
    public static Result find(byte[] grid, int sizeX, int sizeY, int sizeZ, int groundRun, int minCells,
                              int maxBodies, boolean keepCells) {
        return new VoidFinder(grid, sizeX, sizeY, sizeZ).run(Math.max(1, groundRun), Math.max(1, minCells),
            Math.max(0, maxBodies), keepCells);
    }

    private static boolean solid(byte kind) {
        return kind == NATURAL || kind == BUILT;
    }

    private static boolean open(byte kind) {
        return kind == AIR || kind == LIQUID || kind == SEE;
    }

    private Result run(int groundRun, int minCells, int maxBodies, boolean keepCells) {
        Result result = new Result();
        int[] tops = new int[sizeX * sizeZ];
        for (int z = 0; z < sizeZ; z++) {
            for (int x = 0; x < sizeX; x++) {
                int top = -1;
                int run = 0;
                for (int y = sizeY - 1; y >= 0; y--) {
                    byte kind = grid[index(x, y, z, sizeX, sizeZ)];
                    run = solid(kind) ? run + 1 : 0;
                    if (run == groundRun) {
                        top = y + groundRun - 1;
                        break;
                    }
                }
                tops[x + sizeX * z] = top;
                if (top < 0) {
                    result.columnsWithoutGround++;
                }
            }
        }
        result.groundTops = tops;

        int volume = grid.length;
        boolean[] seen = new boolean[volume];
        int[] queue = new int[Math.max(1, volume)];
        List<Body> found = new ArrayList<>();
        for (int start = 0; start < volume; start++) {
            if (seen[start] || !buried(start, tops)) {
                continue;
            }
            Body body = new Body();
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            seen[start] = true;
            // The highest buried cell of the body in each column it covers, for its cover.
            java.util.Map<Integer, Integer> highest = new java.util.HashMap<>();
            while (head < tail) {
                int at = queue[head++];
                int x = at % sizeX;
                int z = (at / sizeX) % sizeZ;
                int y = at / (sizeX * sizeZ);
                body.cells++;
                if (grid[at] == LIQUID) {
                    body.liquidCells++;
                }
                body.minX = Math.min(body.minX, x);
                body.minY = Math.min(body.minY, y);
                body.minZ = Math.min(body.minZ, z);
                body.maxX = Math.max(body.maxX, x);
                body.maxY = Math.max(body.maxY, y);
                body.maxZ = Math.max(body.maxZ, z);
                highest.merge(x + sizeX * z, y, Math::max);
                if (x == 0 || z == 0 || y == 0 || x == sizeX - 1 || z == sizeZ - 1) {
                    body.touchesBoxEdge = true;
                }
                for (int d = 0; d < 6; d++) {
                    int nx = x + (d == 0 ? 1 : d == 1 ? -1 : 0);
                    int ny = y + (d == 2 ? 1 : d == 3 ? -1 : 0);
                    int nz = z + (d == 4 ? 1 : d == 5 ? -1 : 0);
                    if (nx < 0 || ny < 0 || nz < 0 || nx >= sizeX || ny >= sizeY || nz >= sizeZ) {
                        continue;
                    }
                    int next = index(nx, ny, nz, sizeX, sizeZ);
                    byte kind = grid[next];
                    if (kind == UNLOADED) {
                        body.touchesUnloaded = true;
                    }
                    else if (kind == BUILT) {
                        if (body.builtNeighbours.size() < Body.MAX_BUILT && !body.builtNeighbours.contains(next)) {
                            body.builtNeighbours.add(next);
                        }
                    }
                    else if (open(kind)) {
                        if (buried(next, tops)) {
                            if (!seen[next]) {
                                seen[next] = true;
                                queue[tail++] = next;
                            }
                        }
                        else {
                            body.touchesOpenAir = true;
                        }
                    }
                }
            }
            for (java.util.Map.Entry<Integer, Integer> column : highest.entrySet()) {
                body.thinnestCover = Math.min(body.thinnestCover, tops[column.getKey()] - column.getValue());
            }
            result.buriedCells += body.cells;
            result.bodiesFound++;
            if (body.cells >= minCells) {
                if (keepCells) {
                    // The queue holds exactly this body's cells, in the order they were reached.
                    body.members = java.util.Arrays.copyOf(queue, tail);
                }
                found.add(body);
            }
        }
        Collections.sort(found, (a, b) -> Integer.compare(b.cells, a.cells));
        result.bodies.addAll(found.subList(0, Math.min(maxBodies, found.size())));
        return result;
    }

    /** Whether a cell is open and under its column's ground. */
    private boolean buried(int at, int[] tops) {
        if (!open(grid[at])) {
            return false;
        }
        int x = at % sizeX;
        int z = (at / sizeX) % sizeZ;
        int y = at / (sizeX * sizeZ);
        int top = tops[x + sizeX * z];
        return top >= 0 && y < top;
    }

    /**
     * A body's cells as cuboids in grid offsets, {@code [x0, y0, z0, x1, y1, z1]}, exactly covering
     * them (each cell in one box), at most {@code maxBoxes}: a fill plan for the ordinary write tools.
     *
     * @return the boxes, and whether the list was cut short
     */
    public static List<int[]> boxes(Body body, int sizeX, int sizeZ, int maxBoxes, boolean[] truncated) {
        int bx = body.maxX - body.minX + 1;
        int by = body.maxY - body.minY + 1;
        int bz = body.maxZ - body.minZ + 1;
        int[] local = new int[bx * by * bz];
        for (int at : body.members) {
            int x = at % sizeX - body.minX;
            int z = (at / sizeX) % sizeZ - body.minZ;
            int y = at / (sizeX * sizeZ) - body.minY;
            local[x + bx * (z + bz * y)] = 1;
        }
        BlockBoxes.Result merged = BlockBoxes.merge(local, bx, by, bz, 0, maxBoxes);
        truncated[0] = merged.truncated;
        List<int[]> boxes = new ArrayList<>(merged.boxes.size());
        for (int[] box : merged.boxes) {
            // BlockBoxes gives [index, x0, y0, z0, x1, y1, z1] within the bounding box.
            boxes.add(new int[] {box[1] + body.minX, box[2] + body.minY, box[3] + body.minZ,
                box[4] + body.minX, box[5] + body.minY, box[6] + body.minZ});
        }
        return boxes;
    }
}
