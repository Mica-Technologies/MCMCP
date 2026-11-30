package com.micatechnologies.minecraft.mcmcp.regions;

/**
 * A box of cells, one byte each, classified for the space checks: what a flood may pass through, what
 * a person may stand on, and doors, which are either.
 *
 * <p>Read from the world once, on the game thread, and then checked off it: the floods below touch
 * every cell several times, and a box of a cathedral is a million and a half of them.
 *
 * <p>Pure, and not thread-safe.
 */
public final class VoxelGrid {

    /** Blocks movement and light: walls, floors, glass, everything that is not one of the others. */
    public static final byte SOLID = 0;
    /** Air, and blocks that are air for these purposes (lighting helpers). */
    public static final byte OPEN = 1;
    /** A door, trapdoor or gate: open or closed as the check says. */
    public static final byte DOOR = 2;
    /** Not loaded: treated as solid, and counted. */
    public static final byte UNKNOWN = 3;
    /**
     * A block that collides only along its cell's edges: a railing, a wall handrail, a ladder (#186).
     * A person can stand in the cell and cannot cross the edges that carry something; which those are
     * is in the high four bits ({@link #edges}). It still closes an enclosure, as a fence does. Always
     * compare a cell's {@link #kind}, never the byte, to this.
     */
    public static final byte EDGE = 4;

    /** Edge bits of an {@link #EDGE} cell: the side of the cell the collision runs along. */
    public static final int WEST = 1;
    public static final int EAST = 2;
    public static final int NORTH = 4;
    public static final int SOUTH = 8;

    /** How far in from a side, of a cell's width, a collision box may reach and still be "along the edge". */
    static final double EDGE_DEPTH = 0.3D;

    /** A cell's kind, without an {@link #EDGE} cell's edge bits. */
    public static byte kind(byte cell) {
        return (byte) (cell & 0x0F);
    }

    /** The edges an {@link #EDGE} cell blocks, as {@link #WEST} | {@link #EAST} | {@link #NORTH} | {@link #SOUTH}; 0 for any other kind. */
    public static int edges(byte cell) {
        return kind(cell) == EDGE ? (cell >> 4) & 0x0F : 0;
    }

    /**
     * Classifies a block from its collision boxes, each {@code [minX, minY, minZ, maxX, maxY, maxZ]} in
     * the cell's own 0..1 space: {@link #OPEN} with none, {@link #EDGE} when every box keeps to within
     * {@link #EDGE_DEPTH} of a side, and {@link #SOLID} as soon as one reaches into the middle, where a
     * person would stand. A box in a corner, within reach of two sides at once, is a post: it stops
     * nobody crossing either side, and marks neither.
     */
    public static byte fromCollisionBoxes(java.util.List<double[]> boxes) {
        if (boxes.isEmpty()) {
            return OPEN;
        }
        int bits = 0;
        for (double[] box : boxes) {
            boolean west = box[3] <= EDGE_DEPTH;
            boolean east = box[0] >= 1.0D - EDGE_DEPTH;
            boolean north = box[5] <= EDGE_DEPTH;
            boolean south = box[2] >= 1.0D - EDGE_DEPTH;
            boolean alongX = west || east;
            boolean alongZ = north || south;
            if (!alongX && !alongZ) {
                return SOLID;
            }
            if (alongX && alongZ) {
                continue;
            }
            bits |= west ? WEST : east ? EAST : north ? NORTH : SOUTH;
        }
        return (byte) (EDGE | bits << 4);
    }

    public final int minX;
    public final int minY;
    public final int minZ;
    public final int maxX;
    public final int maxY;
    public final int maxZ;
    private final int sizeY;
    private final int sizeZ;
    private final byte[] cells;

    public VoxelGrid(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        this.minX = Math.min(minX, maxX);
        this.minY = Math.min(minY, maxY);
        this.minZ = Math.min(minZ, maxZ);
        this.maxX = Math.max(minX, maxX);
        this.maxY = Math.max(minY, maxY);
        this.maxZ = Math.max(minZ, maxZ);
        this.sizeY = this.maxY - this.minY + 1;
        this.sizeZ = this.maxZ - this.minZ + 1;
        long volume = volume(minX, minY, minZ, maxX, maxY, maxZ);
        if (volume > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("box too large");
        }
        this.cells = new byte[(int) volume];
    }

    public static long volume(int x1, int y1, int z1, int x2, int y2, int z2) {
        return (Math.abs((long) x2 - x1) + 1L) * (Math.abs((long) y2 - y1) + 1L) * (Math.abs((long) z2 - z1) + 1L);
    }

    public boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    int index(int x, int y, int z) {
        return ((x - minX) * sizeY + (y - minY)) * sizeZ + (z - minZ);
    }

    public void set(int x, int y, int z, byte kind) {
        cells[index(x, y, z)] = kind;
    }

    /** The cell's kind; outside the box, {@link #SOLID}. */
    public byte get(int x, int y, int z) {
        return contains(x, y, z) ? cells[index(x, y, z)] : SOLID;
    }

    public int volume() {
        return cells.length;
    }

