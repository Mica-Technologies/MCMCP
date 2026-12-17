package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.ChangeRing;
import com.micatechnologies.minecraft.mcmcp.regions.ChangeTracker;
import com.micatechnologies.minecraft.mcmcp.regions.PackedIndices;
import com.micatechnologies.minecraft.mcmcp.regions.StateIdLayout;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;

/**
 * Region reads sized for whole districts, and change tracking (#56).
 *
 * <p>{@code server_get_blocks} with {@code encoding: "packed"} or {@code mode: "surface"} lands here.
 * Both return a palette and a packed index array ({@link PackedIndices}), have no listing cap, read in
 * game-thread batches so a large read never holds a tick, and carry the {@code chunks} block.
 */
public final class ServerRegionTools {

    /** Palette entry for a cell in a chunk that is not loaded. Never air. */
    static final String UNLOADED = "mcmcp:unloaded";

    /** The most columns of one row a surface read takes between looks at the clock. */
    private static final int SURFACE_COLUMNS_PER_TASK = 4096;

    /** How long one game-thread slice may run, as in {@code ServerAreaTools}. */
    private static final long SLICE_NANOS = 25_000_000L;

    /** A long read says how far it is this often, so the orchestrator's no-progress limit does not end it. */
    private static final long REPORT_NANOS = 2_000_000_000L;

    private ServerRegionTools() {
    }

    public static void register() {
        registerChangesSince();
    }

    /** Whether {@code server_get_blocks} should hand this call over. */
    static boolean handles(ToolContext context) {
        return "surface".equals(context.getString("mode", "blocks"))
            || "packed".equals(context.getString("encoding", "json"));
    }

