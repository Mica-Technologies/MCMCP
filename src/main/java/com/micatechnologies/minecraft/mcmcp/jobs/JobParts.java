package com.micatechnologies.minecraft.mcmcp.jobs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.regions.CellKey;
import com.micatechnologies.minecraft.mcmcp.regions.CommandOps;
import com.micatechnologies.minecraft.mcmcp.regions.YRange;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Splits a job's arguments into parts that each fit one ordinary tool call, and folds the parts'
 * results back into one set of totals.
 *
 * <p>A part is exactly the call a script would have made by hand: the same tool, the same arguments,
 * a slice of the list or the box. That keeps every tool's own checks, limits and undo points, and means
 * a job does nothing a sequence of calls could not.
 *
 * <p>Pure: JSON in, JSON out.
 */
public final class JobParts {

    private JobParts() {
    }

    /** The kinds a job may be, and the tool each runs. */
    public static final String[][] KINDS = {
        {"apply_ops", "server_apply_ops"},
        {"set_blocks", "server_set_blocks"},
        {"get_blocks", "server_get_blocks"},
        // A search or a count too wide for one call with load: true, a square of chunks at a time.
        {"find_blocks", "server_find_blocks"},
        {"count_blocks", "server_count_blocks"},
        {"relight", "server_relight"},
        {"test", "server_run_test"},
        {"pregen", "server_pregen_chunks"},
        // A plan too wide to draw within one call's time (#226): one part, drawn at the server's pace.
        {"plan_view", "server_plan_view"},
        // A surface read over an area of any size (#230), a tile at a time, merged into one file at the end.
        {"surface", "server_get_blocks"},
        // Expanded to ops when submitted (it needs the world's components), then run as an op replay.
        {"build", "server_apply_ops"},
        // Whole chunks (#260): a region file a part, sharing one backup; an export a region a part; a
        // regeneration a square of at most 256 chunks a part.
        {"import_regions", "server_import_regions"},
        {"export_regions", "server_export_regions"},
        {"regen_chunks", "server_regen_chunks"},
    };

    /** A regeneration part is at most this many chunks on a side: the 256 one call takes. */
    static final int REGEN_PART_SIDE = 16;

    /** A pregeneration part is at most this many chunks on a side: about a region file's quarter. */
    static final int PREGEN_PART_SIDE = 16;

    /** The furthest a pregeneration radius may reach, in blocks. */
    public static final int MAX_PREGEN_RADIUS = 16_384;

    @Nullable
    public static String toolFor(String kind) {
        for (String[] pair : KINDS) {
            if (pair[0].equals(kind)) {
                return pair[1];
            }
        }
        return null;
    }

    /** The server's limits a part must fit. */
    public static final class Limits {
        final long writeCells;
        final long replayCells;
        final long listPlacements;
        final long fillCells;
        final long readCells;
        final long relightCells;
        /** The y the job's world has (#248): a box's y left out, and its clamp, come from it. */
        final YRange height;

        public Limits(long writeCells, long replayCells, long listPlacements, long fillCells, long readCells,
                      long relightCells) {
            this(writeCells, replayCells, listPlacements, fillCells, readCells, relightCells, YRange.VANILLA);
        }

        public Limits(long writeCells, long replayCells, long listPlacements, long fillCells, long readCells,
                      long relightCells, YRange height) {
            this.writeCells = writeCells;
            this.replayCells = replayCells;
            this.listPlacements = listPlacements;
            this.fillCells = fillCells;
            this.readCells = readCells;
            this.relightCells = relightCells;
            this.height = height;
        }
    }

    /** One part: a tool call's arguments, and where it sits in the whole. */
    public static final class Part {
        public final int index;
        public final JsonObject args;
        /** For an op replay: the index of this part's first op in the whole list. */
        public final int opOffset;
        /** For an op replay: the index of this part's last op. -1 otherwise. */
        public final int lastOp;
        /** For a box split: the part's box. Null otherwise. */
        @Nullable
        public final JsonObject region;

        Part(int index, JsonObject args, int opOffset, int lastOp, @Nullable JsonObject region) {
            this.index = index;
            this.args = args;
            this.opOffset = opOffset;
            this.lastOp = lastOp;
            this.region = region;
        }
    }

    /**
     * The parts of a job.
     *
     * @throws IllegalArgumentException with a message for the caller when the arguments cannot be split
     */
    public static List<Part> split(String kind, JsonObject args, Limits limits) {
        return split(kind, args, limits, null);
    }