    /**
     * The top of a {@link #SOLID} cell's collision, in sixteenths of a block, for blocks lower than a
     * full one: a bottom slab is 8, a carpet 1. Null until one is set; a cell with none set is 16.
     * Only a fractional walk {@code step} reads these (#199): whole-block steps count cells, as the
     * builder's checks do.
     */
    private byte[] tops;

    /** The highest top a cell's collision is taken to reach, in sixteenths: a fence's or a wall's 1.5 blocks and a little. */
    public static final int MAX_TOP = 32;

    /**
     * Records a solid cell whose collision stops short of the cell's top, in sixteenths (1..15), or
     * reaches past it (17..{@link #MAX_TOP}): a fence or a wall is 24, a block and a half, which nobody
     * steps or jumps onto from the floor beside it (#228).
     */
    public void setTop(int x, int y, int z, int sixteenths) {
        if (sixteenths == 16 || !contains(x, y, z)) {
            return;
        }
        if (tops == null) {
            tops = new byte[cells.length];
        }
        tops[index(x, y, z)] = (byte) Math.max(1, Math.min(MAX_TOP, sixteenths));
    }

    /** Whether a cell's collision reaches past its top: something taller than a block, a fence or a wall. */
    public boolean tall(int x, int y, int z) {
        return top(x, y, z) > 16;
    }

    /** The top of a cell's collision in sixteenths: 16 unless {@link #setTop} said otherwise. */
    public int top(int x, int y, int z) {
        if (tops == null || !contains(x, y, z)) {
            return 16;
        }
        byte top = tops[index(x, y, z)];
        return top == 0 ? 16 : top;
    }

    /** Where a person standing in a cell stands, in sixteenths of a block: the top of the cell below. */
    public int floor(int x, int y, int z) {
        return (y - 1) * 16 + top(x, y - 1, z);
    }

    /** Quadrants of a cell seen from above, for {@link #setQuadrantTops}: north is -z, west is -x. */
    public static final int NW = 0;
    public static final int NE = 1;
    public static final int SW = 2;
    public static final int SE = 3;

    /**
     * Collision tops per quadrant, for the solid cells whose top is not level: a stair is 8 on its
     * low half and 16 on its high one (#209). Read only by a fractional walk step, like {@link #tops}.
     */
    private java.util.Map<Integer, int[]> quadrants;

    /** Records a solid cell's top per quadrant ({@link #NW}, {@link #NE}, {@link #SW}, {@link #SE}); a level one is ignored. */
    public void setQuadrantTops(int x, int y, int z, int[] tops) {
        if (tops == null || tops.length != 4 || !contains(x, y, z)
            || (tops[0] == tops[1] && tops[1] == tops[2] && tops[2] == tops[3])) {
            return;
        }
        if (quadrants == null) {
            quadrants = new java.util.HashMap<>();
        }
        quadrants.put(index(x, y, z), tops.clone());
    }

    /** A cell's collision top in one quadrant, in sixteenths: {@link #top} unless the cell is not level. */
    public int quadrantTop(int x, int y, int z, int quadrant) {
        if (quadrants != null && contains(x, y, z)) {
            int[] tops = quadrants.get(index(x, y, z));
            if (tops != null) {
                return tops[quadrant];
            }
        }
        return top(x, y, z);
    }

    /** Where a person stands in one quadrant of a cell, in sixteenths: the top of that quadrant of the cell below. */
    public int floor(int x, int y, int z, int quadrant) {
        return (y - 1) * 16 + quadrantTop(x, y - 1, z, quadrant);
    }

    /**
     * The highest top among the collision boxes over each quadrant ({@link #NW}, {@link #NE},
     * {@link #SW}, {@link #SE}), in sixteenths rounded up. A quadrant no box covers takes the cell's
     * overall top: nothing to stand on there is not a lower floor.
     */
    public static int[] quadrantTopsOf(java.util.List<double[]> boxes) {
        int whole = topOf(boxes);
        int[] tops = new int[4];
        for (int q = 0; q < 4; q++) {
            double fromX = (q & 1) == 0 ? 0.0D : 0.5D;
            double fromZ = (q & 2) == 0 ? 0.0D : 0.5D;
            double top = -1.0D;
            for (double[] box : boxes) {
                if (box[0] < fromX + 0.5D && box[3] > fromX && box[2] < fromZ + 0.5D && box[5] > fromZ) {
                    top = Math.max(top, box[4]);
                }
            }
            tops[q] = top < 0.0D ? whole : Math.max(1, Math.min(MAX_TOP, (int) Math.ceil(top * 16.0D - 1e-6D)));
        }
        return tops;
    }

    /**
     * The highest top among collision boxes in the cell's own space (0 its bottom, 1 its top), in
     * sixteenths rounded up; past 16 for a box that reaches into the cell above, up to {@link #MAX_TOP}.
     */
    public static int topOf(java.util.List<double[]> boxes) {
        double top = 0.0D;
        for (double[] box : boxes) {
            top = Math.max(top, box[4]);
        }
        return Math.max(1, Math.min(MAX_TOP, (int) Math.ceil(top * 16.0D - 1e-6D)));
    }

    public long count(byte kind) {
        long n = 0;
        for (byte cell : cells) {
            if (kind(cell) == kind) {
                n++;
            }
        }
        return n;
    }
}