    /** {@code server_get_blocks} in packed or surface form. */
    static ToolResult read(final ToolContext context) throws Exception {
        final int x1 = context.requireInt("x");
        final int y1 = context.requireInt("y");
        final int z1 = context.requireInt("z");
        final int minX = Math.min(x1, context.getInt("toX", x1));
        final int maxX = Math.max(x1, context.getInt("toX", x1));
        final int minZ = Math.min(z1, context.getInt("toZ", z1));
        final int maxZ = Math.max(z1, context.getInt("toZ", z1));
        final int dimension = context.getInt("dimension", 0);
        final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(dimension);
        final int minY = Math.max(height.min, Math.min(y1, context.getInt("toY", y1)));
        final int maxY = Math.min(height.max, Math.max(y1, context.getInt("toY", y1)));
        final int sizeX = maxX - minX + 1;
        final int sizeZ = maxZ - minZ + 1;
        final int sizeY = maxY - minY + 1;
        final boolean surface = "surface".equals(context.getString("mode", "blocks"));

        long cells = surface ? (long) sizeX * sizeZ : (long) sizeX * sizeZ * sizeY;
        long cap = surface ? McmcpConfig.getMaxSurfaceColumns() : McmcpConfig.getMaxPackedReadCells();
        if (cells > cap) {
            return ToolResult.error("That is " + cells + (surface ? " columns" : " cells") + ", over the "
                + cap + " one call reads (limits." + (surface ? "maxSurfaceColumns" : "maxPackedReadCells")
                + "). Read it in tiles.");
        }

        final Set<Block> ignore = new HashSet<>();
        List<String> ignoreUnmatched = java.util.Collections.emptyList();
        if (surface) {
            // Patterns and presets too (#230): '*log*', 'biomesoplenty:', '@vegetation'.
            BlockSets.Resolved resolved = BlockSets.resolve(Json.getStringList(context.getArguments(), "ignore"));
            if (resolved.unknown != null) {
                return ToolResult.error(resolved.unknown.startsWith("@")
                    ? "'ignore': no preset '" + resolved.unknown + "'. The presets are " + BlockSets.PRESETS + "."
                    : BlockIds.describeUnknown(resolved.unknown, "ignore"));
            }
            ignore.addAll(resolved.blocks);
            ignore.add(net.minecraft.init.Blocks.AIR);
            ignoreUnmatched = resolved.unmatched;
        }
        final int ignoreBlocks = ignore.size();
        final List<String> unmatchedIgnores = ignoreUnmatched;

        final int[] states = new int[(int) cells];
        final int[] heights = surface ? new int[(int) cells] : null;
        // Written by the game thread one task at a time, read here after each.
        final long[] read = {0L};
        // Progress by the clock, not by the hop: a hop is 25 ms, and one report each floods the link (#220).
        final long[] lastReport = {System.nanoTime()};
        // In a cubic world, load: true loads the saved cubes of the box's own y (#252).
        return ServerChunkTools.walk(context, dimension, minX, minZ, maxX, maxZ, 0, false,
            com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.blocks(minY, maxY), tile -> {
            final int tileWidth = tile.maxX - tile.minX + 1;
            final int tileDepth = tile.maxZ - tile.minZ + 1;
            // One strip is the unit: a row of the piece, or a piece of one long row. A task reads strips
            // for about SLICE_NANOS (#220). Sized by count, a task was whole layers up to maxBlockVolume
            // cells, and where one layer was more than that (a flat box read without load is one piece, so
            // up to maxPackedReadCells) it was the whole layer, however slow its chunks were to read.
            final int strip = Math.min(tileWidth,
                surface ? SURFACE_COLUMNS_PER_TASK : McmcpConfig.getMaxBlockVolume());
            final int stripsPerRow = (tileWidth + strip - 1) / strip;
            final long strips = (long) stripsPerRow * tileDepth * (surface ? 1 : sizeY);
            long done = 0L;
            while (done < strips) {
                final long from = done;
                done = context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    long started = System.nanoTime();
                    long at = from;
                    // At least one strip a task, so a slow strip cannot stall the read.
                    while (at < strips && (at == from || System.nanoTime() - started < SLICE_NANOS)) {
                        long row = at / stripsPerRow;
                        int fromX = tile.minX + (int) (at % stripsPerRow) * strip;
                        int toX = Math.min(tile.maxX, fromX + strip - 1);
                        int z = tile.minZ + (int) (row % tileDepth);
                        if (surface) {
                            readSurface(world, minX, minZ, sizeX, minY, maxY, ignore, fromX, toX, z, z, states,
                                heights);
                        }
                        else {
                            int y = minY + (int) (row / tileDepth);
                            readCells(world, minX, minZ, sizeX, sizeZ, minY, fromX, toX, z, z, y, y, states);
                        }
                        read[0] += toX - fromX + 1;
                        at++;
                    }
                    return at;
                });
                if (System.nanoTime() - lastReport[0] >= REPORT_NANOS) {
                    lastReport[0] = System.nanoTime();
                    context.reportProgress(read[0], cells, "Read " + read[0] + " of " + cells
                        + (surface ? " columns" : " cells"));
                }
            }
            return true;
        }, chunksBlock -> {

            // Off the game thread: the palette. State ids resolve through the block registry, which is
            // fixed once the server is running.
            Map<Integer, Integer> paletteIndex = new LinkedHashMap<>();
            Map<Integer, int[]> counts = new LinkedHashMap<>();
            int[] indices = new int[states.length];
            for (int i = 0; i < states.length; i++) {
                Integer index = paletteIndex.get(states[i]);
                if (index == null) {
                    index = paletteIndex.size();
                    paletteIndex.put(states[i], index);
                    counts.put(states[i], new int[1]);
                }
                counts.get(states[i])[0]++;
                indices[i] = index;
            }
            JsonArray palette = new JsonArray();
            for (Map.Entry<Integer, Integer> entry : paletteIndex.entrySet()) {
                JsonObject item = new JsonObject();
                item.addProperty("index", entry.getValue());
                item.addProperty("block", describe(entry.getKey()));
                item.addProperty("count", counts.get(entry.getKey())[0]);
                annotateRoundTrip(item, entry.getKey());
                palette.add(item);
            }

            JsonObject json = new JsonObject();
            json.addProperty("dimension", dimension);
            json.addProperty("mode", surface ? "surface" : "blocks");
            JsonObject origin = new JsonObject();
            origin.addProperty("x", minX);
            origin.addProperty("y", minY);
            origin.addProperty("z", minZ);
            json.add("origin", origin);
            json.addProperty("sizeX", sizeX);
            json.addProperty("sizeZ", sizeZ);
            if (!surface) {
                json.addProperty("sizeY", sizeY);
            }
            json.add("palette", palette);
            json.addProperty("encoding", PackedIndices.ENCODING);
            json.addProperty("count", states.length);
            if (surface) {
                json.addProperty("indexOrder", "index = dx + sizeX * dz; one entry per column");
                json.addProperty("indices", PackedIndices.encode(indices));
                json.addProperty("heights", PackedIndices.encode(heights));
                json.addProperty("heightsNote", "the y of each column's top block; -1 when the column has none "
                    + "in range, -2 when its chunk is not loaded");
                json.addProperty("ignoredBlocks", ignoreBlocks);
                if (!unmatchedIgnores.isEmpty()) {
                    json.add("ignoreUnmatched", Json.arrayOfStrings(unmatchedIgnores));
                }
            }
            else {
                json.addProperty("indexOrder", "index = dx + sizeX * (dz + sizeZ * dy), relative to origin");
                json.addProperty("indices", PackedIndices.encode(indices));
            }
            json.add("chunks", chunksBlock);
            return ToolResult.structured(json);
        });
    }

    /**
     * Game thread. The cells of {@code [x0, x1] x [z0, z1]}, layers {@code fromY..toY}, into the box's
     * array. Unloaded chunks read as -1, never as air, and are never loaded. Each cell goes to its own
     * index, so the order the box is read in does not change the result.
     */
    private static void readCells(WorldServer world, int minX, int minZ, int sizeX, int sizeZ, int minY, int x0,
                                  int x1, int z0, int z1, int fromY, int toY, int[] states) {
        ChunkProviderServer provider = world.getChunkProvider();
        Chunk cached = null;
        // A cubic world's chunk generates the cube a read names (#248): read loaded cubes only.
        boolean cubic = WorldHeight.isCubic(world);
        WorldHeight.forgetCube();
        for (int y = fromY; y <= toY; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    int dx = x - minX;
                    int dz = z - minZ;
                    if (cached == null || cached.x != x >> 4 || cached.z != z >> 4) {
                        cached = provider.getLoadedChunk(x >> 4, z >> 4);
                    }
                    int index = dx + sizeX * (dz + sizeZ * (y - minY));
                    if (cached == null) {
                        states[index] = -1;
                    }
                    else if (cubic) {
                        IBlockState state = WorldHeight.loadedState(world, cached, x, y, z);
                        states[index] = state == null ? -1 : Block.getStateId(state);
                    }
                    else {
                        states[index] = Block.getStateId(cached.getBlockState(x, y, z));
                    }
                }
            }
        }
    }

    /** Game thread. Each column's top block below maxY that is not ignored, over {@code [x0, x1] x [z0, z1]}. */
    private static void readSurface(WorldServer world, int minX, int minZ, int sizeX, int minY, int maxY,
                                    Set<Block> ignore, int x0, int x1, int z0, int z1, int[] states, int[] heights) {
        ChunkProviderServer provider = world.getChunkProvider();
        boolean cubic = WorldHeight.isCubic(world);
        WorldHeight.forgetCube();
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                int i = (x - minX) + sizeX * (z - minZ);
                Chunk chunk = provider.getLoadedChunk(x >> 4, z >> 4);
                if (chunk == null) {
                    states[i] = -1;
                    heights[i] = -2;
                    continue;
                }
                // A cubic column's top filled segment says nothing of where its loaded cubes are.
                int top = cubic ? maxY : Math.min(maxY, chunk.getTopFilledSegment() + 15);
                states[i] = Block.getStateId(net.minecraft.init.Blocks.AIR.getDefaultState());
                heights[i] = -1;
                for (int y = top; y >= minY; y--) {
                    IBlockState state;
                    if (cubic) {
                        state = WorldHeight.loadedState(world, chunk, x, y, z);
                        if (state == null) {
                            // An unloaded cube: down to the next one, never through it as air.
                            y = WorldHeight.loadedSectionBelow(world, chunk, y >> 4, minY >> 4);
                            continue;
                        }
                    }
                    else {
                        state = chunk.getBlockState(x & 15, y, z & 15);
                    }
                    if (!ignore.contains(state.getBlock())) {
                        states[i] = Block.getStateId(state);
                        heights[i] = y;
                        break;
                    }
                }
            }
        }
    }

    /**
     * A state id as a palette name: {@code mod:block} or {@code mod:block:meta}.
     *
     * <p>The meta is read out of the id, which holds exactly what {@code getMetaFromState} gave for
     * the state in the chunk, the same meta every other read reports. Going through
     * {@code getStateById} and back named a different meta for a block whose metas do not round-trip
     * (a conveyor stair stored as 13 read as 15, #200). The id is taken apart as an id extender packs
     * it, which is vanilla's packing below block id 4096: reading every id as vanilla named other
     * blocks for ids above that (#203, #204).
     */
    static String describe(int stateId) {
        if (stateId < 0) {
            return UNLOADED;
        }
        Block block = blockOf(stateId);
        ResourceLocation name = block.getRegistryName();
        String id = name == null ? "unknown" : name.toString();
        int meta = metaOf(stateId, block);
        return meta == 0 ? id : id + ":" + meta;
    }

    /** Set once a state id has failed to decode to its own block, so the warning is logged once. */
    private static volatile boolean warnedUndecodable;

    /** The block a state id names, through {@code getStateById}, which an id extender patches. */
    static Block blockOf(int stateId) {
        return Block.getStateById(stateId).getBlock();
    }

    /**
     * The meta packed in a state id, checked against the block it names. An id that does not take
     * apart into {@code block} is packed some way MCMCP does not know; the block is asked instead,
     * which names the state it decodes to rather than the stored meta.
     */
    static int metaOf(int stateId, Block block) {
        if (Block.getBlockById(StateIdLayout.blockId(stateId)) == block) {
            return StateIdLayout.meta(stateId);
        }
        if (!warnedUndecodable) {
            warnedUndecodable = true;
            com.micatechnologies.minecraft.mcmcp.Mcmcp.LOGGER.warn("MCMCP: block state id {} does not take apart into "
                + "{}; state ids are packed some way MCMCP does not know, so packed reads name the meta each block "
                + "decodes to", stateId, block.getRegistryName());
        }
        return block.getMetaFromState(Block.getStateById(stateId));
    }

    /**
     * Flags a palette entry whose meta does not write back as the state the world holds (#200):
     * {@code nonRoundTrip}, the state itself when only one state stores as that meta, and
     * {@code writeMeta}, a meta that does produce it. Nothing is added for an ordinary block.
     */
    static void annotateRoundTrip(JsonObject item, int stateId) {
        if (stateId < 0) {
            return;
        }
        Block block = blockOf(stateId);
        int meta = metaOf(stateId, block);
        try {
            if (block.getMetaFromState(block.getStateFromMeta(meta)) == meta) {
                return;
            }
        }
        catch (RuntimeException e) {
            return;
        }
        item.addProperty("nonRoundTrip", true);
        // By metas, not getValidStates(): those include properties computed at render time (a fence's
        // connections), so many states would store as one meta. A write goes through getStateFromMeta,
        // so the metas that matter are the ones whose decoded state stores back as this one.
        IBlockState decoded = null;
        int writeMeta = -1;
        for (int write = 0; write < 16; write++) {
            IBlockState state;
            try {
                state = block.getStateFromMeta(write);
                if (block.getMetaFromState(state) != meta) {
                    continue;
                }
            }
            catch (RuntimeException ignored) {
                continue;
            }
            if (decoded == null) {
                decoded = state;
                writeMeta = write;
            }
            else if (decoded != state) {
                // Two metas write different states that both store as this one: which the world holds
                // is not in the chunk, so no meta can be promised.
                return;
            }
        }
        if (decoded != null) {
            GameJson.addStateNames(item, decoded);
            item.addProperty("writeMeta", writeMeta);
        }
    }

    // ------------------------------------------------------------------
    // Change tracking
    // ------------------------------------------------------------------

    private static void registerChangesSince() {
        McpRegistry.registerTool(McpTool.named("server_changes_since")
            .title("What changed in a region")
            .description("Block changes inside a box since a token, so you can find exactly which cells "
                + "someone else changed since you last read them, instead of re-reading everything. Call "
                + "without 'since' to get a token for now; keep the 'token' each call returns and pass it next "
                + "time.\n\n"
                + "Each change is [x, y, z, paletteIndex, sourceIndex]: the block it became, and who made it — "
                + "'player:<name>' for a player placing or breaking, 'other' for anything else (mobs, "
                + "pistons, mods). MCMCP's own writes are not listed. 'overflow' true means the record no longer "
                + "reaches back to your token (limits.changeLogEntries): re-read the region. 'truncated' true "
                + "means there were more than 'limit'; ask again from the returned token. Writes a mod makes "
                + "without telling clients, and terrain generation, are not seen.")
            .schema(JsonSchema.object()
                .integer("x", "X of one corner.")
                .integer("y", "Y of one corner. Defaults to 0.")
                .integer("z", "Z of one corner.")
                .integer("toX", "X of the opposite corner. Defaults to x.")
                .integer("toY", "Y of the opposite corner. Defaults to the world's top (255 in a vanilla world).")
                .integer("toZ", "Z of the opposite corner. Defaults to z.")
                .integer("dimension", "Dimension id. Defaults to 0.")
                .string("since", "The token from your last call. Omit to get a token for now.")
                .integer("limit", "Most changes to return. Default 5000.", 1, 20000)
                .required("x", "z")
                .build())
            .serverOnly()
            .readOnly()
            .offGameThread()
            .handler(context -> {
                ChangeRing ring = ChangeTracker.ring();
                if (ring == null) {
                    return ToolResult.error("Change tracking starts with the server; no server is running.");
                }
                if (!context.has("since")) {
                    JsonObject json = new JsonObject();
                    json.addProperty("token", String.valueOf(ring.token()));
                    json.addProperty("note", "Pass this as 'since' next time to get what changed after now.");
                    return ToolResult.structured(json);
                }
                long since;
                try {
                    since = Long.parseLong(context.getString("since", "0").trim());
                }
                catch (NumberFormatException e) {
                    return ToolResult.error("'since' is a token from an earlier call, a whole number.");
                }
                int x1 = context.requireInt("x");
                int z1 = context.requireInt("z");
                int x2 = context.getInt("toX", x1);
                int z2 = context.getInt("toZ", z1);
                com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(context.getInt("dimension", 0));
                int y1 = context.getInt("y", height.min);
                int y2 = context.getInt("toY", height.max);
                ChangeRing.Result result = ring.since(since, context.getInt("dimension", 0), Math.min(x1, x2),
                    Math.min(y1, y2), Math.min(z1, z2), Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2),
                    context.getBoundedInt("limit", 5000, 1, 20000), null);

                Map<Integer, Integer> palette = new LinkedHashMap<>();
                Map<String, Integer> sources = new LinkedHashMap<>();
                JsonArray changes = new JsonArray();
                for (ChangeRing.Change change : result.changes) {
                    Integer block = palette.computeIfAbsent(change.stateId, key -> palette.size());
                    Integer source = sources.computeIfAbsent(change.source, key -> sources.size());
                    JsonArray row = new JsonArray();
                    row.add(change.x);
                    row.add(change.y);
                    row.add(change.z);
                    row.add(block);
                    row.add(source);
                    changes.add(row);
                }
                JsonArray paletteJson = new JsonArray();
                for (Integer stateId : palette.keySet()) {
                    paletteJson.add(describe(stateId));
                }
                JsonObject json = new JsonObject();
                json.addProperty("token", String.valueOf(result.token));
                json.addProperty("overflow", result.overflow);
                json.addProperty("truncated", result.truncated);
                json.addProperty("count", result.changes.size());
                json.add("palette", paletteJson);
                json.add("sources", Json.arrayOfStrings(new java.util.ArrayList<>(sources.keySet())));
                json.add("changes", changes);
                return ToolResult.structured(json);
            })
            .build());
    }
}