    /**
     * Where a block's other half is, for the blocks that are two cells: so that no part of a write ends
     * between the two (#271). {dx, dy, dz}, or null for a block of one cell, or one not known.
     */
    public interface Halves {

        /** @param block a palette entry, or an item of {@code blocks} */
        @Nullable
        int[] ofBlock(JsonElement block);

        @Nullable
        int[] ofOp(CommandOps.Op op);
    }

    /** As above; {@code halves} keeps two-part blocks whole, and null cuts anywhere. */
    public static List<Part> split(String kind, JsonObject args, Limits limits, @Nullable Halves halves) {
        if (halves != null && !Json.getBoolean(args, "pairTwoPart", true)) {
            // Every cell is written as given, so there is no pair to part.
            halves = null;
        }
        switch (kind) {
            case "apply_ops":
                return splitOps(args, limits.replayCells, halves);
            case "set_blocks":
                return splitWrite(args, limits, halves);
            case "get_blocks":
                return splitBox(args, limits.readCells, limits.height);
            case "relight":
                return splitBox(args, limits.relightCells, limits.height);
            case "find_blocks":
            case "count_blocks":
                return splitColumns(args);
            case "surface": {
                JsonObject surface = copy(args);
                surface.addProperty("mode", "surface");
                return splitColumns(surface);
            }
            case "test":
                // A script is one run: its own steps are its pace, and it restores as a whole.
                return Collections.singletonList(new Part(0, args, 0, -1, null));
            case "plan_view": {
                // One picture, drawn whole: its own walk loads a piece at a time. The image goes to its
                // file; a job keeps no image in memory, only the reply with the file's path.
                JsonObject plan = copy(args);
                plan.addProperty("inline", false);
                return Collections.singletonList(new Part(0, plan, 0, -1, null));
            }
            case "pregen":
                return splitPregen(args);
            case "import_regions":
                return splitRegions(args, true);
            case "export_regions":
                return args.has("regions") ? splitRegions(args, false) : splitChunkBox(args, 32, "export_regions");
            case "regen_chunks":
                return splitChunkBox(args, REGEN_PART_SIDE, "regen_chunks");
            default:
                throw new IllegalArgumentException("'kind' is one of " + kindList() + ".");
        }
    }

    /**
     * Whether a kind is one call whose reply is kept whole, rather than counts summed over parts: a
     * test's verdict, a plan's path and legend.
     */
    public static boolean keepsWhole(String kind) {
        return "test".equals(kind) || "plan_view".equals(kind);
    }

    /** Whether a kind's part results are kept as pages to read back, each with its region. */
    public static boolean keepsPages(String kind) {
        return "get_blocks".equals(kind) || "find_blocks".equals(kind) || "count_blocks".equals(kind)
            || "surface".equals(kind);
    }

    /** The side of a search part, in blocks: 256 chunks, half of what one call may load. */
    static final int SEARCH_PART_SIDE = 256;

    /**
     * Splits a search or a count over a box into parts {@link #SEARCH_PART_SIDE} blocks square, each
     * the whole of the box's height: its cost is its chunks, not its cells. The parts are aligned to
     * the chunk grid, so no chunk is in two parts.
     */
    private static List<Part> splitColumns(JsonObject args) {
        if (!args.has("x") || !args.has("z") || !args.has("toX") || !args.has("toZ")) {
            throw new IllegalArgumentException("A find_blocks, count_blocks or surface job is over a box: give x, z, "
                + "toX and toZ, and y and toY to bound its height.");
        }
        int x1 = Json.getInt(args, "x", 0);
        int z1 = Json.getInt(args, "z", 0);
        int x2 = Json.getInt(args, "toX", x1);
        int z2 = Json.getInt(args, "toZ", z1);
        int minX = Math.min(x1, x2);
        int maxX = Math.max(x1, x2);
        int minZ = Math.min(z1, z2);
        int maxZ = Math.max(z1, z2);
        List<Part> parts = new ArrayList<>();
        for (long tileZ = Math.floorDiv(minZ, SEARCH_PART_SIDE); tileZ * SEARCH_PART_SIDE <= maxZ; tileZ++) {
            for (long tileX = Math.floorDiv(minX, SEARCH_PART_SIDE); tileX * SEARCH_PART_SIDE <= maxX; tileX++) {
                if (parts.size() >= MAX_PARTS) {
                    throw new IllegalArgumentException("That box makes more than " + MAX_PARTS + " parts, which is "
                        + "more than one job runs. Submit it as several jobs over smaller boxes.");
                }
                int fromX = (int) Math.max(minX, tileX * SEARCH_PART_SIDE);
                int fromZ = (int) Math.max(minZ, tileZ * SEARCH_PART_SIDE);
                int toX = (int) Math.min(maxX, tileX * SEARCH_PART_SIDE + SEARCH_PART_SIDE - 1);
                int toZ = (int) Math.min(maxZ, tileZ * SEARCH_PART_SIDE + SEARCH_PART_SIDE - 1);
                JsonObject part = copy(args);
                JsonObject region = new JsonObject();
                region.addProperty("x", fromX);
                region.addProperty("z", fromZ);
                region.addProperty("toX", toX);
                region.addProperty("toZ", toZ);
                for (Map.Entry<String, JsonElement> entry : region.entrySet()) {
                    part.add(entry.getKey(), entry.getValue());
                }
                parts.add(new Part(parts.size(), part, 0, -1, region));
            }
        }
        return parts;
    }

