package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.BuildTarget;
import com.micatechnologies.minecraft.mcmcp.regions.SpaceChecks;
import com.micatechnologies.minecraft.mcmcp.regions.TargetStore;
import com.micatechnologies.minecraft.mcmcp.regions.VoxelGrid;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.BlockDoor;
import net.minecraft.block.BlockFenceGate;
import net.minecraft.block.BlockTrapDoor;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;

/**
 * Space checks on a live building: is the inside sealed, and can people walk where they should and only
 * there. Every fit-out agent wrote its own walk check and every building got a watertight script; this
 * is one call each, with counts and clusters back (#138 plan, Phase 1).
 *
 * <p>The world is read once into a {@link VoxelGrid} on the game thread, in slices, and checked off it.
 * A cell is open when it has no collision box (air, lighting helpers, torches, signs), a door when it is
 * a door, trapdoor or gate, and solid otherwise: glass, panes, fences and slabs close an enclosure,
 * which is what makes them designed openings rather than holes.
 */
public final class ServerSpaceTools {

    /** Most cells one check reads. */
    static final long MAX_CELLS = 16_000_000L;
    private static final long SLICE_NANOS = 25_000_000L;

    private ServerSpaceTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_check_enclosure")
            .title("Check a building is sealed")
            .description("Flood the air inside a building from one or more inside cells and report leaks: interior "
                + "air touching air that is obviously outside (open sky straight up, or a clear line to the box "
                + "edge along x or z). Doors, glass, panes, fences and slabs are closed, so only real holes "
                + "leak. Leaks come back as clusters (count, bbox, one sample), largest first. Give the box, or a "
                + "target (server_target) whose bounds plus 'margin' are used. openZones are designed open-air "
                + "spaces (roof decks, terraces, atria) that count as outside. separate: true floods each seed "
                + "on its own and says which other seeds it reaches: suites that open into each other.")
            .schema(spaceSchema(JsonSchema.object())
                .property("openZones", described("array", "Boxes [x1, y1, z1, x2, y2, z2] of designed open-air space, "
                    + "counted as outside."))
                .build())
            .serverOnly()
            .readOnly()
            .handler(context -> check(context, true))
            .build());

        McpRegistry.registerTool(McpTool.named("server_check_walk")
            .title("Check where people can walk")
            .description("Flood where a person can walk from seeds (a lift lobby, front doors): a cell is standable "
                + "when it and the headroom above are clear and the cell below is solid, and a step moves to a "
                + "neighbour up to 'step' blocks higher or lower. A block that collides only along its cell's "
                + "edges (a railing, a wall handrail, a ladder) leaves the cell clear and stops only the steps "
                + "across those edges, so a guard that blocks a landing shows as one. Reports how many cells each door mode reaches "
                + "(doors 'open', 'closed' or 'both'), and the standable places nobody can reach, as clusters "
                + "(a room with no way in), at least minCluster cells each so furniture tops are left out. "
                + "probes name one cell per room and come back as unreachedProbes per flood: the exact check "
                + "that every room is reached. separate: true floods each seed alone with doors closed and says "
                + "which other seeds and probes it reaches: homes or suites that open into each other.")
            .schema(spaceSchema(JsonSchema.object())
                .integer("headroom", "Clear cells needed to stand. Default 2.", 1, 4)
                .number("step", "Most blocks up or down in one move. Default 1. A whole number counts "
                    + "cells. 0.5 proves a step-free route: it measures each block's real height, so a "
                    + "half-slab ramp, a carpet or a snow layer passes and a full-block step does not.", 0.0D, 2.0D)
                .enumeration("doors", "Doors open, closed, or both (two floods). Default both.", "open", "closed", "both")
                .property("probes", described("array", "Cells that must be reached, one per room: {name, at: [x, y, z]} "
                    + "or [x, y, z]. Snapped like seeds."))
                .integer("minCluster", "Unreached areas smaller than this are not listed or counted as areas (the "
                    + "tops of wardrobes and counters); smallAreas counts them. Default 6.", 1, 1000)
                .array("floorY", "Only report unreached places at these standing y levels (the floors), e.g. [174].",
                    Json.obj("type", "integer"))
                .build())
            .serverOnly()
            .readOnly()
            .handler(context -> check(context, false))
            .build());
    }

    private static JsonSchema spaceSchema(JsonSchema schema) {
        return ServerChunkTools.loadArgument(schema
            .array("box", "The box [x1, y1, z1, x2, y2, z2] to check. Or give 'target'.", Json.obj("type", "integer"))
            .string("target", "Instead of box: a build target or pattern whose bounds, plus margin, are the box.")
            .integer("margin", "With target: blocks added round its bounds. Default 2.", 0, 32)
            .integer("dimension", "Dimension id, with box. Default 0.")
            .property("seeds", described("array", "Where to start: [x, y, z] each, or {name, at: [x, y, z]} to have "
                + "results named."))
            .bool("separate", "Flood each seed on its own and report which other seeds it reaches.")
            .bool("snap", "Move a seed that is not standable (walk) or not in air (enclosure) to the nearest one "
                + "within 3 blocks, and say where in 'snapped'. Default true.")
            .array("passable", "More block ids that count as open (a lighting helper with a collision box).",
                Json.obj("type", "string"))
            .integer("clusters", "Clusters listed. Default 10.", 0, 100));
    }

    private static final class Seed {
        final String name;
        final int[] at;

        Seed(String name, int[] at) {
            this.name = name;
            this.at = at;
        }
    }

    @Nullable
    private static List<Seed> seeds(ToolContext context) {
        return cells(context, "seeds");
    }

    @Nullable
    private static List<Seed> cells(ToolContext context, String argument) {
        List<Seed> seeds = new ArrayList<>();
        JsonElement raw = context.getArguments().get(argument);
        if (raw == null || !raw.isJsonArray()) {
            return null;
        }
        for (JsonElement item : raw.getAsJsonArray()) {
            JsonArray at;
            String name;
            if (item.isJsonArray()) {
                at = item.getAsJsonArray();
                name = null;
            }
            else if (item.isJsonObject() && item.getAsJsonObject().has("at")) {
                at = item.getAsJsonObject().getAsJsonArray("at");
                name = Json.getString(item.getAsJsonObject(), "name", null);
            }
            else {
                return null;
            }
            if (at == null || at.size() != 3) {
                return null;
            }
            int[] cell = {at.get(0).getAsInt(), at.get(1).getAsInt(), at.get(2).getAsInt()};
            seeds.add(new Seed(name == null ? cell[0] + "," + cell[1] + "," + cell[2] : name, cell));
        }
        return seeds.isEmpty() ? null : seeds;
    }

    private static ToolResult check(final ToolContext context, final boolean enclosure) throws Exception {
        final List<Seed> seeds = seeds(context);
        if (seeds == null) {
            return ToolResult.error("'seeds' is a list of [x, y, z] cells, or {name, at: [x, y, z]}, inside the "
                + "building.");
        }
        final int[] box;
        final int dimension;
        if (context.has("target")) {
            String name = TargetStore.normalise(context.getString("target", ""));
            BuildTarget target = ServerTargetTools.store().union(name);
            int[] bounds = target == null ? null : target.bounds();
            if (bounds == null) {
                return ToolResult.error("No target '" + name + "' with any cells in this world.");
            }
            int margin = context.getBoundedInt("margin", 2, 0, 32);
            // Clamped to the world's own height, not 0-255: a target can sit anywhere in a tall world
            // (#253), and a box clamped to 255 from above it was upside down.
            com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(target.dimension());
            box = new int[] {bounds[0] - margin, height.clamp((long) bounds[1] - margin), bounds[2] - margin,
                bounds[3] + margin, height.clamp((long) bounds[4] + margin), bounds[5] + margin};
            dimension = target.dimension();
        }
        else {
            List<Integer> raw = new ArrayList<>();
            JsonElement array = context.getArguments().get("box");
            if (array != null && array.isJsonArray()) {
                for (JsonElement v : array.getAsJsonArray()) {
                    raw.add(v.getAsInt());
                }
            }
            if (raw.size() != 6) {
                return ToolResult.error("Give 'box' as [x1, y1, z1, x2, y2, z2], or a 'target'.");
            }
            dimension = context.getInt("dimension", 0);
            // The world's own height here too (#261): as 0-255, a box in a tall world was cut or upside down.
            com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(dimension);
            int bottom = Math.max(height.min, Math.min(raw.get(1), raw.get(4)));
            int top = Math.min(height.max, Math.max(raw.get(1), raw.get(4)));
            if (top < bottom) {
                return ToolResult.error("That box is outside the world: y must be " + height.describe() + ".");
            }
            box = new int[] {Math.min(raw.get(0), raw.get(3)), bottom, Math.min(raw.get(2), raw.get(5)),
                Math.max(raw.get(0), raw.get(3)), top, Math.max(raw.get(2), raw.get(5))};
        }
        long volume = VoxelGrid.volume(box[0], box[1], box[2], box[3], box[4], box[5]);
        if (volume > MAX_CELLS) {
            return ToolResult.error("That box is " + volume + " cells; a check reads at most " + MAX_CELLS + ".");
        }
        final Set<String> passable = new HashSet<>(Json.getStringList(context.getArguments(), "passable"));
        passable.add("csm:lightupair");
        final int clusterLimit = context.getBoundedInt("clusters", 10, 0, 100);
        final List<Seed> probes = context.has("probes") ? cells(context, "probes") : null;
        if (context.has("probes") && probes == null) {
            return ToolResult.error("'probes' is a list of {name, at: [x, y, z]} or [x, y, z] cells.");
        }
        final boolean separate = context.getBoolean("separate", false);

        // In a cubic world, load: true loads the box's cubes (#252).
        return ServerChunkTools.withChunks(context, dimension, ChunkKeys.box(box[0], box[2], box[3], box[5]),
            context.getBoolean("load", false), false, ServerChunkTools.cubesOfBox(context, box[1], box[4]), outcome -> {
            VoxelGrid grid = new VoxelGrid(box[0], box[1], box[2], box[3], box[4], box[5]);
            long unloaded = read(context, dimension, grid, passable);

            JsonObject json = new JsonObject();
            json.add("box", SpaceArrays.of(box));
            if (unloaded > 0) {
                json.addProperty("unloaded", unloaded);
                json.addProperty("note", unloaded + " cells were in unloaded chunks and count as solid. Pass load: true.");
            }
            final int headroom = context.getBoundedInt("headroom", 2, 1, 4);
            SpaceChecks.CellTest usable = enclosure ? (x, y, z) -> grid.get(x, y, z) == VoxelGrid.OPEN // an EDGE cell is closed here
                : (x, y, z) -> SpaceChecks.standable(grid, x, y, z, headroom, true);
            JsonArray snapped = new JsonArray();
            if (context.getBoolean("snap", true)) {
                snap(grid, seeds, usable, snapped);
                if (probes != null) {
                    snap(grid, probes, usable, snapped);
                }
            }
            if (snapped.size() > 0) {
                json.add("snapped", snapped);
            }
            List<int[]> cells = new ArrayList<>();
            for (Seed seed : seeds) {
                cells.add(seed.at);
            }
            if (enclosure) {
                List<int[]> zones = boxes(context.getArguments().get("openZones"));
                SpaceChecks.Enclosure result = SpaceChecks.enclosure(grid, cells, zones);
                json.addProperty("interiorCells", result.interior.cardinality());
                json.addProperty("leakCells", result.leaks.cardinality());
                List<SpaceChecks.Cluster> clusters = SpaceChecks.clusters(grid, result.leaks);
                json.addProperty("leakClusters", clusters.size());
                if (!clusters.isEmpty()) {
                    json.add("clusters", SpaceChecks.clustersJson(clusters, clusterLimit));
                }
                if (!result.seedsNotOpen.isEmpty()) {
                    JsonArray bad = new JsonArray();
                    for (int[] seed : result.seedsNotOpen) {
                        bad.add(SpaceArrays.of(seed));
                    }
                    json.add("seedsNotInAir", bad);
                }
                if (separate) {
                    json.add("separation", separation(grid, seeds, null, (g, s) ->
                        SpaceChecks.enclosure(g, s, zones).interior));
                }
            }
            else {
                double step = Math.max(0.0D, Math.min(2.0D, context.getDouble("step", 1.0D)));
                int minCluster = context.getBoundedInt("minCluster", 6, 1, 1000);
                Set<Integer> floors = new HashSet<>();
                JsonElement floorY = context.getArguments().get("floorY");
                if (floorY != null && floorY.isJsonArray()) {
                    for (JsonElement y : floorY.getAsJsonArray()) {
                        floors.add(y.getAsInt());
                    }
                }
                String doors = context.getString("doors", "both");
                for (String mode : "both".equals(doors) ? new String[] {"open", "closed"} : new String[] {doors}) {
                    boolean open = "open".equals(mode);
                    BitSet reached = SpaceChecks.walk(grid, cells, headroom, step, open);
                    JsonObject result = new JsonObject();
                    result.addProperty("reached", reached.cardinality());
                    BitSet unreached = SpaceChecks.standableCells(grid, headroom, open);
                    unreached.andNot(reached);
                    unreached = SpaceChecks.onLayers(grid, unreached, floors);
                    List<SpaceChecks.Cluster> all = SpaceChecks.clusters(grid, unreached);
                    List<SpaceChecks.Cluster> clusters = SpaceChecks.atLeast(all, minCluster);
                    long kept = 0L;
                    for (SpaceChecks.Cluster cluster : clusters) {
                        kept += cluster.count;
                    }
                    result.addProperty("unreachedCells", kept);
                    result.addProperty("unreachedAreas", clusters.size());
                    if (all.size() > clusters.size()) {
                        result.addProperty("smallAreas", all.size() - clusters.size());
                    }
                    if (!clusters.isEmpty()) {
                        result.add("unreached", SpaceChecks.clustersJson(clusters, clusterLimit));
                    }
                    if (probes != null) {
                        JsonArray missed = new JsonArray();
                        for (Seed probe : probes) {
                            if (!grid.contains(probe.at[0], probe.at[1], probe.at[2])
                                || !SpaceArrays.reached(grid, reached, probe.at)) {
                                missed.add(probe.name);
                            }
                        }
                        result.addProperty("probesReached", probes.size() - missed.size());
                        result.add("unreachedProbes", missed);
                    }
                    json.add("doors" + Character.toUpperCase(mode.charAt(0)) + mode.substring(1), result);
                }
                JsonArray notStanding = new JsonArray();
                for (Seed seed : seeds) {
                    if (!SpaceChecks.standable(grid, seed.at[0], seed.at[1], seed.at[2], headroom, true)) {
                        notStanding.add(seed.name);
                    }
                }
                if (notStanding.size() > 0) {
                    json.add("seedsNotStandable", notStanding);
                }
                if (separate) {
                    json.add("separation", separation(grid, seeds, probes, (g, s) ->
                        SpaceChecks.walk(g, s, headroom, step, false)));
                }
            }
            return ToolResult.structured(json);
        });
    }

    private interface Flood {
        BitSet run(VoxelGrid grid, List<int[]> seeds);
    }

    /**
     * Moves each cell that fails {@code usable} to the nearest one within 3 that passes, noting each
     * move in {@code snapped}. One with none in reach is left, and reported as before.
     */
    private static void snap(VoxelGrid grid, List<Seed> cells, SpaceChecks.CellTest usable, JsonArray snapped) {
        for (Seed cell : cells) {
            int[] to = SpaceChecks.nearest(grid, cell.at, 3, usable);
            if (to != null && to != cell.at) {
                JsonObject move = new JsonObject();
                move.addProperty("name", cell.name);
                move.add("from", SpaceArrays.of(cell.at));
                move.add("to", SpaceArrays.of(to));
                snapped.add(move);
                System.arraycopy(to, 0, cell.at, 0, 3);
            }
        }
    }

    /** Each seed alone: how far it gets, and which other seeds (and probes) it reaches. */
    private static JsonArray separation(VoxelGrid grid, List<Seed> seeds, @Nullable List<Seed> probes, Flood flood) {
        JsonArray rows = new JsonArray();
        for (Seed seed : seeds) {
            List<int[]> one = new ArrayList<>();
            one.add(seed.at);
            BitSet reached = flood.run(grid, one);
            JsonArray reaches = new JsonArray();
            for (Seed other : seeds) {
                if (other != seed && grid.contains(other.at[0], other.at[1], other.at[2])
                    && SpaceArrays.reached(grid, reached, other.at)) {
                    reaches.add(other.name);
                }
            }
            JsonObject row = new JsonObject();
            row.addProperty("seed", seed.name);
            row.addProperty("cells", reached.cardinality());
            row.add("reaches", reaches);
            if (probes != null) {
                JsonArray probesReached = new JsonArray();
                for (Seed probe : probes) {
                    if (grid.contains(probe.at[0], probe.at[1], probe.at[2])
                        && SpaceArrays.reached(grid, reached, probe.at)) {
                        probesReached.add(probe.name);
                    }
                }
                row.add("probes", probesReached);
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<int[]> boxes(@Nullable JsonElement raw) {
        List<int[]> out = new ArrayList<>();
        if (raw == null || !raw.isJsonArray()) {
            return out;
        }
        for (JsonElement item : raw.getAsJsonArray()) {
            if (item.isJsonArray() && item.getAsJsonArray().size() == 6) {
                int[] v = new int[6];
                for (int i = 0; i < 6; i++) {
                    v[i] = item.getAsJsonArray().get(i).getAsInt();
                }
                out.add(v);
            }
        }
        return out;
    }

    /** Reads the box into the grid, a slice of x columns at a time. Returns cells left unknown. */
    private static long read(ToolContext context, int dimension, VoxelGrid grid, Set<String> passable) {
        final int[] x = {grid.minX};
        // Where in the x slab the next task starts. The clock is read after every column, not every
        // slab (#219): a slab of a deep, tall box is tens of thousands of cells, each asking a block for
        // its collision boxes, and one slab was one task however long it ran.
        final int[] z = {grid.minZ};
        final long[] unloaded = {0L};
        while (x[0] <= grid.maxX) {
            context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                long started = System.nanoTime();
                boolean first = true;
                while (x[0] <= grid.maxX && (first || System.nanoTime() - started < SLICE_NANOS)) {
                    first = false;
                    pos.setPos(x[0], 0, z[0]);
                    if (!world.isBlockLoaded(pos)) {
                        unloaded[0] += grid.maxY - grid.minY + 1;  // already SOLID (0)
                    }
                    else {
                        for (int y = grid.minY; y <= grid.maxY; y++) {
                            pos.setPos(x[0], y, z[0]);
                            int[] top = {16, 16, 16, 16, 16};
                            byte kind = classify(world, pos, world.getBlockState(pos), passable, top);
                            grid.set(x[0], y, z[0], kind);
                            if (kind == VoxelGrid.SOLID) {
                                grid.setTop(x[0], y, z[0], top[0]);
                                grid.setQuadrantTops(x[0], y, z[0], new int[] {top[1], top[2], top[3], top[4]});
                            }
                        }
                    }
                    if (++z[0] > grid.maxZ) {
                        z[0] = grid.minZ;
                        x[0]++;
                    }
                }
                return null;
            });
            context.reportProgress(x[0] - grid.minX, grid.maxX - grid.minX + 1, "Reading the box");
        }
        return unloaded[0];
    }

    /**
     * @param top [0] set to the top of the block's collision in sixteenths when it is lower than a full
     *            block (a slab, a carpet), for a fractional walk step; left alone otherwise. When it has
     *            five entries, [1..4] get the top per quadrant (NW, NE, SW, SE), so a stair's low half
     *            counts as half a step (#209).
     */
    static byte classify(WorldServer world, BlockPos pos, IBlockState state, Set<String> passable, int[] top) {
        Block block = state.getBlock();
        if (state.getMaterial() == net.minecraft.block.material.Material.AIR) {
            return VoxelGrid.OPEN;
        }
        ResourceLocation id = block.getRegistryName();
        if (id != null && passable.contains(id.toString())) {
            return VoxelGrid.OPEN;
        }
        if (block instanceof BlockDoor || block instanceof BlockTrapDoor || block instanceof BlockFenceGate
            || (id != null && id.getPath().contains("door"))) {
            return VoxelGrid.DOOR;
        }
        try {
            if (state.isFullCube()) {
                return VoxelGrid.SOLID;
            }
            // Every collision box the block has in its cell, not the one getCollisionBoundingBox names:
            // a railing or a wall handrail collides only along its edges, the cell over a stair tread
            // that holds one stays walkable in game, and counted solid every floor above the first of a
            // house with guarded stairs read as unreachable (#186).
            java.util.List<net.minecraft.util.math.AxisAlignedBB> boxes = new java.util.ArrayList<>(4);
            // The drawn state (a fence's connections) is worked out from the neighbours, and reading a
            // neighbour in a chunk that is not loaded loads it: by the box's edge, the stored state.
            state.addCollisionBoxToList(world, pos, new net.minecraft.util.math.AxisAlignedBB(pos), boxes, null,
                !neighboursLoaded(world, pos));
            if (boxes.isEmpty()) {
                return VoxelGrid.OPEN;
            }
            java.util.List<double[]> inCell = new java.util.ArrayList<>(boxes.size());
            for (net.minecraft.util.math.AxisAlignedBB box : boxes) {
                // The top is kept past 1 (#228): a fence or a wall is a block and a half, and cut to one
                // block it read as a step the walk climbed onto and over, through a closed railing line.
                inCell.add(new double[] {
                    Math.max(0.0D, box.minX - pos.getX()), Math.max(0.0D, box.minY - pos.getY()),
                    Math.max(0.0D, box.minZ - pos.getZ()), Math.min(1.0D, box.maxX - pos.getX()),
                    Math.min(VoxelGrid.MAX_TOP / 16.0D, box.maxY - pos.getY()), Math.min(1.0D, box.maxZ - pos.getZ())});
            }
            top[0] = VoxelGrid.topOf(inCell);
            if (top.length >= 5) {
                // Per quadrant too: a stair is a half step on its low side (#209).
                System.arraycopy(VoxelGrid.quadrantTopsOf(inCell), 0, top, 1, 4);
            }
            return VoxelGrid.fromCollisionBoxes(inCell);
        }
        catch (RuntimeException e) {
            return VoxelGrid.SOLID;
        }
    }

    /** Whether every chunk within {@link ServerBuildTools#ACTUAL_REACH} blocks of {@code pos} is loaded. */
    private static boolean neighboursLoaded(WorldServer world, BlockPos pos) {
        int reach = ServerBuildTools.ACTUAL_REACH;
        return GameJson.isLoaded(world, pos.add(-reach, 0, -reach)) && GameJson.isLoaded(world, pos.add(reach, 0, -reach))
            && GameJson.isLoaded(world, pos.add(-reach, 0, reach)) && GameJson.isLoaded(world, pos.add(reach, 0, reach));
    }

    private static JsonObject described(String type, String description) {
        JsonObject property = Json.obj("type", type);
        property.addProperty("description", description);
        return property;
    }

    /** Small helpers kept apart so the checks above read as what they do. */
    static final class SpaceArrays {
        private SpaceArrays() {
        }

        static JsonArray of(int[] values) {
            JsonArray array = new JsonArray();
            for (int value : values) {
                array.add(value);
            }
            return array;
        }

        static boolean reached(VoxelGrid grid, BitSet reached, int[] at) {
            for (int dy = 0; dy <= 1; dy++) {
                if (grid.contains(at[0], at[1] + dy, at[2])
                    && reached.get(indexOf(grid, at[0], at[1] + dy, at[2]))) {
                    return true;
                }
            }
            return false;
        }

        private static int indexOf(VoxelGrid grid, int x, int y, int z) {
            int sizeY = grid.maxY - grid.minY + 1;
            int sizeZ = grid.maxZ - grid.minZ + 1;
            return ((x - grid.minX) * sizeY + (y - grid.minY)) * sizeZ + (z - grid.minZ);
        }
    }
}
