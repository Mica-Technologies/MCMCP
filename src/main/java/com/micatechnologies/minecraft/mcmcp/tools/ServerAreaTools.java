package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor;
import com.micatechnologies.minecraft.mcmcp.chunkload.ReadTiles;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.NbtProjection;
import com.micatechnologies.minecraft.mcmcp.regions.NearQuery;
import com.micatechnologies.minecraft.mcmcp.regions.YRange;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * Whole-area work done on the server, chunk by chunk: counting what is in a box (#79) and recomputing
 * its light (#75). Both used to mean pulling every cell down to a script, or could not be done at all.
 *
 * <p>Each runs in game-thread slices of about {@link #SLICE_NANOS}, so a district-sized box costs many
 * short stalls with ticks between them rather than one long one.
 */
public final class ServerAreaTools {

    /** How long one game-thread slice may run. */
    private static final long SLICE_NANOS = 25_000_000L;

    /** The largest box either tool takes, in chunks: about 1,000 x 1,000 blocks. */
    private static final int MAX_CHUNKS = 4096;

    /**
     * The largest box a count or a find takes with {@code load: true}, in chunks: about 360 x 360 blocks
     * (#220). Loads are paced, so the time such a call takes is its chunks: finds over 1,000 to 2,000
     * chunks of a live server ran 216 to 450 s each, with a hold cap's room taken throughout. 512 is the
     * default chunks.maxHeldChunksPerCaller, and about two minutes at that pace. A constant, not the
     * caller's cap: a box over a low cap is still read a piece at a time, and a cap raised for builds
     * must not bring the long calls back.
     */
    static final int MAX_LOAD_CHUNKS = 512;

    /** A long walk says how far it is this often, so the orchestrator's no-progress limit does not end it. */
    private static final long REPORT_NANOS = 2_000_000_000L;

    /** Matches one page of server_find_blocks' box mode may return. */
    static final int MAX_FIND_LIMIT = 5000;

    /** The most cells one relight takes; light is far dearer per cell than counting. */
    private static final long MAX_RELIGHT_CELLS = 4_194_304L;

    private ServerAreaTools() {
    }

    public static void register() {
        registerCount();
        registerRelight();
    }

    /**
     * A box from the usual x, y, z, toX, toY, toZ arguments, y clamped to the world's height (#248):
     * a y left out is the world's bottom, a toY left out its top (0 and 255 in vanilla).
     */
    private static final class Box {
        final int minX;
        final int minY;
        final int minZ;
        final int maxX;
        final int maxY;
        final int maxZ;
        final YRange height;

        Box(ToolContext context) {
            height = WorldHeight.server(context.getInt("dimension", 0));
            int x = context.requireInt("x");
            int z = context.requireInt("z");
            int y = context.getInt("y", height.min);
            int toY = context.getInt("toY", context.has("y") ? y : height.max);
            minX = Math.min(x, context.getInt("toX", x));
            maxX = Math.max(x, context.getInt("toX", x));
            minZ = Math.min(z, context.getInt("toZ", z));
            maxZ = Math.max(z, context.getInt("toZ", z));
            minY = height.clamp(Math.min(y, toY));
            maxY = height.clamp(Math.max(y, toY));
        }

        long cells() {
            return ((long) maxX - minX + 1L) * Math.max(0L, (long) maxY - minY + 1L) * ((long) maxZ - minZ + 1L);
        }

        Set<Long> chunks() {
            return ChunkKeys.box(minX, minZ, maxX, maxZ);
        }
    }

    /**
     * The refusal for a box of too many chunks, or null when it may be read. Counted from the corners,
     * before any set of chunks is built and before anything is loaded.
     *
     * <p>With {@code load: true} the limit is {@link #MAX_LOAD_CHUNKS}, and the refusal carries the
     * numbers as structured content so a script can split the box. A job's part is not held to it: a job
     * loads at the server's pace with nobody waiting on the call.
     *
     * @param verb what the tool does with a box: "count" or "search"
     */
    @Nullable
    private static ToolResult sizeRefusal(ToolContext context, Box box, String verb) {
        long chunks = ChunkKeys.boxCount(box.minX, box.minZ, box.maxX, box.maxZ);
        if (chunks > MAX_LOAD_CHUNKS && context.getBoolean("load", false) && !context.isJob()) {
            JsonObject refusal = new JsonObject();
            // Leaving load out is only a way through where the box is within the limit without it.
            refusal.addProperty("error", "That box covers " + String.format(Locale.ROOT, "%,d", chunks)
                + " chunks; with load: true one call reads at most " + MAX_LOAD_CHUNKS + ". Split it into boxes "
                + "of at most " + MAX_LOAD_CHUNKS + " chunks (about 360 x 360 blocks), or run it whole as a job, "
                + "which loads at the server's pace: server_job_submit kind '" + verb + "_blocks' with these "
                + "arguments"
                + (chunks <= MAX_CHUNKS ? "; or leave load out to " + verb + " only the chunks already loaded."
                    : "."));
            refusal.addProperty("requested", chunks);
            refusal.addProperty("limit", MAX_LOAD_CHUNKS);
            refusal.addProperty("unit", "chunks");
            return ToolResult.error(refusal.get("error").getAsString()).withStructured(refusal);
        }
        if (chunks > MAX_CHUNKS) {
            return ToolResult.error("That box covers " + chunks + " chunks; " + verb + " at most " + MAX_CHUNKS
                + " (about 1000 x 1000 blocks) at once.");
        }
        return null;
    }

    private static JsonSchema boxSchema(JsonSchema schema) {
        return schema
            .integer("x", "X of one corner.")
            .integer("y", "Y of one corner. Defaults to the world's bottom (0).")
            .integer("z", "Z of one corner.")
            .integer("toX", "X of the opposite corner. Defaults to x.")
            .integer("toY", "Y of the opposite corner. Defaults to the world's top (255 in a vanilla world), or y if y is given.")
            .integer("toZ", "Z of the opposite corner. Defaults to z.")
            .integer("dimension", "Dimension id. Defaults to 0.")
            .bool("load", "Load the box's unloaded chunks for this call, and release them afterwards.");
    }

    // ------------------------------------------------------------------
    // Counting
    // ------------------------------------------------------------------

    private static void registerCount() {
        McpRegistry.registerTool(McpTool.named("server_count_blocks")
            .title("Count blocks in a region")
            .description("Count the blocks in a box by type, on the server, without listing them: 'how many "
                + "X are here' or 'is anything but terrain in this footprint' over a whole district in one "
                + "call. 'include' and 'exclude' take ids, namespaces ending in ':' or patterns with '*' anywhere. "
                + "Returns counts per block id, most first, with a few sample positions of each; 'extents' adds "
                + "where each lives (min and max corner), 'byY' its count per layer. Air is left out unless "
                + "includeAir. Unloaded chunks are listed and not counted; pass load: true to count them, a piece at a time, in a box of "
                + "at most " + MAX_LOAD_CHUNKS + " chunks (about 360 x 360 blocks). A filter no registered block matches is listed in "
                + "filtersMatchingNoBlock.")
            .schema(boxSchema(JsonSchema.object())
                .array("include", "Only count these blocks.", Json.obj("type", "string"))
                .array("exclude", "Never count these blocks, e.g. the natural ones.", Json.obj("type", "string"))
                .bool("includeAir", "Count air too. Default false.")
                .bool("byState", "Count each metadata value apart ('minecraft:wool:14'). Default false.")
                .integer("samples", "Sample positions listed per block. Default 3.", 0, 20)
                .integer("limit", "Block types listed, most first. Default 100.", 1, 1000)
                .bool("extents", "Add each block's bounding box, min: [x, y, z] and max: [x, y, z]. Default false.")
                .bool("byY", "Add each block's count per y layer, byY: [[y, count], ...] for the layers that "
                    + "have any: counts per floor. Default false.")
                .required("x", "z")
                .build())
            .alias("blocks", "include")
            .serverOnly()
            .readOnly()
            .handler(ServerAreaTools::count)
            .build());
    }

    private static ToolResult count(final ToolContext context) throws Exception {
        final Box box = new Box(context);
        ToolResult refused = sizeRefusal(context, box, "count");
        if (refused != null) {
            return refused;
        }
        final Set<Long> chunks = box.chunks();
        final int dimension = context.getInt("dimension", 0);
        final List<String> include = Json.getStringList(context.getArguments(), "include");
        final List<String> exclude = Json.getStringList(context.getArguments(), "exclude");
        final boolean includeAir = context.getBoolean("includeAir", false);
        final boolean byState = context.getBoolean("byState", false);
        final int samples = context.getBoundedInt("samples", 3, 0, 20);
        final int limit = context.getBoundedInt("limit", 100, 1, 1000);
        final boolean extents = context.getBoolean("extents", false);
        final boolean byY = context.getBoolean("byY", false);

        // State id -> whether it is counted, worked out once per state rather than once per cell.
        final Map<Integer, String> keys = new HashMap<>();
        final Map<String, Counted> counts = new HashMap<>();
        final Map<String, JsonArray> sampled = new HashMap<>();
        final long[] counted = {0L};
        final List<Long> pending = new ArrayList<>(chunks);
        // Progress by the clock, not by the slice or the box's size (#220): one report a slice floods the
        // link, and a small box of slow chunks said nothing at all.
        final long[] lastReport = {System.nanoTime()};
        return ServerChunkTools.walk(context, dimension, box.minX, box.minZ, box.maxX, box.maxZ, 0, false,
            ServerChunkTools.cubesOfY(context, "y", box.minY, box.maxY), tile -> {
            int done = tile.firstChunk;
            int end = tile.lastChunk + 1;
            while (done < end) {
                final int from = done;
                done = context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    long started = System.nanoTime();
                    int at = from;
                    while (at < end && (at == from || System.nanoTime() - started < SLICE_NANOS)) {
                        long key = pending.get(at++);
                        Chunk chunk = world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key));
                        if (chunk != null) {
                            countChunk(world, chunk, box, keys, include, exclude, includeAir, byState, extents, byY, counts,
                                sampled, samples, counted);
                        }
                    }
                    return at;
                });
                if (System.nanoTime() - lastReport[0] >= REPORT_NANOS) {
                    lastReport[0] = System.nanoTime();
                    context.reportProgress(done, pending.size(), "Counted " + done + " of " + pending.size() + " chunks");
                }
            }
            return true;
        }, chunksBlock -> {
            List<Map.Entry<String, Counted>> sorted = new ArrayList<>(counts.entrySet());
            sorted.sort((a, b) -> Long.compare(b.getValue().count, a.getValue().count));
            JsonArray blocks = new JsonArray();
            for (int i = 0; i < sorted.size() && i < limit; i++) {
                Counted tally = sorted.get(i).getValue();
                JsonObject entry = new JsonObject();
                entry.addProperty("block", sorted.get(i).getKey());
                entry.addProperty("count", tally.count);
                JsonArray positions = sampled.get(sorted.get(i).getKey());
                if (positions != null && positions.size() > 0) {
                    entry.add("samples", positions);
                }
                if (tally.min != null) {
                    entry.add("min", xyz(tally.min));
                    entry.add("max", xyz(tally.max));
                }
                if (tally.perY != null || tally.perYSparse != null) {
                    entry.add("byY", tally.layers());
                }
                blocks.add(entry);
            }
            JsonObject json = new JsonObject();
            json.addProperty("dimension", dimension);
            json.addProperty("cells", box.cells());
            json.addProperty("counted", counted[0]);
            json.addProperty("types", counts.size());
            if (sorted.size() > limit) {
                json.addProperty("typesNotListed", sorted.size() - limit);
            }
            json.add("blocks", blocks);
            json.add("chunks", chunksBlock);
            cubicNote(json, box.height, "counted", chunksBlock);
            // A bare 0 read as "none here" when it meant "not looked at" or "that filter names nothing"
            // (#208): say which.
            JsonArray unmatched = filtersMatchingNoBlock(include);
            unmatched.addAll(filtersMatchingNoBlock(exclude));
            if (unmatched.size() > 0) {
                json.add("filtersMatchingNoBlock", unmatched);
            }
            int unloaded = chunksBlock == null ? 0 : Json.getInt(chunksBlock, "unloaded", 0);
            if (counted[0] == 0 && unloaded > 0) {
                json.addProperty("note", "Nothing counted, but " + unloaded + " chunk(s) of the box are not "
                    + "loaded and were not read. Pass load: true to count them.");
            }
            return ToolResult.structured(json);
        });
    }

    /**
     * In a world that is not 0-255 (#248), says what the box was clamped to and that only loaded cubes
     * were read: a cube not loaded is neither counted nor air. With load: true, how many cubes the call
     * loaded and how many are not saved (#252), from the {@code chunks} block's {@code cubes}.
     */
    static void cubicNote(JsonObject json, YRange height, String verb, @javax.annotation.Nullable JsonObject chunks) {
        if (height.isVanilla()) {
            return;
        }
        json.addProperty("worldY", height.describe());
        JsonObject cubes = chunks != null && chunks.has("cubes") && chunks.get("cubes").isJsonObject()
            ? chunks.getAsJsonObject("cubes") : null;
        if (cubes == null) {
            json.addProperty("cubic", "Only loaded cubes are " + verb + ". Pass load: true with y (and toY) to "
                + "load the saved cubes between them.");
        }
        else if (!cubes.has("loaded")) {
            json.addProperty("cubic", "Only loaded cubes are " + verb + ": this call gave no y, so load: true "
                + "loaded no cube. Pass y (and toY) to load the saved cubes between them.");
        }
        else {
            int notSaved = Json.getInt(cubes, "notSaved", 0);
            json.addProperty("cubic", "Loaded cubes are " + verb + ": " + Json.getInt(cubes, "loaded", 0)
                + " loaded for this call, " + Json.getInt(cubes, "alreadyLoaded", 0) + " already loaded"
                + (notSaved > 0 ? ", " + notSaved + " not saved (never generated, so not loaded or " + verb + ")" : "")
                + ".");
        }
    }

    /**
     * The filter entries no registered block can match: a typo, or a namespace no mod here has. An id
     * filter is checked as given; a namespace or a pattern against every block id.
     */
    static JsonArray filtersMatchingNoBlock(List<String> filters) {
        JsonArray unmatched = new JsonArray();
        for (String filter : filters) {
            boolean found = false;
            for (ResourceLocation id : Block.REGISTRY.getKeys()) {
                if (NbtProjection.matches(id.toString(), java.util.Collections.singletonList(filter))) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                unmatched.add(filter);
            }
        }
        return unmatched;
    }

    /** One block's tally: its count, and its extents and layers when they were asked for (#123). */
    private static final class Counted {
        long count;
        int[] min;
        int[] max;
        /** Count per layer, from {@link #perYBase} up: an array for a box of ordinary height. */
        long[] perY;
        int perYBase;
        /** Count per layer for a box taller than {@link #DENSE_LAYERS}: a cubic world's whole height (#248). */
        java.util.TreeMap<Integer, long[]> perYSparse;

        /** The tallest box whose layers are counted in an array. */
        static final int DENSE_LAYERS = 4096;

        Counted(boolean extents, boolean byY, int boxMinY, int boxMaxY) {
            if (extents) {
                min = new int[] {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
                max = new int[] {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
            }
            if (byY) {
                long layers = (long) boxMaxY - boxMinY + 1L;
                if (layers <= DENSE_LAYERS) {
                    perY = new long[(int) Math.max(1L, layers)];
                    perYBase = boxMinY;
                }
                else {
                    perYSparse = new java.util.TreeMap<>();
                }
            }
        }

        /** Each layer with any, bottom up, as [y, count]. */
        JsonArray layers() {
            JsonArray layers = new JsonArray();
            if (perY != null) {
                for (int i = 0; i < perY.length; i++) {
                    if (perY[i] > 0) {
                        JsonArray layer = new JsonArray();
                        layer.add(perYBase + i);
                        layer.add(perY[i]);
                        layers.add(layer);
                    }
                }
            }
            else if (perYSparse != null) {
                for (Map.Entry<Integer, long[]> entry : perYSparse.entrySet()) {
                    JsonArray layer = new JsonArray();
                    layer.add(entry.getKey());
                    layer.add(entry.getValue()[0]);
                    layers.add(layer);
                }
            }
            return layers;
        }

        void add(int x, int y, int z) {
            count++;
            if (min != null) {
                min[0] = Math.min(min[0], x);
                min[1] = Math.min(min[1], y);
                min[2] = Math.min(min[2], z);
                max[0] = Math.max(max[0], x);
                max[1] = Math.max(max[1], y);
                max[2] = Math.max(max[2], z);
            }
            if (perY != null) {
                perY[y - perYBase]++;
            }
            else if (perYSparse != null) {
                perYSparse.computeIfAbsent(y, layer -> new long[1])[0]++;
            }
        }
    }

    private static JsonArray xyz(int[] cell) {
        JsonArray json = new JsonArray();
        json.add(cell[0]);
        json.add(cell[1]);
        json.add(cell[2]);
        return json;
    }

    /** Game thread: one chunk's share of the box, read straight from its sections. */
    private static void countChunk(WorldServer world, Chunk chunk, Box box, Map<Integer, String> keys, List<String> include,
                                   List<String> exclude, boolean includeAir, boolean byState, boolean extents,
                                   boolean byY, Map<String, Counted> counts, Map<String, JsonArray> sampled,
                                   int samples, long[] counted) {
        int baseX = chunk.x << 4;
        int baseZ = chunk.z << 4;
        int fromX = Math.max(box.minX, baseX) - baseX;
        int toX = Math.min(box.maxX, baseX + 15) - baseX;
        int fromZ = Math.max(box.minZ, baseZ) - baseZ;
        int toZ = Math.min(box.maxZ, baseZ + 15) - baseZ;
        // Section by section, through WorldHeight (#248): a cubic world's blocks are in its cubes, and its
        // chunk's own sections are empty, which counted nothing anywhere in such a world.
        WorldHeight.forEachSection(world, chunk, box.minY >> 4, box.maxY >> 4, (sectionY, section) -> {
            if ((section == null || section.isEmpty()) && !includeAir) {
                // An empty section is all air.
                return;
            }
            int fromY = Math.max(box.minY, sectionY << 4);
            int toY = Math.min(box.maxY, (sectionY << 4) + 15);
            for (int y = fromY; y <= toY; y++) {
                countLayer(section, y, baseX, baseZ, fromX, toX, fromZ, toZ, keys, include, exclude, includeAir,
                    byState, extents, byY, counts, sampled, samples, counted, box.minY, box.maxY);
            }
        });
    }

    /** Game thread: one y layer of one section's share of the box. */
    private static void countLayer(@Nullable ExtendedBlockStorage section, int y, int baseX, int baseZ, int fromX,
                                   int toX, int fromZ, int toZ, Map<Integer, String> keys, List<String> include,
                                   List<String> exclude, boolean includeAir, boolean byState, boolean extents,
                                   boolean byY, Map<String, Counted> counts, Map<String, JsonArray> sampled,
                                   int samples, long[] counted, int boxMinY, int boxMaxY) {
        {
            for (int z = fromZ; z <= toZ; z++) {
                for (int x = fromX; x <= toX; x++) {
                    IBlockState state = section == null
                        ? Blocks.AIR.getDefaultState() : section.get(x, y & 15, z);
                    int stateId = Block.getStateId(state);
                    String key;
                    if (keys.containsKey(stateId)) {
                        key = keys.get(stateId);
                    }
                    else {
                        key = keyFor(state, include, exclude, includeAir, byState);
                        keys.put(stateId, key);
                    }
                    if (key == null) {
                        continue;
                    }
                    counted[0]++;
                    Counted count = counts.get(key);
                    if (count == null) {
                        count = new Counted(extents, byY, boxMinY, boxMaxY);
                        counts.put(key, count);
                    }
                    count.add(baseX + x, y, baseZ + z);
                    if (samples > 0) {
                        JsonArray positions = sampled.get(key);
                        if (positions == null) {
                            positions = new JsonArray();
                            sampled.put(key, positions);
                        }
                        if (positions.size() < samples) {
                            JsonArray pos = new JsonArray();
                            pos.add(baseX + x);
                            pos.add(y);
                            pos.add(baseZ + z);
                            positions.add(pos);
                        }
                    }
                }
            }
        }
    }

    /** What a state is counted as, or null if it is not counted at all. */
    private static String keyFor(IBlockState state, List<String> include, List<String> exclude, boolean includeAir,
                                 boolean byState) {
        Block block = state.getBlock();
        if (!includeAir && block == Blocks.AIR) {
            return null;
        }
        ResourceLocation name = block.getRegistryName();
        String id = name == null ? "unknown" : name.toString();
        if (!include.isEmpty() && !NbtProjection.matches(id, include)) {
            return null;
        }
        if (!exclude.isEmpty() && NbtProjection.matches(id, exclude)) {
            return null;
        }
        return byState ? id + ":" + block.getMetaFromState(state) : id;
    }

    // ------------------------------------------------------------------
    // Finding (server_find_blocks' box mode, #84)
    // ------------------------------------------------------------------

    /** Positions listed under near.unresolved, at most. */
    private static final int MAX_UNRESOLVED_LISTED = 100;

    /**
     * Lists every cell in a box whose block matches {@code patterns}, chunk by chunk, with its
     * metadata. Pages end on a whole layer of a chunk, so a page holds at most {@code limit} + 255
     * matches; the cursor says where the next one starts.
     *
     * <p>With {@code near} (#125), a match is kept only if {@code nearby} blocks are (or are not)
     * within its radius. Neighbours are read from loaded chunks wherever they are, inside the box or
     * not, and {@code load} loads the box's chunks widened by the radius.
     */
    static ToolResult findInBox(final ToolContext context, final List<String> patterns,
                                final List<String> nearby, final NearQuery near) throws Exception {
        final Box box = new Box(context);
        ToolResult refused = sizeRefusal(context, box, "search");
        if (refused != null) {
            return refused;
        }
        final List<Long> pending = new ArrayList<>(box.chunks());
        final int dimension = context.getInt("dimension", 0);
        final int limit = context.getBoundedInt("limit", 1000, 1, MAX_FIND_LIMIT);
        // The cursor counts layers: chunk index times a stride, plus the layer's height above a base. In
        // a vanilla world the base is 0 and the stride 256, as it always was; in a taller one (#248) they
        // cover the box's own sections.
        final int base = box.height.isVanilla() ? 0 : (box.minY >> 4) << 4;
        final long stride = box.height.isVanilla() ? 256L : (((long) (box.maxY >> 4) - (box.minY >> 4) + 1L) << 4);
        final long end = pending.size() * stride;
        final long start;
        try {
            start = context.has("cursor") ? Long.parseLong(context.getString("cursor", "0").trim()) : 0L;
        }
        catch (NumberFormatException e) {
            return ToolResult.error("'cursor' is the value a previous page returned, a whole number.");
        }
        if (start < 0 || start > end) {
            return ToolResult.error("That cursor is not from a page of this box. Start again without one.");
        }
        final Finder finder = new Finder(box, patterns, nearby, near);
        final long[] at = {start};
        // Progress by the clock, as the count's.
        final long[] lastReport = {System.nanoTime()};
        // In a cubic world, the cubes of the box's y and of 'near''s reach above and below it (#252).
        final int reach = near == null ? 0 : near.radius();
        return ServerChunkTools.walk(context, dimension, box.minX, box.minZ, box.maxX, box.maxZ,
            reach, false, ServerChunkTools.cubesOfY(context, "y", box.minY - reach, box.maxY + reach),
            new ServerChunkTools.TileReader() {
            @Override
            public boolean needs(ReadTiles.Tile tile) {
                return at[0] < end && finder.matches.size() < limit && at[0] / stride <= tile.lastChunk;
            }

            @Override
            public boolean read(ReadTiles.Tile tile) {
            at[0] = Math.max(at[0], tile.firstChunk * stride);
            final long tileEnd = Math.min(end, (tile.lastChunk + 1) * stride);
            while (at[0] < tileEnd && finder.matches.size() < limit) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    // Chunks may unload between slices, so what this one looked up is forgotten after it.
                    finder.beginSlice(world);
                    long started = System.nanoTime();
                    while (at[0] < tileEnd && finder.matches.size() < limit
                        && System.nanoTime() - started < SLICE_NANOS) {
                        int index = (int) (at[0] / stride);
                        int y = (int) (base + at[0] % stride);
                        if (y < box.minY) {
                            at[0] = index * stride + (box.minY - base);
                            continue;
                        }
                        if (y > box.maxY) {
                            at[0] = (index + 1) * stride;
                            continue;
                        }
                        long key = pending.get(index);
                        Chunk chunk = world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key));
                        if (chunk == null) {
                            at[0] = (index + 1) * stride;
                            continue;
                        }
                        ExtendedBlockStorage section = WorldHeight.section(world, chunk, y >> 4);
                        if (section == null || section.isEmpty()) {
                            // Straight to the next section with blocks: in a cubic world, the next loaded
                            // cube, rather than one empty section at a time up a billion blocks.
                            int next = WorldHeight.nextSectionWithBlocks(world, chunk, (y >> 4) + 1, box.maxY >> 4);
                            at[0] = next == Integer.MAX_VALUE ? (index + 1) * stride
                                : index * stride + ((long) next << 4) - base;
                            continue;
                        }
                        finder.layer(chunk, section, y);
                        at[0]++;
                    }
                    finder.endSlice();
                    return null;
                });
                if (System.nanoTime() - lastReport[0] >= REPORT_NANOS) {
                    lastReport[0] = System.nanoTime();
                    context.reportProgress(at[0] / stride, pending.size(), "Searched " + (at[0] / stride) + " of "
                        + pending.size() + " chunks");
                }
            }
            return finder.matches.size() < limit;
            }
        }, chunksBlock -> {
            JsonArray palette = finder.palette;
            for (int i = 0; i < palette.size(); i++) {
                palette.get(i).getAsJsonObject().addProperty("count", finder.paletteCounts.get(i)[0]);
            }
            JsonObject json = new JsonObject();
            json.addProperty("dimension", dimension);
            json.addProperty("matches", finder.matches.size());
            json.addProperty("format", near != null && near.mode() == NearQuery.Mode.WITH
                ? "[x, y, z, palette index, [[x, y, z] of up to " + NearQuery.MAX_REPORTED + " nearby blocks]]"
                : "[x, y, z, palette index]");
            json.add("palette", palette);
            json.add("positions", finder.matches);
            if (near != null) {
                json.add("near", finder.nearSummary());
            }
            json.addProperty("complete", at[0] >= end);
            if (at[0] < end) {
                json.addProperty("cursor", String.valueOf(at[0]));
                json.addProperty("note", "More matches may follow: call again with the same box and this cursor.");
            }
            json.add("chunks", chunksBlock);
            cubicNote(json, box.height, "searched", chunksBlock);
            return ToolResult.structured(json);
        });
    }

    // ------------------------------------------------------------------
    // Finding round a point (server_find_blocks' cube mode)
    // ------------------------------------------------------------------

    /** Cells the cube search visits between looks at the clock. */
    private static final int CUBE_CELLS_PER_CLOCK = 256;

    /**
     * Lists the cells within {@code radius} of x, y, z whose block matches {@code targets}, nearest
     * shell first, in game-thread slices of about {@link #SLICE_NANOS} (#220). In one task it held the
     * server thread for the whole cube, and it walked the whole cube once per shell to find that
     * shell's surface: quartic in the radius, 554 million steps for the 17 million cells of radius 128.
     *
     * <p>Loaded cells only: nothing is loaded, and a chunk may unload between slices, which reads as it
     * would have had it been unloaded from the start.
     */
    static ToolResult findInCube(final ToolContext context, final List<String> targets) throws Exception {
        final String blockId = String.join(", ", targets);
        final Map<Integer, Boolean> matching = new HashMap<>();
        final int centreX = context.requireInt("x");
        final int centreY = context.requireInt("y");
        final int centreZ = context.requireInt("z");
        final int radius = context.getBoundedInt("radius", 16, 1, McmcpConfig.getMaxScanRadius());
        final int dimension = context.getInt("dimension", 0);
        final int limit = context.getBoundedInt("limit", 64, 1, 500);
        final YRange height = WorldHeight.server(dimension);

        // Written by the game thread one task at a time, read here after each.
        final ShellWalk walk = new ShellWalk(radius);
        final JsonArray found = new JsonArray();
        final int[] scanned = {0};
        final boolean[] finished = {false};
        long lastReport = System.nanoTime();
        while (!finished[0]) {
            context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                long started = System.nanoTime();
                int steps = 0;
                // Expanding shells outward from the centre, so results come out nearest-first and
                // hitting the limit early returns the closest matches rather than an arbitrary corner
                // of the box.
                while (found.size() < limit) {
                    if (!walk.next()) {
                        break;
                    }
                    int y = centreY + walk.dy;
                    if (height.contains(y)) {
                        pos.setPos(centreX + walk.dx, y, centreZ + walk.dz);
                        if (world.isBlockLoaded(pos)) {
                            scanned[0]++;
                            IBlockState state = world.getBlockState(pos);
                            Boolean match = matching.get(Block.getStateId(state));
                            if (match == null) {
                                ResourceLocation name = state.getBlock().getRegistryName();
                                match = state.getBlock() != Blocks.AIR && NbtProjection.matches(
                                    name == null ? "unknown" : name.toString(), targets);
                                matching.put(Block.getStateId(state), match);
                            }
                            if (match) {
                                JsonObject hit = GameJson.blockPos(pos);
                                if (targets.size() > 1 || NbtProjection.isPattern(targets.get(0))) {
                                    ResourceLocation name = state.getBlock().getRegistryName();
                                    hit.addProperty("block", name == null ? "unknown" : name.toString());
                                }
                                hit.addProperty("metadata", state.getBlock().getMetaFromState(state));
                                hit.addProperty("distance", Math.round(Math.sqrt(walk.dx * walk.dx
                                    + walk.dy * walk.dy + walk.dz * walk.dz) * 100.0D) / 100.0D);
                                found.add(hit);
                            }
                        }
                    }
                    // The clock every so many cells, not every cell: reading it costs about what a cell does.
                    if (++steps % CUBE_CELLS_PER_CLOCK == 0 && System.nanoTime() - started >= SLICE_NANOS) {
                        break;
                    }
                }
                finished[0] = walk.finished || found.size() >= limit;
                return null;
            });
            // By the clock, not by the slice: a slice is 25 ms, and one report each floods the link.
            if (!finished[0] && System.nanoTime() - lastReport >= REPORT_NANOS) {
                lastReport = System.nanoTime();
                context.reportProgress(walk.shell, radius + 1, "Searched " + walk.shell + " of " + (radius + 1)
                    + " shells");
            }
        }

        JsonObject json = new JsonObject();
        json.addProperty("block", blockId);
        json.addProperty("dimension", dimension);
        json.addProperty("searchRadius", radius);
        json.addProperty("blocksScanned", scanned[0]);
        json.addProperty("matches", found.size());
        json.addProperty("truncated", found.size() >= limit);
        json.add("positions", com.micatechnologies.minecraft.mcmcp.json.JsonTables.table(found));
        return ToolResult.structured(json);
    }

    /**
     * The cells of a cube round a point as offsets, shell by shell outward: shell s is the cells whose
     * largest offset on any axis is s. Within a shell x runs outermost, then y, then z, each from -s
     * to s, which is the order the search has always listed a shell's matches in.
     *
     * <p>A column of a shell that is not on its x or y face has two cells, z = -s and z = s. They are
     * stepped to directly; the walk used to pass through every cell between them, in every shell.
     */
    static final class ShellWalk {
        private final int radius;
        int shell;
        int dx;
        int dy;
        int dz;
        boolean finished;
        private boolean started;

        ShellWalk(int radius) {
            this.radius = radius;
        }

        /** Moves to the next cell; false, and {@link #finished}, once the last shell is done. */
        boolean next() {
            if (finished) {
                return false;
            }
            if (!started) {
                // Shell 0 is the centre alone.
                started = true;
                return true;
            }
            boolean onFace = Math.max(Math.abs(dx), Math.abs(dy)) == shell;
            if (onFace ? dz < shell : dz < 0) {
                dz = onFace ? dz + 1 : shell;
                return true;
            }
            if (dy < shell) {
                dy++;
            }
            else if (dx < shell) {
                dx++;
                dy = -shell;
            }
            else {
                if (shell >= radius) {
                    finished = true;
                    return false;
                }
                shell++;
                dx = -shell;
                dy = -shell;
            }
            dz = -shell;
            return true;
        }
    }

    /**
     * One box search's state across its slices: the palette, the matches, and for {@code near} the
     * neighbourhood reads. Game thread only, between {@link #beginSlice} and {@link #endSlice}.
     */
    private static final class Finder implements NearQuery.Neighbourhood {
        final Box box;
        final List<String> patterns;
        final List<String> nearby;
        final NearQuery near;
        /** Whether air, including an empty section, is one of the nearby blocks. */
        final boolean nearAir;
        /** State id -> palette index, or -1 for a state that does not match. */
        final Map<Integer, Integer> paletteOf = new HashMap<>();
        final JsonArray palette = new JsonArray();
        final List<long[]> paletteCounts = new ArrayList<>();
        final JsonArray matches = new JsonArray();
        /** State id -> whether it is one of the nearby blocks. */
        final Map<Integer, Boolean> nearbyOf = new HashMap<>();
        final JsonArray unresolvedListed = new JsonArray();
        long candidates;
        long unresolved;

        private WorldServer world;
        private final Map<Long, Chunk> chunkCache = new HashMap<>();
        private long lastKey = Long.MIN_VALUE;
        private Chunk lastChunk;

        Finder(Box box, List<String> patterns, List<String> nearby, NearQuery near) {
            this.box = box;
            this.patterns = patterns;
            this.nearby = nearby;
            this.near = near;
            this.nearAir = nearby != null && NearQuery.namesAir(nearby);
        }

        void beginSlice(WorldServer world) {
            this.world = world;
        }

        void endSlice() {
            world = null;
            chunkCache.clear();
            lastKey = Long.MIN_VALUE;
            lastChunk = null;
        }

        /** One y layer of one chunk's share of the box. */
        void layer(Chunk chunk, ExtendedBlockStorage section, int y) {
            int baseX = chunk.x << 4;
            int baseZ = chunk.z << 4;
            int fromX = Math.max(box.minX, baseX) - baseX;
            int toX = Math.min(box.maxX, baseX + 15) - baseX;
            int fromZ = Math.max(box.minZ, baseZ) - baseZ;
            int toZ = Math.min(box.maxZ, baseZ + 15) - baseZ;
            for (int z = fromZ; z <= toZ; z++) {
                for (int x = fromX; x <= toX; x++) {
                    IBlockState state = section.get(x, y & 15, z);
                    int stateId = Block.getStateId(state);
                    Integer entry = paletteOf.get(stateId);
                    if (entry == null) {
                        entry = -1;
                        Block block = state.getBlock();
                        String id = idOf(block);
                        if (block != Blocks.AIR && NbtProjection.matches(id, patterns)) {
                            entry = palette.size();
                            JsonObject item = new JsonObject();
                            item.addProperty("block", id);
                            item.addProperty("metadata", block.getMetaFromState(state));
                            palette.add(item);
                            paletteCounts.add(new long[1]);
                        }
                        paletteOf.put(stateId, entry);
                    }
                    if (entry < 0) {
                        continue;
                    }
                    int worldX = baseX + x;
                    int worldZ = baseZ + z;
                    JsonArray hit = new JsonArray();
                    hit.add(worldX);
                    hit.add(y);
                    hit.add(worldZ);
                    hit.add(entry);
                    if (near != null) {
                        candidates++;
                        NearQuery.Outcome decided = near.check(worldX, y, worldZ, this);
                        if (decided.verdict == NearQuery.Verdict.UNRESOLVED) {
                            unresolved++;
                            if (unresolvedListed.size() < MAX_UNRESOLVED_LISTED) {
                                unresolvedListed.add(hit);
                            }
                            continue;
                        }
                        if (decided.verdict == NearQuery.Verdict.DROPPED) {
                            continue;
                        }
                        if (near.mode() == NearQuery.Mode.WITH) {
                            JsonArray found = new JsonArray();
                            for (int[] position : decided.found) {
                                JsonArray at = new JsonArray();
                                at.add(position[0]);
                                at.add(position[1]);
                                at.add(position[2]);
                                found.add(at);
                            }
                            hit.add(found);
                        }
                    }
                    paletteCounts.get(entry)[0]++;
                    matches.add(hit);
                }
            }
        }

        /** Reads a neighbour from a loaded chunk, never loading one. */
        @Override
        public int probe(int x, int y, int z) {
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            long key = ChunkKeys.of(chunkX, chunkZ);
            Chunk chunk;
            if (key == lastKey) {
                chunk = lastChunk;
            }
            else {
                if (chunkCache.containsKey(key)) {
                    chunk = chunkCache.get(key);
                }
                else {
                    chunk = world.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
                    chunkCache.put(key, chunk);
                }
                lastKey = key;
                lastChunk = chunk;
            }
            if (chunk == null || !WorldHeight.sectionLoaded(world, chunkX, y >> 4, chunkZ)) {
                return NearQuery.UNLOADED;
            }
            ExtendedBlockStorage section = WorldHeight.section(world, chunk, y >> 4);
            // An empty section is all air, and so is an air cell: both match only if near.blocks names
            // air (#135), never through a namespace or "*".
            if (section == null || section.isEmpty()) {
                return nearAir ? NearQuery.MATCH : NearQuery.NO_MATCH;
            }
            IBlockState state = section.get(x & 15, y & 15, z & 15);
            int stateId = Block.getStateId(state);
            Boolean match = nearbyOf.get(stateId);
            if (match == null) {
                Block block = state.getBlock();
                match = block == Blocks.AIR ? nearAir : NbtProjection.matches(idOf(block), nearby);
                nearbyOf.put(stateId, match);
            }
            return match ? NearQuery.MATCH : NearQuery.NO_MATCH;
        }

        JsonObject nearSummary() {
            JsonObject json = new JsonObject();
            json.add("blocks", Json.arrayOfStrings(nearby));
            json.addProperty("radius", near.radius());
            json.addProperty("mode", near.mode() == NearQuery.Mode.WITH ? "with" : "without");
            json.addProperty("distance", near.faces() ? "faces only (along an axis)" : "box (Chebyshev)");
            json.addProperty("checked", candidates);
            json.addProperty("unresolved", unresolved);
            if (unresolved > 0) {
                json.add("unresolvedPositions", unresolvedListed);
                json.addProperty("unresolvedNote", "These matches found no nearby block among loaded cells, but "
                    + "their neighbourhood reaches an unloaded chunk, so they could go either way. Pass "
                    + "load: true to settle them.");
            }
            return json;
        }

        @Override
        public YRange height() {
            return box.height;
        }

        private static String idOf(Block block) {
            ResourceLocation name = block.getRegistryName();
            return name == null ? "unknown" : name.toString();
        }
    }

    // ------------------------------------------------------------------
    // Relighting
    // ------------------------------------------------------------------

    private static void registerRelight() {
        McpRegistry.registerTool(McpTool.named("server_relight")
            .title("Recompute light in a region")
            .description("Recompute block light and sky light over a box, then resend its chunks to players. "
                + "Use after bulk writes without neighbour updates, which leave stale dark patches on new "
                + "facades and plazas until something else relights them. Every cell of the box's columns "
                + "that sees the sky is set to full sky light first, from the ground to the top of the world, "
                + "whatever the box's y range, so open ground never comes out dark. Changes no blocks. At most "
                + MAX_RELIGHT_CELLS + " cells a call; light is dear, so keep the box to what was written.")
            .schema(boxSchema(JsonSchema.object())
                .required("x", "z")
                .build())
            .serverOnly()
            .idempotent()
            .handler(ServerAreaTools::relight)
            .build());
    }

    private static ToolResult relight(final ToolContext context) throws Exception {
        final Box box = new Box(context);
        if (box.cells() > MAX_RELIGHT_CELLS) {
            return ToolResult.error("That box is " + box.cells() + " cells; relight at most " + MAX_RELIGHT_CELLS
                + " at once. Limit y to the height that was built, or relight in pieces.");
        }
        final int dimension = context.getInt("dimension", 0);
        // Vanilla's checkLight does nothing at a cell unless everything within 16 blocks is loaded,
        // so the box's own chunks leave its edges unrelit (#82). A one-chunk margin covers that.
        final Set<Long> chunks = ChunkKeys.box(box.minX - 16, box.minZ - 16, box.maxX + 16, box.maxZ + 16);
        // In a cubic world, the cubes of the box's y and 16 blocks round it, when y is given (#252).
        return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
            context.has("y") ? ServerChunkTools.cubesOfBox(context, box.minY - 16, box.maxY + 16) : null, outcome -> {
            final List<Long> pending = new ArrayList<>(box.chunks());
            // cells checked, cells whose light changed, chunks resent, cells skipped for unloaded
            // neighbours, column heights corrected, open-sky cells raised to 15
            final long[] totals = {0L, 0L, 0L, 0L, 0L, 0L};
            final boolean[] cubic = {false};
            long startedAt = System.nanoTime();
            // The cursor: which chunk, and how far through it; minY - 1 is the sky pass before the first layer.
            final int[] cursor = {0, box.minY - 1};
            while (cursor[0] < pending.size()) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    cubic[0] = WorldHeight.isCubic(world);
                    long started = System.nanoTime();
                    while (cursor[0] < pending.size() && System.nanoTime() - started < SLICE_NANOS) {
                        long key = pending.get(cursor[0]);
                        Chunk chunk = world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key));
                        if (chunk == null) {
                            cursor[0]++;
                            cursor[1] = box.minY - 1;
                            continue;
                        }
                        if (cursor[1] < box.minY) {
                            // Cubic Chunks keeps its own heights and sky light, in its cubes (#248): the
                            // vanilla column pass would only write the chunk's unused sections.
                            if (!cubic[0]) {
                                relightSky(chunk, box, totals);
                            }
                        }
                        else {
                            relightLayer(world, chunk, box, cursor[1], totals);
                        }
                        if (++cursor[1] > box.maxY) {
                            chunk.markDirty();
                            // A cubic world's client keeps its blocks in cubes, sent by Cubic Chunks' own
                            // packets: vanilla's chunk packet puts a blank column in place of them (#261).
                            if (!cubic[0]) {
                                resend(world, chunk);
                                totals[2]++;
                            }
                            cursor[0]++;
                            cursor[1] = box.minY - 1;
                        }
                    }
                    return null;
                });
                if (pending.size() > 4) {
                    context.reportProgress(cursor[0], pending.size(), "Relit " + cursor[0] + " of " + pending.size()
                        + " chunks");
                }
            }
            JsonObject json = new JsonObject();
            json.addProperty("dimension", dimension);
            json.addProperty("cells", totals[0]);
            json.addProperty("lightChanged", totals[1]);
            json.addProperty("chunksResent", totals[2]);
            if (cubic[0]) {
                json.addProperty("cubic", "This is a Cubic Chunks world, which keeps its own sky light and heights: "
                    + "only the box's cells were relit, no open sky was raised, and no chunk was resent.");
            }
            else {
                json.addProperty("openSkyRaised", totals[5]);
            }
            if (totals[4] > 0) {
                json.addProperty("heightsCorrected", totals[4]);
            }
            if (totals[3] > 0) {
                json.addProperty("skippedUnloadedNeighbours", totals[3]);
                json.addProperty("note", totals[3] + " cells were not relit because chunks within 16 blocks of them "
                    + "are not loaded. Pass load: true, or hold the area with server_keep_loaded, and run it again.");
            }
            json.addProperty("millis", (System.nanoTime() - startedAt) / 1_000_000L);
            json.add("chunks", ServerChunkTools.describeChunks(context, dimension, chunks, outcome, false));
            return ToolResult.structured(json);
        });
    }

    /**
     * Game thread: before any layer of a chunk, corrects the height of the box's columns in it and
     * sets every cell of those columns that sees the sky to 15, from the ground to the top of the
     * world, above the box as well as in it. Vanilla's relight trusts both, and spreads darkness
     * from a cell that wrongly reads 0 (#82); after this, no open-sky cell can come out dark. Never for
     * a cubic world, whose light is in its cubes.
     */
    private static void relightSky(Chunk chunk, Box box, long[] totals) {
        int baseX = chunk.x << 4;
        int baseZ = chunk.z << 4;
        int fromX = Math.max(box.minX, baseX) - baseX;
        int toX = Math.min(box.maxX, baseX + 15) - baseX;
        int fromZ = Math.max(box.minZ, baseZ) - baseZ;
        int toZ = Math.min(box.maxZ, baseZ + 15) - baseZ;
        totals[4] += SkyLight.heights(chunk, fromX, toX, fromZ, toZ);
        com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.of(chunk.getWorld());
        totals[5] += SkyLight.openSky(chunk, fromX, toX, fromZ, toZ, height.min, height.max);
    }

    /** Game thread: relights one y layer of one chunk's share of the box. */
    private static void relightLayer(WorldServer world, Chunk chunk, Box box, int y, long[] totals) {
        int baseX = chunk.x << 4;
        int baseZ = chunk.z << 4;
        int fromX = Math.max(box.minX, baseX);
        int toX = Math.min(box.maxX, baseX + 15);
        int fromZ = Math.max(box.minZ, baseZ);
        int toZ = Math.min(box.maxZ, baseZ + 15);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int z = fromZ; z <= toZ; z++) {
            for (int x = fromX; x <= toX; x++) {
                pos.setPos(x, y, z);
                if (!world.isAreaLoaded(pos, 16, false)) {
                    totals[3]++;
                    continue;
                }
                int before = world.getLightFromNeighbors(pos);
                world.checkLight(pos.toImmutable());
                totals[0]++;
                if (world.getLightFromNeighbors(pos) != before) {
                    totals[1]++;
                }
            }
        }
    }

    /** Sends a chunk to the players who have it, light included, as a fresh chunk does. */
    private static void resend(WorldServer world, Chunk chunk) {
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(chunk.x, chunk.z);
        if (entry != null && entry.isSentToPlayers()) {
            entry.sendPacket(new SPacketChunkData(chunk, 65535));
            ChunkResend.resendEntitiesLater(world, chunk);
        }
    }
}