    /** The kinds, for messages. */
    public static String kindList() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < KINDS.length; i++) {
            text.append(i == 0 ? "" : i == KINDS.length - 1 ? " or " : ", ").append(KINDS[i][0]);
        }
        return text.toString();
    }

    /**
     * A pregeneration area as a block box {@code {minX, minZ, maxX, maxZ}}: from x, z, toX, toZ, or
     * from centerX, centerZ and radius (a square, which is what generation works in).
     *
     * @throws IllegalArgumentException with a message for the caller
     */
    public static int[] pregenBox(JsonObject args) {
        if (args.has("radius")) {
            int radius = Json.getInt(args, "radius", 0);
            if (radius < 0 || radius > MAX_PREGEN_RADIUS) {
                throw new IllegalArgumentException("'radius' is 0 to " + MAX_PREGEN_RADIUS + " blocks.");
            }
            if (args.has("x") || args.has("toX")) {
                throw new IllegalArgumentException("Give centerX, centerZ and radius, or x, z, toX and toZ; not both.");
            }
            int centerX = Json.getInt(args, "centerX", 0);
            int centerZ = Json.getInt(args, "centerZ", 0);
            return new int[] {centerX - radius, centerZ - radius, centerX + radius, centerZ + radius};
        }
        if (!args.has("x") || !args.has("z")) {
            throw new IllegalArgumentException("Give x, z, toX and toZ (blocks), or centerX, centerZ and radius.");
        }
        int x = Json.getInt(args, "x", 0);
        int z = Json.getInt(args, "z", 0);
        int toX = Json.getInt(args, "toX", x);
        int toZ = Json.getInt(args, "toZ", z);
        long span = Math.max(Math.abs((long) toX - x), Math.abs((long) toZ - z));
        if (span > 2L * MAX_PREGEN_RADIUS) {
            throw new IllegalArgumentException("That box is " + span + " blocks across; at most "
                + 2 * MAX_PREGEN_RADIUS + ".");
        }
        return new int[] {Math.min(x, toX), Math.min(z, toZ), Math.max(x, toX), Math.max(z, toZ)};
    }

    /**
     * Squares of {@link #PREGEN_PART_SIDE} chunks, rows in order of z, each as the block box of its
     * chunks. Each part generates a margin of one chunk on its +x and +z sides so its own edges
     * populate, and the next part loads that margin back to populate it in turn.
     */
    private static List<Part> splitPregen(JsonObject args) {
        int[] box = pregenBox(args);
        int minCX = box[0] >> 4;
        int minCZ = box[1] >> 4;
        int maxCX = box[2] >> 4;
        int maxCZ = box[3] >> 4;
        List<Part> parts = new ArrayList<>();
        for (int cz = minCZ; cz <= maxCZ; cz += PREGEN_PART_SIDE) {
            for (int cx = minCX; cx <= maxCX; cx += PREGEN_PART_SIDE) {
                int toCX = Math.min(maxCX, cx + PREGEN_PART_SIDE - 1);
                int toCZ = Math.min(maxCZ, cz + PREGEN_PART_SIDE - 1);
                JsonObject part = copy(args);
                part.remove("centerX");
                part.remove("centerZ");
                part.remove("radius");
                part.addProperty("x", cx << 4);
                part.addProperty("z", cz << 4);
                part.addProperty("toX", (toCX << 4) + 15);
                part.addProperty("toZ", (toCZ << 4) + 15);
                parts.add(new Part(parts.size(), part, 0, -1, null));
            }
        }
        return parts;
    }

    /**
     * One part a region file, each with {@code region: [rx, rz]} for an import or {@code regions:
     * [[rx, rz]]} for an export, in the order given.
     */
    private static List<Part> splitRegions(JsonObject args, boolean importing) {
        JsonArray regions = Json.getArray(args, "regions");
        if (regions == null || regions.size() == 0) {
            throw new IllegalArgumentException("A region job needs 'regions', [[rx, rz], ...] (an import from an "
                + "inbox group lists the group's region files when it is left out).");
        }
        if (regions.size() > MAX_PARTS) {
            throw new IllegalArgumentException(regions.size() + " regions are more than one job runs (" + MAX_PARTS
                + "). Submit them as several jobs.");
        }
        List<Part> parts = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (JsonElement element : regions) {
            if (!element.isJsonArray() || element.getAsJsonArray().size() != 2) {
                throw new IllegalArgumentException("Each of 'regions' is [rx, rz].");
            }
            JsonArray region = element.getAsJsonArray();
            int rx;
            int rz;
            try {
                rx = region.get(0).getAsInt();
                rz = region.get(1).getAsInt();
            }
            catch (RuntimeException e) {
                throw new IllegalArgumentException("Each of 'regions' is [rx, rz], two whole numbers.");
            }
            if (!seen.add(rx + "," + rz)) {
                continue;
            }
            JsonArray one = new JsonArray();
            one.add(rx);
            one.add(rz);
            JsonObject part = copy(args);
            part.remove("regions");
            if (importing) {
                part.add("region", one);
            }
            else {
                JsonArray list = new JsonArray();
                list.add(one);
                part.add("regions", list);
            }
            JsonObject where = new JsonObject();
            where.add("region", one);
            parts.add(new Part(parts.size(), part, 0, -1, where));
        }
        return parts;
    }

    /** A box of chunks ({@code chunks: {x, z, toX, toZ}}) cut into squares of {@code side} chunks, grid-aligned. */
    private static List<Part> splitChunkBox(JsonObject args, int side, String kind) {
        JsonObject box = Json.getObject(args, "chunks");
        if (box == null || !box.has("x") || !box.has("z")) {
            throw new IllegalArgumentException("A " + kind + " job needs 'chunks', {x, z, toX, toZ} in chunk "
                + "coordinates" + ("export_regions".equals(kind) ? ", or 'regions'." : "."));
        }
        int x = Json.getInt(box, "x", 0);
        int z = Json.getInt(box, "z", 0);
        int toX = Json.getInt(box, "toX", x);
        int toZ = Json.getInt(box, "toZ", z);
        int minX = Math.min(x, toX);
        int maxX = Math.max(x, toX);
        int minZ = Math.min(z, toZ);
        int maxZ = Math.max(z, toZ);
        long across = ((long) maxX - minX) / side + 1;
        long down = ((long) maxZ - minZ) / side + 1;
        if (across * down > MAX_PARTS) {
            throw new IllegalArgumentException("That box makes more than " + MAX_PARTS + " parts, which is more than "
                + "one job runs. Submit it as several jobs over smaller boxes.");
        }
        List<Part> parts = new ArrayList<>();
        for (long tz = Math.floorDiv(minZ, side); tz * side <= maxZ; tz++) {
            for (long tx = Math.floorDiv(minX, side); tx * side <= maxX; tx++) {
                if (parts.size() >= MAX_PARTS) {
                    throw new IllegalArgumentException("That box makes more than " + MAX_PARTS + " parts, which is "
                        + "more than one job runs. Submit it as several jobs over smaller boxes.");
                }
                JsonObject piece = new JsonObject();
                piece.addProperty("x", (int) Math.max(minX, tx * side));
                piece.addProperty("z", (int) Math.max(minZ, tz * side));
                piece.addProperty("toX", (int) Math.min(maxX, tx * side + side - 1));
                piece.addProperty("toZ", (int) Math.min(maxZ, tz * side + side - 1));
                JsonObject part = copy(args);
                part.add("chunks", piece);
                parts.add(new Part(parts.size(), part, 0, -1, piece));
            }
        }
        return parts;
    }

    /** Whether two ops each set one half of the same two-part block. */
    private static boolean areHalves(String one, String two, Halves halves) {
        try {
            CommandOps.Op a = CommandOps.parse(one);
            CommandOps.Op b = CommandOps.parse(two);
            if (a.cells() != 1L || b.cells() != 1L || a.block == null || b.block == null) {
                return false;
            }
            CellKey atA = CellKey.of(a.x1, a.y1, a.z1);
            CellKey atB = CellKey.of(b.x1, b.y1, b.z1);
            return PairOrder.areHalves(atA, offset(atA, halves.ofOp(a)), atB, offset(atB, halves.ofOp(b)));
        }
        catch (CommandOps.ParseException e) {
            return false;
        }
    }

    @Nullable
    private static CellKey offset(CellKey at, @Nullable int[] by) {
        return by == null ? null : CellKey.of(at.x + by[0], at.y + by[1], at.z + by[2]);
    }

    private static List<Part> splitOps(JsonObject args, long cap, @Nullable Halves halves) {
        List<String> ops = Json.getStringList(args, "ops");
        if (ops.isEmpty()) {
            throw new IllegalArgumentException("An apply_ops job needs 'ops'.");
        }
        List<Part> parts = new ArrayList<>();
        int start = 0;
        long reach = 0L;
        for (int i = 0; i < ops.size(); i++) {
            long cells = 1L;
            try {
                cells = CommandOps.parse(ops.get(i)).cells();
            }
            catch (CommandOps.ParseException e) {
                // Refused when its part runs, with the reason; it costs nothing to carry.
            }
            boolean full = i > start && (reach + cells > cap || i - start >= 50_000);
            if (full) {
                // Ops keep their order, so only halves next to each other can be kept together: the cut goes
                // before the first of them. Apart, the write's own look at the standing half has to do.
                boolean between = halves != null && i - 1 > start && areHalves(ops.get(i - 1), ops.get(i), halves);
                int cut = between ? i - 1 : i;
                parts.add(opsPart(parts.size(), args, ops, start, cut));
                start = cut;
                reach = between ? 1L : 0L;
            }
            reach += cells;
        }
        parts.add(opsPart(parts.size(), args, ops, start, ops.size()));
        return parts;
    }

    private static Part opsPart(int index, JsonObject args, List<String> ops, int from, int to) {
        JsonObject part = copy(args);
        part.add("ops", Json.arrayOfStrings(ops.subList(from, to)));
        return new Part(index, part, from, to - 1, null);
    }

    /** The cells of a palette write or a placement list in pieces that part no two halves; null when none could be. */
    @Nullable
    private static List<int[]> wholePairs(JsonObject args, @Nullable Halves halves, int most) {
        if (halves == null) {
            return null;
        }
        CellKey[] at;
        CellKey[] partner;
        boolean any = false;
        try {
            if (args.has("cells")) {
                JsonArray palette = Json.getArray(args, "palette");
                JsonArray cells = args.getAsJsonArray("cells");
                int stride = args.has("expectPalette") ? 5 : 4;
                if (palette == null || cells.size() % stride != 0) {
                    return null;
                }
                int[][] offsets = new int[palette.size()][];
                for (int i = 0; i < offsets.length; i++) {
                    offsets[i] = halves.ofBlock(palette.get(i));
                    any |= offsets[i] != null;
                }
                if (!any) {
                    return null;
                }
                at = new CellKey[cells.size() / stride];
                partner = new CellKey[at.length];
                for (int i = 0; i < at.length; i++) {
                    at[i] = CellKey.of(cells.get(i * stride).getAsInt(), cells.get(i * stride + 1).getAsInt(),
                        cells.get(i * stride + 2).getAsInt());
                    int index = cells.get(i * stride + 3).getAsInt();
                    partner[i] = index < 0 || index >= offsets.length ? null : offset(at[i], offsets[index]);
                }
            }
            else {
                JsonArray blocks = args.getAsJsonArray("blocks");
                at = new CellKey[blocks.size()];
                partner = new CellKey[at.length];
                for (int i = 0; i < at.length; i++) {
                    JsonObject item = blocks.get(i).getAsJsonObject();
                    at[i] = CellKey.of(Json.getInt(item, "x", 0), Json.getInt(item, "y", 0), Json.getInt(item, "z", 0));
                    partner[i] = offset(at[i], halves.ofBlock(item));
                    any |= partner[i] != null;
                }
                if (!any) {
                    return null;
                }
            }
        }
        catch (RuntimeException e) {
            // Something in it is not what it should be: its part says what, when it runs.
            return null;
        }
        return PairOrder.pieces(at, partner, most);
    }

    private static List<Part> piecesOf(JsonObject args, String field, int stride, List<int[]> pieces) {
        JsonArray all = args.getAsJsonArray(field);
        List<Part> parts = new ArrayList<>(pieces.size());
        for (int[] piece : pieces) {
            JsonArray slice = new JsonArray();
            for (int cell : piece) {
                for (int i = 0; i < stride; i++) {
                    slice.add(all.get(cell * stride + i));
                }
            }
            JsonObject part = copy(args);
            part.add(field, slice);
            parts.add(new Part(parts.size(), part, 0, -1, null));
        }
        return parts;
    }

    private static List<Part> splitWrite(JsonObject args, Limits limits, @Nullable Halves halves) {
        if (args.has("cells")) {
            JsonArray cells = args.getAsJsonArray("cells");
            int stride = args.has("expectPalette") ? 5 : 4;
            long perPart = Math.max(1L, limits.writeCells) * stride;
            if (cells.size() <= perPart) {
                return Collections.singletonList(new Part(0, args, 0, -1, null));
            }
            List<int[]> whole = wholePairs(args, halves, (int) Math.min(Integer.MAX_VALUE, perPart / stride));
            if (whole != null) {
                return piecesOf(args, "cells", stride, whole);
            }
            List<Part> parts = new ArrayList<>();
            for (int from = 0; from < cells.size(); from += perPart) {
                JsonObject part = copy(args);
                JsonArray slice = new JsonArray();
                for (int i = from; i < Math.min(cells.size(), from + perPart); i++) {
                    slice.add(cells.get(i));
                }
                part.add("cells", slice);
                parts.add(new Part(parts.size(), part, 0, -1, null));
            }
            return parts;
        }
        if (args.has("blocks")) {
            JsonArray blocks = args.getAsJsonArray("blocks");
            List<int[]> whole = blocks.size() <= limits.listPlacements ? null
                : wholePairs(args, halves, (int) Math.min(Integer.MAX_VALUE, limits.listPlacements));
            if (whole != null) {
                return piecesOf(args, "blocks", 1, whole);
            }
            List<Part> parts = new ArrayList<>();
            for (int from = 0; from < Math.max(1, blocks.size()); from += limits.listPlacements) {
                JsonObject part = copy(args);
                JsonArray slice = new JsonArray();
                for (int i = from; i < Math.min(blocks.size(), from + limits.listPlacements); i++) {
                    slice.add(blocks.get(i));
                }
                part.add("blocks", slice);
                parts.add(new Part(parts.size(), part, 0, -1, null));
            }
            return parts;
        }
        if (args.has("indices")) {
            return Collections.singletonList(new Part(0, args, 0, -1, null));
        }
        // Fill mode: y defaults to itself rather than the whole column.
        int y = Json.getInt(args, "y", 0);
        JsonObject withY = copy(args);
        if (!withY.has("toY")) {
            withY.addProperty("toY", y);
        }
        return splitBox(withY, limits.fillCells, y, y, limits.height);
    }

    /** Splits a box into parts of at most {@code maxCells}: by layers, then rows, then columns. */
    private static List<Part> splitBox(JsonObject args, long maxCells, YRange height) {
        return splitBox(args, maxCells, height.min, height.max, height);
    }

    private static List<Part> splitBox(JsonObject args, long maxCells, int defaultY, int defaultToY, YRange height) {
        if (!args.has("x") || !args.has("z")) {
            throw new IllegalArgumentException("A box job needs x and z, and usually y, toX, toY, toZ.");
        }
        int x1 = Json.getInt(args, "x", 0);
        int z1 = Json.getInt(args, "z", 0);
        int y1 = Json.getInt(args, "y", defaultY);
        int x2 = Json.getInt(args, "toX", x1);
        int z2 = Json.getInt(args, "toZ", z1);
        int y2 = Json.getInt(args, "toY", args.has("y") ? y1 : defaultToY);
        int minX = Math.min(x1, x2);
        int maxX = Math.max(x1, x2);
        int minY = Math.max(height.min, Math.min(y1, y2));
        int maxY = Math.min(height.max, Math.max(y1, y2));
        int minZ = Math.min(z1, z2);
        int maxZ = Math.max(z1, z2);
        long sizeX = maxX - minX + 1L;
        long sizeZ = maxZ - minZ + 1L;
        long layer = sizeX * sizeZ;
        List<Part> parts = new ArrayList<>();
        if (layer <= maxCells) {
            int layers = (int) Math.max(1L, maxCells / layer);
            for (int y = minY; y <= maxY; y += layers) {
                parts.add(boxPart(parts.size(), args, minX, y, minZ, maxX, Math.min(maxY, y + layers - 1), maxZ));
            }
            return parts;
        }
        if (sizeX <= maxCells) {
            int rows = (int) Math.max(1L, maxCells / sizeX);
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z += rows) {
                    parts.add(boxPart(parts.size(), args, minX, y, z, maxX, y, Math.min(maxZ, z + rows - 1)));
                }
            }
            return parts;
        }
        for (int y = minY; y <= maxY; y++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (long x = minX; x <= maxX; x += maxCells) {
                    parts.add(boxPart(parts.size(), args, (int) x, y, z, (int) Math.min(maxX, x + maxCells - 1), y, z));
                }
            }
        }
        return parts;
    }

    /** The most parts one job is cut into. A job of more is a box no one meant. */
    static final int MAX_PARTS = 50_000;

    private static Part boxPart(int index, JsonObject args, int x1, int y1, int z1, int x2, int y2, int z2) {
        if (index >= MAX_PARTS) {
            // Counted as the parts are made, inside the loops that make them: counted afterwards, a box
            // millions of parts large was built first, under the lock every other job call waits on.
            throw new IllegalArgumentException("That box makes more than " + MAX_PARTS + " parts, which is more "
                + "than one job runs. Submit it as several jobs over smaller boxes.");
        }
        JsonObject part = copy(args);
        JsonObject region = new JsonObject();
        region.addProperty("x", x1);
        region.addProperty("y", y1);
        region.addProperty("z", z1);
        region.addProperty("toX", x2);
        region.addProperty("toY", y2);
        region.addProperty("toZ", z2);
        for (Map.Entry<String, JsonElement> entry : region.entrySet()) {
            part.add(entry.getKey(), entry.getValue());
        }
        return new Part(index, part, 0, -1, region);
    }

    public static JsonObject copy(JsonObject args) {
        JsonObject copy = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : args.entrySet()) {
            copy.add(entry.getKey(), entry.getValue());
        }
        return copy;
    }

    /** The region kinds' nested counts, summed across parts. */
    private static final String[] REGION_COUNTS = {"chunks", "tileEntities", "verify", "backup", "blocksByMod"};
    /** The region kinds' chunk lists, kept across parts. */
    private static final String[] REGION_LISTS = {"pendingChunks", "failedChunks", "mismatchedChunks",
        "malformedChunks", "keptChunks", "changedSinceExportChunks", "files"};

    /** Whether a kind is one of the whole-chunk kinds, whose results nest their counts. */
    static boolean isRegionKind(String kind) {
        return "import_regions".equals(kind) || "export_regions".equals(kind) || "regen_chunks".equals(kind);
    }

    /**
     * As {@link #fold(JsonObject, JsonArray, JsonObject, int)}, and for the whole-chunk kinds their nested
     * counts summed too ({@code chunks.replaced}, {@code backup.bytes} ...), their chunk lists kept, and
     * the backup's id kept once as the job's undo point.
     */
    static void fold(String kind, JsonObject totals, JsonArray lists, JsonObject result, int opOffset) {
        fold(totals, lists, result, opOffset);
        if (!isRegionKind(kind)) {
            return;
        }
        for (String name : REGION_COUNTS) {
            JsonObject nested = Json.getObject(result, name);
            if (nested == null) {
                continue;
            }
            JsonObject sums = Json.getObject(totals, name);
            if (sums == null) {
                sums = new JsonObject();
                totals.add(name, sums);
            }
            for (Map.Entry<String, JsonElement> entry : nested.entrySet()) {
                JsonElement value = entry.getValue();
                if (!value.isJsonPrimitive()) {
                    continue;
                }
                if (value.getAsJsonPrimitive().isNumber()) {
                    JsonElement before = sums.get(entry.getKey());
                    double sum = (before == null || !before.isJsonPrimitive() ? 0.0D : before.getAsDouble())
                        + value.getAsDouble();
                    sums.add(entry.getKey(), sum == Math.rint(sum) ? new JsonPrimitive((long) sum)
                        : new JsonPrimitive(sum));
                }
                else if (!sums.has(entry.getKey())) {
                    // A backup's id: the same in every part.
                    sums.add(entry.getKey(), value);
                }
            }
        }
        for (String name : REGION_LISTS) {
            JsonArray list = Json.getArray(result, name);
            if (list == null) {
                continue;
            }
            for (JsonElement item : list) {
                if (lists.size() >= MAX_LISTED) {
                    return;
                }
                if (item.isJsonObject()) {
                    JsonObject copy = copy(item.getAsJsonObject());
                    copy.addProperty("list", name);
                    lists.add(copy);
                }
            }
        }
        JsonObject backup = Json.getObject(result, "backup");
        String id = backup == null ? null : Json.getString(backup, "id", null);
        if (id != null && lists.size() < MAX_LISTED) {
            for (JsonElement item : lists) {
                if (item.isJsonObject() && id.equals(Json.getString(item.getAsJsonObject(), "undoPoint", null))) {
                    return;
                }
            }
            JsonObject undo = new JsonObject();
            undo.addProperty("list", "undoPoints");
            undo.addProperty("undoPoint", id);
            lists.add(undo);
        }
    }

    /** Adds a part's {@code light} block: its counts summed, the first few chunks whose light was cut kept. */
    private static void foldLight(JsonObject totals, @Nullable JsonObject light) {
        if (light == null) {
            return;
        }
        JsonObject all = Json.getObject(totals, "light");
        if (all == null) {
            all = new JsonObject();
            totals.add("light", all);
        }
        for (String name : new String[] {"settled", "cutAtUnloaded"}) {
            if (light.has(name)) {
                all.addProperty(name, Json.getLong(all, name, 0L) + Json.getLong(light, name, 0L));
            }
        }
        JsonArray chunks = Json.getArray(light, "chunks");
        if (chunks != null) {
            JsonArray listed = Json.getArray(all, "chunks");
            if (listed == null) {
                listed = new JsonArray();
                all.add("chunks", listed);
            }
            for (JsonElement chunk : chunks) {
                if (listed.size() < 20 && !listed.contains(chunk)) {
                    listed.add(chunk);
                }
            }
        }
    }

    /** List fields of a part's result worth keeping across parts, at most this many items in all. */
    private static final String[] LISTS = {"refusedOps", "refusedAt", "conflictAt", "conflictList", "failedList"};
    private static final int MAX_LISTED = 100;

    /**
     * Adds a part's result to the job's totals: every top-level number summed, the lists of refusals
     * appended (an op's line made relative to the whole list), the undo point remembered.
     */
    static void fold(JsonObject totals, JsonArray lists, JsonObject result, int opOffset) {
        for (Map.Entry<String, JsonElement> entry : result.entrySet()) {
            JsonElement value = entry.getValue();
            if ("dimension".equals(entry.getKey()) || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                continue;
            }
            JsonElement before = totals.get(entry.getKey());
            double sum = (before == null ? 0.0D : before.getAsDouble()) + value.getAsDouble();
            totals.add(entry.getKey(), sum == Math.rint(sum) ? new JsonPrimitive((long) sum) : new JsonPrimitive(sum));
        }
        foldLight(totals, Json.getObject(result, "light"));
        for (String name : LISTS) {
            JsonElement list = result.get(name);
            if (list == null || !list.isJsonArray()) {
                continue;
            }
            for (JsonElement item : list.getAsJsonArray()) {
                if (lists.size() >= MAX_LISTED) {
                    return;
                }
                if (item.isJsonObject()) {
                    JsonObject copy = copy(item.getAsJsonObject());
                    if (copy.has("line")) {
                        copy.addProperty("line", copy.get("line").getAsInt() + opOffset);
                    }
                    copy.addProperty("list", name);
                    lists.add(copy);
                }
            }
        }
        if (result.has("undoPoint") && lists.size() < MAX_LISTED) {
            JsonObject undo = new JsonObject();
            undo.addProperty("list", "undoPoints");
            undo.add("undoPoint", result.get("undoPoint"));
            lists.add(undo);
        }
    }
}
