package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.BlockPatterns;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import com.micatechnologies.minecraft.mcmcp.tools.WorldHeight;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import javax.annotation.Nullable;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.init.Blocks;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Reading a region of the world as the client holds it.
 *
 * <p>{@code server_get_blocks} needs MCMCP on the server, and on someone else's server it is not
 * there — the client's only view of the world was {@code client_get_block}, one position per call.
 * Surveying one city parcel before clearing it took about 22,000 of them (#30). The client already
 * holds every chunk inside its view distance; this reads them in one pass.
 *
 * <p>Built for questions, not for copying a region: how much of what is here ({@code summary}),
 * where exactly are the blocks I care about ({@code positions}), how tall is what stands here
 * ({@code heightmap}). Each answers in a size set by the answer rather than by the volume read.
 */
@SideOnly(Side.CLIENT)
public final class ClientSurveyTools {

    /**
     * How many times {@code limits.maxBlockVolume} one read may cover. That limit exists to bound how
     * long a server write holds the tick; a client read of chunks already in memory is about 50ns a
     * block, so eight times the default (64³) holds the client thread for a few milliseconds, and
     * the answer's size is bounded separately by the mode.
     */
    private static final int VOLUME_FACTOR = 8;

    /** Largest heightmap, in columns: 128 x 128, which is already a large answer. */
    private static final int MAX_COLUMNS = 16384;

    private static final int MAX_POSITIONS = 4096;

    /** find: most tile entities whose NBT one reply carries; a modded one can be kilobytes. */
    private static final int MAX_NBT = 64;

    /**
     * find: how far from the player's chunk a chunk can be and still be held. The server's view
     * distance tops out at 32, and clipping the box to this window keeps a continent-sized box from
     * costing a lookup per chunk column it names.
     */
    private static final int CHUNK_WINDOW = 32;

    /** find: how long one game-thread hop may scan before handing the thread back for a frame. */
    private static final long HOP_NANOS = 8_000_000L;

    /** find: unloaded chunks are listed only when there are this few; otherwise just counted. */
    private static final int MAX_LISTED_UNLOADED = 64;

    private static final List<String> AIR = Collections.singletonList("minecraft:air");

    private static final List<String> MODES =
        Arrays.asList("summary", "positions", "find", "heightmap", "surface", "underside");

    /** The modes that answer one value per column, and so are limited by columns, not volume. */
    private static final List<String> COLUMN_MODES =
        Arrays.asList("heightmap", "surface", "underside");

    private ClientSurveyTools() {
    }

    public static void register() {
        registerGetBlocks();
    }

    private static void registerGetBlocks() {
        McpRegistry.registerTool(McpTool.named("client_get_blocks")
            .title("Survey a region")
            .description("Read a cuboid region as this client sees it, in one call, on any server. "
                + "Use this instead of many client_get_block calls to survey an area.\n\n"
                + "mode 'summary' (default): how many of each block, optionally per layer. "
                + "'positions': where each matching block is, as [x,y,z], grouped by block and "
                + "capped at 'limit', listed x first then z then y; when capped, 'truncated' and "
                + "'listedThrough' say where the list stopped. 'find': the same answer for a box of any size, for locating "
                + "rare blocks: it needs 'blocks' or 'tile_entities', searches only the loaded "
                + "chunks inside the box a few at a time so the game keeps running, and counts the "
                + "rest in chunksUnloaded; 'nbt' adds each listed match's tile-entity NBT. "
                + "'heightmap': the y of the highest matching block in every "
                + "column, as rows of z holding x from the low corner; -1 where there is none. "
                + "'surface': the same, plus which block is on top, as indices into a palette — "
                + "what is on the ground, not only how high. 'underside': surface from below, the "
                + "lowest matching block at or above y in every column — with y one above the "
                + "ground, the clearance under every deck and bridge. heightmap, surface and "
                + "underside are limited by columns (128 x 128), not volume, so they can cover the "
                + "whole height range.\n\n"
                + "Filter with 'blocks' and 'exclude'. A pattern is a whole id ('minecraft:wool' "
                + "matches every colour, 'minecraft:wool:14' one), a bare path ('barrier' in any "
                + "namespace), or use * for a substring ('*alarm*'). Every mode but 'summary' "
                + "excludes air unless you pass 'exclude' yourself. In results metadata 0 is the bare id "
                + "('minecraft:wheat', never 'minecraft:wheat:0'); explicit_metadata: true writes ':0' too.\n\n"
                + "Only chunks inside the client's view distance can be read; the others are listed "
                + "in 'unloadedChunks' and left out, never reported as air. A region too large for "
                + "its mode is refused with a JSON body: error, requested, limit.")
            .schema(JsonSchema.object()
                .integer("x", "X of one corner.")
                .integer("y", "Y of one corner.")
                .integer("z", "Z of one corner.")
                .integer("toX", "X of the opposite corner. Defaults to x.")
                .integer("toY", "Y of the opposite corner. Defaults to y.")
                .integer("toZ", "Z of the opposite corner. Defaults to z.")
                .bool("relative", "Treat all six coordinates as offsets from the player's block "
                    + "position.")
                .enumeration("mode", "What to return. Defaults to 'summary'.",
                    "summary", "positions", "find", "heightmap", "surface", "underside")
                .stringArray("blocks", "Only count blocks matching one of these patterns.")
                .stringArray("exclude", "Leave out blocks matching any of these patterns.")
                .bool("tile_entities", "Only count blocks that have a tile entity on this client.")
                .bool("per_layer", "summary: also break the counts down by y. Default false.")
                .bool("explicit_metadata", "Name every block 'id:metadata', metadata 0 included, so two "
                    + "reads filter and compare the same way. Default false.")
                .integer("limit", "positions, find: most positions returned; the counts stay exact. "
                    + "Default 256.", 1, MAX_POSITIONS)
                .bool("nbt", "find: also return the tile-entity NBT of the first " + MAX_NBT
                    + " listed matches, keyed \"x,y,z\".")
                .required("x", "y", "z")
                .build())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                final int x1 = context.requireInt("x");
                final int y1 = context.requireInt("y");
                final int z1 = context.requireInt("z");
                final int x2 = context.getInt("toX", x1);
                final int y2 = context.getInt("toY", y1);
                final int z2 = context.getInt("toZ", z1);
                final boolean relative = context.getBoolean("relative", false);
                final String mode = context.getString("mode", "summary");
                if (!MODES.contains(mode)) {
                    return ToolResult.error("Unknown mode '" + mode + "'; use summary, positions, "
                        + "find, heightmap, surface or underside.");
                }
                final BlockPatterns include = BlockPatterns.of(
                    Json.getStringList(context.getArguments(), "blocks"));
                final BlockPatterns exclude = BlockPatterns.of(context.has("exclude")
                    ? Json.getStringList(context.getArguments(), "exclude")
                    : "summary".equals(mode) ? Collections.<String>emptyList() : AIR);
                final boolean tileEntitiesOnly = context.getBoolean("tile_entities", false);
                final boolean perLayer = context.getBoolean("per_layer", false);
                final boolean explicitMetadata = context.getBoolean("explicit_metadata", false);
                final int limit = context.getBoundedInt("limit", 256, 1, MAX_POSITIONS);
                if ("find".equals(mode)) {
                    if (include.isEmpty() && !tileEntitiesOnly) {
                        return ToolResult.error("mode 'find' searches for something: pass 'blocks', "
                            + "'tile_entities': true, or both.");
                    }
                    return find(context, new int[]{x1, y1, z1, x2, y2, z2}, relative, include,
                        exclude, tileEntitiesOnly, limit, context.getBoolean("nbt", false), explicitMetadata);
                }

                long columns = (long) (Math.abs(x2 - x1) + 1) * (Math.abs(z2 - z1) + 1);
                final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.client();
                long volume = columns
                    * Math.max(0L, (long) Math.min(height.max, Math.max(y1, y2)) - Math.max(height.min, Math.min(y1, y2)) + 1L);
                JsonObject refusal = sizeRefusal(mode, volume, columns,
                    (long) McmcpConfig.getMaxBlockVolume() * VOLUME_FACTOR);
                if (refusal != null) {
                    // As JSON, so a script parsing every reply can tell a refusal from an answer and
                    // split the region, rather than dying on the first one it meets (#50).
                    return ToolResult.error(Json.write(refusal)).withStructured(refusal);
                }

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        BlockPos origin = relative ? GameJson.blockPosOf(mc.player) : BlockPos.ORIGIN;
                        Region region = new Region(
                            origin.getX() + x1, origin.getY() + y1, origin.getZ() + z1,
                            origin.getX() + x2, origin.getY() + y2, origin.getZ() + z2);
                        // Again with the live range: the check before the call used the last one known.
                        long liveColumns = ((long) region.maxX - region.minX + 1L) * ((long) region.maxZ - region.minZ + 1L);
                        JsonObject late = sizeRefusal(mode, liveColumns * ((long) region.maxY - region.minY + 1L),
                            liveColumns, (long) McmcpConfig.getMaxBlockVolume() * VOLUME_FACTOR);
                        if (late != null) {
                            late.addProperty("isError", true);
                            return late;
                        }
                        Survey survey = new Survey(mc.world, include, exclude, tileEntitiesOnly, explicitMetadata);
                        if (COLUMN_MODES.contains(mode)) {
                            return survey.heightmap(region, !"heightmap".equals(mode),
                                "underside".equals(mode));
                        }
                        return survey.scan(region, mode, perLayer, limit);
                    }
                });
                if (result.has("isError") && result.has("requested")) {
                    result.remove("isError");
                    return ToolResult.error(Json.write(result)).withStructured(result);
                }
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * mode 'find': a search over a box of any size, answered in a size set by what it finds.
     *
     * <p>Searching a road corridor for one rare block (issue #48) took about 400 reads at the
     * per-read volume cap, each with a teleport, for an answer of a handful of positions. The cap
     * bounds how long a read holds the client thread; here that is bounded instead by splitting the
     * work into hops of a few milliseconds, between which the game renders a frame. Only loaded
     * chunks can be searched, and the client holds few of them, so the real cost is set by those,
     * not by the box: empty sections are skipped outright.
     */
    private static ToolResult find(ToolContext context, int[] corners, boolean relative,
        BlockPatterns include, BlockPatterns exclude, boolean tileEntitiesOnly, int limit,
        boolean nbt, boolean explicitMetadata) {
        final FindPlan plan = context.onGameThread(() -> {
            Minecraft mc = ClientStateTools.requireInWorld();
            BlockPos origin = relative ? GameJson.blockPosOf(mc.player) : BlockPos.ORIGIN;
            Region region = new Region(
                origin.getX() + corners[0], origin.getY() + corners[1], origin.getZ() + corners[2],
                origin.getX() + corners[3], origin.getY() + corners[4], origin.getZ() + corners[5]);
            BlockPos player = GameJson.blockPosOf(mc.player);
            int[] window = chunkWindow(region.minX, region.maxX, region.minZ, region.maxZ,
                player.getX() >> 4, player.getZ() >> 4, CHUNK_WINDOW);
            List<long[]> loaded = new ArrayList<>();
            if (window != null) {
                for (int cx = window[0]; cx <= window[1]; cx++) {
                    for (int cz = window[2]; cz <= window[3]; cz++) {
                        if (GameJson.isLoaded(mc.world, new BlockPos(cx << 4, 0, cz << 4))) {
                            loaded.add(new long[]{cx, cz});
                        }
                    }
                }
            }
            long columns = chunkColumns(region.minX, region.maxX, region.minZ, region.maxZ);
            JsonArray unloaded = new JsonArray();
            // Listing the unloaded chunks is only worth it when there are few; then the box is small
            // enough to walk. A corridor's thousands of them are a count, not a list.
            if (columns - loaded.size() <= MAX_LISTED_UNLOADED) {
                for (int cx = region.minX >> 4; cx <= region.maxX >> 4; cx++) {
                    for (int cz = region.minZ >> 4; cz <= region.maxZ >> 4; cz++) {
                        if (!GameJson.isLoaded(mc.world, new BlockPos(cx << 4, 0, cz << 4))) {
                            JsonArray pair = new JsonArray();
                            pair.add(cx);
                            pair.add(cz);
                            unloaded.add(pair);
                        }
                    }
                }
            }
            return new FindPlan(region, loaded, columns, unloaded,
                System.identityHashCode(mc.world));
        });

        final Found found = new Found(limit, nbt ? Math.min(limit, MAX_NBT) : 0);
        int next = 0;
        while (next < plan.chunks.size()) {
            final int start = next;
            next = context.onGameThread(() -> {
                Minecraft mc = ClientStateTools.requireInWorld();
                if (System.identityHashCode(mc.world) != plan.worldIdentity) {
                    throw new IllegalStateException("The client changed world part way through the "
                        + "search; run it again.");
                }
                Survey survey = new Survey(mc.world, include, exclude, tileEntitiesOnly, explicitMetadata);
                long deadline = System.nanoTime() + HOP_NANOS;
                int i = start;
                // At least one chunk per hop, so a slow chunk cannot stall the search.
                while (i < plan.chunks.size() && (i == start || System.nanoTime() < deadline)) {
                    long[] chunk = plan.chunks.get(i++);
                    int cx = (int) chunk[0];
                    int cz = (int) chunk[1];
                    if (GameJson.isLoaded(mc.world, new BlockPos(cx << 4, 0, cz << 4))) {
                        survey.find(mc.world.getChunk(cx, cz), plan.region, found);
                        found.chunksSearched++;
                    }
                    else {
                        found.unloadedSince++;
                    }
                }
                found.unloadedCubes |= survey.unloadedCubes;
                return i;
            });
            context.reportProgress(next, plan.chunks.size(), "Searched " + next + " of "
                + plan.chunks.size() + " loaded chunks; " + found.matched + " found");
        }

        // Coverage and truncation ahead of the positions, as in 'positions' mode (#49).
        JsonObject json = plan.region.describe();
        json.addProperty("matched", found.matched);
        json.addProperty("listed", found.listed);
        if (found.matched > found.listed) {
            json.addProperty("truncated", true);
        }
        json.addProperty("chunksSearched", found.chunksSearched);
        long unloadedCount = plan.columns - plan.chunks.size() + found.unloadedSince;
        if (unloadedCount > 0) {
            json.addProperty("chunksUnloaded", unloadedCount);
            if (plan.unloaded.size() > 0 && found.unloadedSince == 0) {
                json.add("unloadedChunks", plan.unloaded);
            }
        }
        com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.client();
        if (!height.isVanilla()) {
            json.addProperty("worldY", height.describe());
            if (found.unloadedCubes) {
                json.addProperty("cubic", "Cubic world: only the cubes this client holds were searched.");
            }
        }
        json.add("counts", Survey.sortedCounts(found.counts));
        JsonObject grouped = new JsonObject();
        for (Map.Entry<String, JsonArray> entry : found.positions.entrySet()) {
            grouped.add(entry.getKey(), entry.getValue());
        }
        json.add("positions", grouped);
        if (nbt) {
            json.add("blockEntities", found.blockEntities);
        }
        return ToolResult.structured(json);
    }

    /**
     * The chunk range of a block box, clipped to {@code radius} chunks around the player's chunk,
     * as {minChunkX, maxChunkX, minChunkZ, maxChunkZ}; null when the two do not overlap.
     */
    @Nullable
    static int[] chunkWindow(int minX, int maxX, int minZ, int maxZ, int playerChunkX,
        int playerChunkZ, int radius) {
        int minCX = Math.max(minX >> 4, playerChunkX - radius);
        int maxCX = Math.min(maxX >> 4, playerChunkX + radius);
        int minCZ = Math.max(minZ >> 4, playerChunkZ - radius);
        int maxCZ = Math.min(maxZ >> 4, playerChunkZ + radius);
        if (minCX > maxCX || minCZ > maxCZ) {
            return null;
        }
        return new int[]{minCX, maxCX, minCZ, maxCZ};
    }

    /**
     * Why a region is too large for {@code mode}, as {error, requested, limit, unit}; null when it
     * fits. find takes a box of any size and is not checked here.
     *
     * <p>The column modes stop at the first match in each column, so their cost is set by the column
     * count, and charging them for the whole height range made the questions they answer — what is
     * on top of a district, how deep the sea bed lies — need four to sixteen reads (#50).
     */
    @Nullable
    static JsonObject sizeRefusal(String mode, long volume, long columns, long maxVolume) {
        JsonObject refusal = new JsonObject();
        if (COLUMN_MODES.contains(mode)) {
            if (columns <= MAX_COLUMNS) {
                return null;
            }
            refusal.addProperty("error", "A " + mode + " covers at most " + MAX_COLUMNS
                + " columns (128 x 128); that one is " + columns + ". Split it.");
            refusal.addProperty("requested", columns);
            refusal.addProperty("limit", MAX_COLUMNS);
            refusal.addProperty("unit", "columns");
            return refusal;
        }
        if (volume <= maxVolume) {
            return null;
        }
        refusal.addProperty("error", "That region is " + volume + " blocks; one read covers at most "
            + maxVolume + " (limits.maxBlockVolume x " + VOLUME_FACTOR + "). "
            + ("positions".equals(mode)
                ? "Split it, or use mode 'find', which takes a box of any size."
                : "Split it."));
        refusal.addProperty("requested", volume);
        refusal.addProperty("limit", maxVolume);
        refusal.addProperty("unit", "blocks");
        return refusal;
    }

    /** How many chunk columns a block box touches. */
    static long chunkColumns(int minX, int maxX, int minZ, int maxZ) {
        return ((long) (maxX >> 4) - (minX >> 4) + 1) * ((long) (maxZ >> 4) - (minZ >> 4) + 1);
    }

    /** What the first hop of a find learns: where to look. Plain values only. */
    private static final class FindPlan {

        final Region region;
        final List<long[]> chunks;
        final long columns;
        final JsonArray unloaded;
        final int worldIdentity;

        FindPlan(Region region, List<long[]> chunks, long columns, JsonArray unloaded,
            int worldIdentity) {
            this.region = region;
            this.chunks = chunks;
            this.columns = columns;
            this.unloaded = unloaded;
            this.worldIdentity = worldIdentity;
        }
    }

    /** A find's running answer, written on the client thread one hop at a time. */
    private static final class Found {

        final int limit;
        final int nbtLimit;
        final Map<String, int[]> counts = new LinkedHashMap<>();
        final Map<String, JsonArray> positions = new LinkedHashMap<>();
        final JsonObject blockEntities = new JsonObject();
        long matched;
        int listed;
        int nbtListed;
        int chunksSearched;
        int unloadedSince;
        /** A cubic world's search met cubes the client does not hold (#248). */
        boolean unloadedCubes;

        Found(int limit, int nbtLimit) {
            this.limit = limit;
            this.nbtLimit = nbtLimit;
        }
    }

    private static final class Region {

        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;

        Region(int x1, int y1, int z1, int x2, int y2, int z2) {
            // The client world's own range, read live (#248): Cubic Chunks makes a client world cubic
            // after it loads, so a range kept from the load would still say 0-255. Client thread.
            com.micatechnologies.minecraft.mcmcp.regions.YRange height =
                WorldHeight.of(Minecraft.getMinecraft().world);
            minX = Math.min(x1, x2);
            minY = Math.max(height.min, Math.min(y1, y2));
            minZ = Math.min(z1, z2);
            maxX = Math.max(x1, x2);
            maxY = Math.min(height.max, Math.max(y1, y2));
            maxZ = Math.max(z1, z2);
        }

        JsonObject describe() {
            JsonObject json = new JsonObject();
            json.add("from", GameJson.blockPos(new BlockPos(minX, minY, minZ)));
            json.add("to", GameJson.blockPos(new BlockPos(maxX, maxY, maxZ)));
            return json;
        }
    }

    /** One read of one region. Client thread only; holds world references for that long. */
    private static final class Survey {

        private final WorldClient world;
        private final BlockPatterns include;
        private final BlockPatterns exclude;
        private final boolean tileEntitiesOnly;

        /** Building an id string per block is most of the cost of a read; there are few states. */
        private final Map<IBlockState, String> ids = new IdentityHashMap<>();

        /** find's cache: the id of a state that passes the filters, or {@link #NO_MATCH}. */
        private final Map<IBlockState, String> verdicts = new IdentityHashMap<>();

        @SuppressWarnings("RedundantStringConstructorCall")
        private static final String NO_MATCH = new String("");
        private final JsonArray unloadedChunks = new JsonArray();
        /** Write metadata 0 as ':0' rather than the bare id (#216). */
        private final boolean explicitMetadata;

        /** The world's y and whether it is cubic (#248): a cubic world is read a loaded cube at a time. */
        private final com.micatechnologies.minecraft.mcmcp.regions.YRange height;
        private final boolean cubic;
        /** Whether a cubic read met a cube the client does not hold, and so read round it. */
        private boolean unloadedCubes;

        Survey(WorldClient world, BlockPatterns include, BlockPatterns exclude,
            boolean tileEntitiesOnly, boolean explicitMetadata) {
            this.explicitMetadata = explicitMetadata;
            this.height = WorldHeight.of(world);
            this.cubic = WorldHeight.isCubic(world);
            this.world = world;
            this.include = include;
            this.exclude = exclude;
            this.tileEntitiesOnly = tileEntitiesOnly;
        }

        /**
         * The chunk's sections the region reaches, bottom up, as {sectionY, blocks or null}: in vanilla
         * every one, null when empty; in a cubic world only the loaded cubes', so a read never loads one.
         */
        private List<Object[]> sections(Chunk chunk, Region region) {
            List<Object[]> out = new ArrayList<>();
            WorldHeight.forEachSection(world, chunk, region.minY >> 4, region.maxY >> 4,
                (sectionY, blocks) -> out.add(new Object[] {sectionY, blocks}));
            if (cubic && out.size() < (region.maxY >> 4) - (region.minY >> 4) + 1) {
                unloadedCubes = true;
            }
            return out;
        }

        /** In a world that is not 0-255, says so, and that only the cubes the client holds were read. */
        private void cubicNote(JsonObject json) {
            if (height.isVanilla()) {
                return;
            }
            json.addProperty("worldY", height.describe());
            if (unloadedCubes) {
                json.addProperty("cubic", "Cubic world: only the cubes this client holds were read; "
                    + "the parts of the box in cubes it does not hold are not in the answer.");
            }
        }

        /** The loaded chunk holding column (x, z), or null — once per chunk, recording the misses. */
        private Chunk chunkAt(int x, int z, Map<Long, Chunk> seen) {
            long key = ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
            if (seen.containsKey(key)) {
                return seen.get(key);
            }
            Chunk chunk = GameJson.isLoaded(world, new BlockPos(x, 0, z))
                ? world.getChunk(x >> 4, z >> 4) : null;
            if (chunk == null) {
                JsonArray pair = new JsonArray();
                pair.add(x >> 4);
                pair.add(z >> 4);
                unloadedChunks.add(pair);
            }
            seen.put(key, chunk);
            return chunk;
        }

        /** The block's id if it passes the filters, else null. */
        private String matching(Chunk chunk, BlockPos pos) {
            IBlockState state;
            if (cubic) {
                // In a cubic world the chunk's getBlockState loads the cube (#248): loaded cubes only.
                state = WorldHeight.loadedState(world, chunk, pos.getX(), pos.getY(), pos.getZ());
                if (state == null) {
                    unloadedCubes = true;
                    return null;
                }
            }
            else {
                state = chunk.getBlockState(pos);
            }
            return matchingAt(chunk, pos, state);
        }

        /** As {@link #matching}, for a state already read. */
        @Nullable
        private String matchingAt(Chunk chunk, BlockPos pos, IBlockState state) {
            String id = ids.get(state);
            if (id == null) {
                ResourceLocation name = state.getBlock().getRegistryName();
                id = name == null ? "unknown" : name.toString();
                int metadata = state.getBlock().getMetaFromState(state);
                if (metadata != 0 || explicitMetadata) {
                    id = id + ":" + metadata;
                }
                ids.put(state, id);
            }
            if (!include.isEmpty() && !include.matches(id)) {
                return null;
            }
            if (exclude.matches(id)) {
                return null;
            }
            if (tileEntitiesOnly
                && chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK) == null) {
                return null;
            }
            return id;
        }

        /** The state's id if it passes the block filters, else null; once per state, not per block. */
        @Nullable
        private String matchingState(IBlockState state) {
            String verdict = verdicts.get(state);
            if (verdict == null) {
                ResourceLocation name = state.getBlock().getRegistryName();
                String id = name == null ? "unknown" : name.toString();
                int metadata = state.getBlock().getMetaFromState(state);
                if (metadata != 0 || explicitMetadata) {
                    id = id + ":" + metadata;
                }
                boolean passes = (include.isEmpty() || include.matches(id)) && !exclude.matches(id);
                verdict = passes ? id : NO_MATCH;
                verdicts.put(state, verdict);
            }
            return verdict == NO_MATCH ? null : verdict;
        }

        /**
         * Adds one chunk's matches inside {@code region} to {@code found}, a section at a time. An
         * empty section is all air, and air is never what a find is looking for, so it is skipped
         * without reading a block.
         */
        void find(Chunk chunk, Region region, Found found) {
            int minX = Math.max(region.minX, chunk.x << 4);
            int maxX = Math.min(region.maxX, (chunk.x << 4) + 15);
            int minZ = Math.max(region.minZ, chunk.z << 4);
            int maxZ = Math.min(region.maxZ, (chunk.z << 4) + 15);
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (Object[] entry : sections(chunk, region)) {
                int sectionY = (Integer) entry[0];
                ExtendedBlockStorage section = (ExtendedBlockStorage) entry[1];
                if (section == null || section.isEmpty()) {
                    continue;
                }
                int minY = Math.max(region.minY, sectionY << 4);
                int maxY = Math.min(region.maxY, (sectionY << 4) + 15);
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            String id = matchingState(section.get(x & 15, y & 15, z & 15));
                            if (id == null) {
                                continue;
                            }
                            pos.setPos(x, y, z);
                            if (tileEntitiesOnly
                                && chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK) == null) {
                                continue;
                            }
                            record(found, id, pos);
                        }
                    }
                }
            }
        }

        private void record(Found found, String id, BlockPos pos) {
            found.matched++;
            increment(found.counts, id);
            if (found.listed >= found.limit) {
                return;
            }
            JsonArray list = found.positions.get(id);
            if (list == null) {
                list = new JsonArray();
                found.positions.put(id, list);
            }
            JsonArray xyz = new JsonArray();
            xyz.add(pos.getX());
            xyz.add(pos.getY());
            xyz.add(pos.getZ());
            list.add(xyz);
            found.listed++;
            if (found.nbtListed < found.nbtLimit) {
                found.blockEntities.add(pos.getX() + "," + pos.getY() + "," + pos.getZ(),
                    GameJson.blockEntity(world, pos.toImmutable(), false));
                found.nbtListed++;
            }
        }

        JsonObject scan(Region region, String mode, boolean perLayer, int limit) {
            Map<Long, Chunk> chunks = new LinkedHashMap<>();
            Map<String, int[]> counts = new LinkedHashMap<>();
            Map<Integer, Map<String, int[]>> layers = new TreeMap<>();
            Map<String, JsonArray> positions = new LinkedHashMap<>();
            int listed = 0;
            long matched = 0;
            int[] lastListed = null;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int x = region.minX; x <= region.maxX; x++) {
                for (int z = region.minZ; z <= region.maxZ; z++) {
                    Chunk chunk = chunkAt(x, z, chunks);
                    if (chunk == null) {
                        continue;
                    }
                    for (int y = region.minY; y <= region.maxY; y++) {
                        pos.setPos(x, y, z);
                        String id = matching(chunk, pos);
                        if (id == null) {
                            continue;
                        }
                        matched++;
                        increment(counts, id);
                        if (perLayer) {
                            Map<String, int[]> layer = layers.get(y);
                            if (layer == null) {
                                layer = new LinkedHashMap<>();
                                layers.put(y, layer);
                            }
                            increment(layer, id);
                        }
                        if ("positions".equals(mode) && listed < limit) {
                            JsonArray list = positions.get(id);
                            if (list == null) {
                                list = new JsonArray();
                                positions.put(id, list);
                            }
                            JsonArray xyz = new JsonArray();
                            xyz.add(x);
                            xyz.add(y);
                            xyz.add(z);
                            list.add(xyz);
                            listed++;
                            lastListed = new int[]{x, y, z};
                        }
                    }
                }
            }

            JsonObject json = region.describe();
            json.addProperty("matched", matched);
            // Ahead of the positions, not after them: a capped list is cut at some x, which reads
            // exactly like "nothing is there", and a flag at the end of a long list went unseen and
            // nearly had 48 painted blocks placed a second time (#49).
            if ("positions".equals(mode)) {
                json.addProperty("listed", listed);
                if (matched > listed) {
                    json.addProperty("truncated", true);
                    json.add("listedThrough", xyzArray(lastListed));
                    json.addProperty("note", "The list stopped at 'limit'. Positions are listed x "
                        + "first, then z, then y, so everything after listedThrough is left out of "
                        + "'positions' though counted. Raise 'limit' or read from x "
                        + (lastListed == null ? region.minX : lastListed[0]) + " on.");
                }
            }
            if (unloadedChunks.size() > 0) {
                json.add("unloadedChunks", unloadedChunks);
            }
            cubicNote(json);
            json.add("counts", sortedCounts(counts));
            if (perLayer) {
                JsonArray layerArray = new JsonArray();
                for (Map.Entry<Integer, Map<String, int[]>> layer : layers.entrySet()) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("y", layer.getKey());
                    entry.add("counts", sortedCounts(layer.getValue()));
                    layerArray.add(entry);
                }
                json.add("layers", layerArray);
            }
            if ("positions".equals(mode)) {
                JsonObject grouped = new JsonObject();
                for (Map.Entry<String, JsonArray> entry : positions.entrySet()) {
                    grouped.add(entry.getKey(), entry.getValue());
                }
                json.add("positions", grouped);
            }
            return json;
        }

        private static JsonArray xyzArray(@Nullable int[] xyz) {
            JsonArray array = new JsonArray();
            if (xyz != null) {
                for (int value : xyz) {
                    array.add(value);
                }
            }
            return array;
        }

        /**
         * The highest matching block per column, or with {@code fromBottom} the lowest; with
         * {@code withBlocks}, also which block it is, as an index into a palette so a repeated id
         * costs a few bytes rather than its full name.
         *
         * <p>A whole empty section is passed over in one step when air does not match. Now that a
         * column read may span 0-255 (#50), a sea-bed or underside survey would otherwise read every
         * block of the open air above or below what it is looking for.
         */
        JsonObject heightmap(Region region, boolean withBlocks, boolean fromBottom) {
            Map<Long, Chunk> chunks = new LinkedHashMap<>();
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            boolean airMatches = !tileEntitiesOnly
                && matchingState(Blocks.AIR.getDefaultState()) != null;
            JsonArray rows = new JsonArray();
            JsonArray blockRows = new JsonArray();
            Map<String, Integer> paletteIndex = new LinkedHashMap<>();
            // "Nothing matching": -1 in vanilla, where no block is below 0; one under the world's
            // bottom where y may be negative (#248).
            final long none = height.isVanilla() ? -1L : (long) height.min - 1L;
            long highest = Long.MIN_VALUE;
            long lowest = Long.MAX_VALUE;
            Map<Chunk, List<Object[]>> sectionsOf = new IdentityHashMap<>();

            for (int z = region.minZ; z <= region.maxZ; z++) {
                JsonArray row = new JsonArray();
                JsonArray blockRow = new JsonArray();
                for (int x = region.minX; x <= region.maxX; x++) {
                    Chunk chunk = chunkAt(x, z, chunks);
                    if (chunk == null) {
                        row.add(JsonNull.INSTANCE);
                        blockRow.add(JsonNull.INSTANCE);
                        continue;
                    }
                    long top = none;
                    String topId = null;
                    // The column's sections in the walk's direction: in a cubic world its loaded cubes
                    // only, so a walk never loads one and steps over the gaps between them (#248).
                    List<Object[]> walk = sectionsOf.get(chunk);
                    if (walk == null) {
                        walk = sections(chunk, region);
                        if (!fromBottom) {
                            Collections.reverse(walk);
                        }
                        sectionsOf.put(chunk, walk);
                    }
                    columns:
                    for (Object[] entry : walk) {
                        int sectionY = (Integer) entry[0];
                        ExtendedBlockStorage section = (ExtendedBlockStorage) entry[1];
                        if (!airMatches && (section == null || section.isEmpty())) {
                            continue;
                        }
                        int low = Math.max(region.minY, sectionY << 4);
                        int high = Math.min(region.maxY, (sectionY << 4) + 15);
                        for (int i = 0; i <= high - low; i++) {
                            int y = fromBottom ? low + i : high - i;
                            IBlockState state = section == null ? Blocks.AIR.getDefaultState()
                                : section.get(x & 15, y & 15, z & 15);
                            pos.setPos(x, y, z);
                            String id = matchingAt(chunk, pos, state);
                            if (id != null) {
                                top = y;
                                topId = id;
                                break columns;
                            }
                        }
                    }
                    row.add(top);
                    if (topId == null) {
                        blockRow.add(-1);
                    }
                    else {
                        Integer index = paletteIndex.get(topId);
                        if (index == null) {
                            index = paletteIndex.size();
                            paletteIndex.put(topId, index);
                        }
                        blockRow.add(index);
                    }
                    if (top != none) {
                        highest = Math.max(highest, top);
                        lowest = Math.min(lowest, top);
                    }
                }
                rows.add(row);
                blockRows.add(blockRow);
            }

            JsonObject json = region.describe();
            String which = fromBottom ? "the lowest" : "the highest";
            json.addProperty("layout", withBlocks
                ? "heights[z - from.z][x - from.x] is the y of " + which + " matching block and "
                    + "blocks[...] (an index into palette) which block it is; " + none + " = nothing "
                    + "matching, null = chunk not loaded"
                : "heights[z - from.z][x - from.x] is the y of " + which + " matching block; "
                    + none + " = nothing matching, null = chunk not loaded");
            cubicNote(json);
            if (highest != Long.MIN_VALUE) {
                json.addProperty("highest", highest);
                json.addProperty("lowest", lowest);
            }
            if (withBlocks) {
                JsonArray palette = new JsonArray();
                for (String id : paletteIndex.keySet()) {
                    palette.add(id);
                }
                json.add("palette", palette);
                json.add("blocks", blockRows);
            }
            json.add("heights", rows);
            if (unloadedChunks.size() > 0) {
                json.add("unloadedChunks", unloadedChunks);
            }
            return json;
        }

        private static void increment(Map<String, int[]> counts, String id) {
            int[] count = counts.get(id);
            if (count == null) {
                counts.put(id, new int[]{1});
            } else {
                count[0]++;
            }
        }

        /** Most common first, so a truncated reading of the answer still sees what dominates. */
        private static JsonObject sortedCounts(Map<String, int[]> counts) {
            List<Map.Entry<String, int[]>> entries = new ArrayList<>(counts.entrySet());
            Collections.sort(entries, (a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]));
            JsonObject json = new JsonObject();
            for (Map.Entry<String, int[]> entry : entries) {
                json.addProperty(entry.getKey(), entry.getValue()[0]);
            }
            return json;
        }
    }
}
