package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.BiomeChunks;
import com.micatechnologies.minecraft.mcmcp.regions.BiomeSurvey;
import com.micatechnologies.minecraft.mcmcp.regions.NbtBiomes;
import com.micatechnologies.minecraft.mcmcp.regions.RegionReader;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.structure.MapGenVillage;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;

/**
 * Which biomes cover an area (#175), without loading a chunk.
 *
 * <h2>Where each chunk's biomes come from</h2>
 *
 * The freshest copy there is, each chunk's array read once whatever the step (#241): a loaded chunk's
 * own array; a chunk unloaded but still waiting to be written, from the copy the chunk saver holds in
 * memory (reading the disk then gave the biome from before a change, for up to a minute); a generated
 * chunk's array as saved in its region file; or, for a column not generated yet, the world's biome
 * provider, flagged {@code predicted}. Nothing is loaded, generated or written.
 *
 * <h2>Threads and fairness</h2>
 *
 * The memory lookups and the predictions run on the server thread in time slices. Saved chunks are
 * read off the server thread through {@link RegionReader}'s own read-only handles, never vanilla's
 * region cache (whose overflow closes the file the save thread is writing), and only the biome array is
 * decoded ({@link NbtBiomes}). A call works for at most {@code budgetMs} and then returns what it has
 * with a {@code cursor}: a companion worker is shared by every player, and one six-hundred-chunk read
 * held it for a minute and a half.
 *
 * <p>The provider is not thread-safe (its gen layers share a cache), so predictions run on the server
 * thread.
 */
public final class ServerBiomeTools {

    /** Server-thread time one task may take. */
    private static final long SLICE_NANOS = 10_000_000L;

    /** Chunks read in one round of memory, disk and prediction before the budget is checked. */
    private static final int SLICE_CHUNKS = 256;

    private static final int DEFAULT_BUDGET_MS = 10_000;
    private static final int MAX_BUDGET_MS = 60_000;

    private ServerBiomeTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_get_biomes")
            .title("Survey biomes over an area")
            .description("Which biomes cover a box of columns, sampled every 'step' blocks, without loading or "
                + "generating anything. Each chunk's biomes are read once, from the freshest copy: a loaded chunk, "
                + "an unloaded chunk still waiting to be saved ('unsaved'), its saved data, or, where nothing is "
                + "generated yet, the world's biome provider ('predicted'). 'summary' (default): each biome with "
                + "its count and share. 'grid': a palette and a flat index array, rows along X from the lowest Z, "
                + "plus one source letter per sample (L loaded, U unsaved, S saved, P predicted). 'chunks': per "
                + "chunk, its dominant biome over its columns in the box and whether it is mixed; the cheap way to "
                + "check a large painted box. A call works for at most budgetMs: if the box is not done it returns "
                + "whole rows of chunks so far with complete false and a cursor; call again with the same box and "
                + "that cursor for the next rows (counts are per page). 'reads' says how many chunks came from "
                + "memory and from disk, and 'ms' how long each took. 'match' (biome ids) or villageBiomes: true "
                + "adds the share that is one of those. Read-only.")
            .schema(JsonSchema.object()
                .integer("x", "X of one corner.")
                .integer("z", "Z of one corner.")
                .integer("toX", "X of the opposite corner. Default x.")
                .integer("toZ", "Z of the opposite corner. Default z.")
                .integer("step", "Blocks between samples. Default: what keeps the box near "
                    + BiomeSurvey.DEFAULT_SAMPLES + " samples. Not used by 'chunks'.", 1, 4096)
                .integer("dimension", "Dimension id. Default 0.")
                .enumeration("format", "'summary' (default), 'grid' or 'chunks' (at most " + BiomeSurvey.MAX_CHUNKS
                    + " chunks a call).", "summary", "grid", "chunks")
                .bool("predict", "Ask the biome provider for columns not generated yet. Default true; false "
                    + "leaves them unknown.")
                .array("match", "Biome ids to report the share of, such as [\"minecraft:plains\"]. Not with 'chunks'.",
                    Json.obj("type", "string"))
                .bool("villageBiomes", "Report the share in the biomes a village may start in, as this game "
                    + "has them (vanilla's list plus any a mod added). Not with 'chunks'.")
                .integer("budgetMs", "Most time this call works before it returns a page. Default "
                    + DEFAULT_BUDGET_MS + ".", 1000, MAX_BUDGET_MS)
                .string("cursor", "The cursor a previous page of this same box returned.")
                .required("x", "z")
                .build())
            .serverOnly()
            .readOnly()
            .handler(ServerBiomeTools::survey)
            .build());
    }

    private static ToolResult survey(final ToolContext context) throws Exception {
        final long started = System.nanoTime();
        final int x1 = context.requireInt("x");
        final int z1 = context.requireInt("z");
        final int x2 = context.getInt("toX", x1);
        final int z2 = context.getInt("toZ", z1);
        final int minX = Math.min(x1, x2);
        final int maxX = Math.max(x1, x2);
        final int minZ = Math.min(z1, z2);
        final int maxZ = Math.max(z1, z2);
        long width = (long) maxX - minX + 1;
        long depth = (long) maxZ - minZ + 1;
        final String format = context.getString("format", "summary");
        final boolean chunksFormat = "chunks".equals(format);
        final boolean grid = "grid".equals(format);
        final boolean predict = context.getBoolean("predict", true);
        final int dimension = context.getInt("dimension", 0);
        final List<String> match = Json.getStringList(context.getArguments(), "match");
        final boolean villages = context.getBoolean("villageBiomes", false);
        final long budgetNanos = context.getBoundedInt("budgetMs", DEFAULT_BUDGET_MS, 1000, MAX_BUDGET_MS) * 1_000_000L;
        final long deadline = started + budgetNanos;

        if (chunksFormat && (!match.isEmpty() || villages)) {
            return ToolResult.error("'match' and villageBiomes count samples, so they work with 'summary' and "
                + "'grid', not 'chunks'. Nothing was read.");
        }

        Integer cursor = null;
        if (context.has("cursor")) {
            try {
                cursor = Integer.parseInt(context.getString("cursor", "0").trim());
            }
            catch (NumberFormatException e) {
                return ToolResult.error("'cursor' is the value a previous page returned, a whole number.");
            }
        }

        final Reading reading = new Reading(context, dimension);
        JsonObject json = new JsonObject();
        JsonArray box = new JsonArray();
        box.add(minX);
        box.add(minZ);
        box.add(maxX);
        box.add(maxZ);
        json.add("box", box);
        boolean complete;
        int nextCursor;
        Set<Integer> ids;
        BiomeSurvey pageSurvey = null;
        BiomeChunks pageChunks = null;
        try (RegionReaderHolder holder = new RegionReaderHolder()) {
            reading.holder = holder;
            if (chunksFormat) {
                final int cx0 = minX >> 4;
                final int cz0 = minZ >> 4;
                final int chunksX = (maxX >> 4) - cx0 + 1;
                final int rows = (maxZ >> 4) - cz0 + 1;
                long count = (long) chunksX * rows;
                if (count > BiomeSurvey.MAX_CHUNKS) {
                    return ToolResult.error("That box covers " + count + " chunks; 'chunks' reads at most "
                        + BiomeSurvey.MAX_CHUNKS + " a call. Split it. Nothing was read.");
                }
                int first = cursor == null ? 0 : cursor;
                if (first < 0 || first >= rows) {
                    return ToolResult.error("That cursor is not from a page of this box. Start again without one.");
                }
                final BiomeChunks all = new BiomeChunks(cx0, cz0 + first, chunksX, rows - first);
                int row = first;
                while (row < rows) {
                    int sliceEnd = row;
                    final List<Long> keys = new ArrayList<>();
                    while (sliceEnd < rows && (sliceEnd == row || keys.size() + chunksX <= SLICE_CHUNKS)) {
                        for (int cx = cx0; cx < cx0 + chunksX; cx++) {
                            keys.add(chunkKey(cx, cz0 + sliceEnd));
                        }
                        sliceEnd++;
                    }
                    reading.read(keys, (key, array, source) -> {
                        int cx = chunkX(key);
                        int cz = chunkZ(key);
                        all.set(all.index(cx, cz), inBox(array, cx, cz, minX, maxX, minZ, maxZ), source);
                    });
                    if (predict) {
                        predictChunks(context, reading, dimension, all, keys, minX, maxX, minZ, maxZ);
                    }
                    row = sliceEnd;
                    context.reportProgress(row - first, rows - first, "read " + (row - first) + " of " + (rows - first)
                        + " row(s) of chunks");
                    if (System.nanoTime() > deadline) {
                        break;
                    }
                }
                complete = row >= rows;
                nextCursor = row;
                pageChunks = all.firstRows(row - first);
                ids = pageChunks.distinctIds();
                if (cursor != null || !complete) {
                    JsonArray rowsJson = new JsonArray();
                    rowsJson.add(cz0 + first);
                    rowsJson.add(cz0 + row - 1);
                    json.add("chunkRows", rowsJson);
                }
            }
            else {
                final int step = context.has("step") ? context.getBoundedInt("step", 1, 1, 4096)
                    : BiomeSurvey.defaultStep(width, depth);
                long samples = ((width - 1) / step + 1) * ((depth - 1) / step + 1);
                int cap = grid ? BiomeSurvey.MAX_GRID_SAMPLES : BiomeSurvey.MAX_SAMPLES;
                if (samples > cap) {
                    int needed = (int) Math.ceil(Math.sqrt((double) width * depth / cap));
                    return ToolResult.error("That is " + samples + " samples at step " + step + "; a " + format
                        + " reads at most " + cap + ". Use step " + needed + " or more"
                        + (grid ? ", format 'summary', or format 'chunks'" : ", or format 'chunks'")
                        + ". Nothing was read.");
                }
                json.addProperty("step", step);
                final int[] xs = BiomeSurvey.axis(minX, maxX, step);
                final int[] zs = BiomeSurvey.axis(minZ, maxZ, step);
                int first = cursor == null ? 0 : cursor;
                if (!BiomeSurvey.isGroupStart(zs, first)) {
                    return ToolResult.error("That cursor is not from a page of this box. Start again without one.");
                }
                final BiomeSurvey all = new BiomeSurvey(xs, java.util.Arrays.copyOfRange(zs, first, zs.length));
                // Distinct chunk columns along X, in order.
                final List<Integer> chunkXs = new ArrayList<>(new LinkedHashSet<>(chunkColumns(xs)));
                int row = first;
                while (row < zs.length) {
                    int sliceEnd = row;
                    final List<Long> keys = new ArrayList<>();
                    final Map<Long, List<Integer>> byChunk = new HashMap<>();
                    while (sliceEnd < zs.length && (sliceEnd == row || keys.size() + chunkXs.size() <= SLICE_CHUNKS)) {
                        int groupEnd = BiomeSurvey.groupEnd(zs, sliceEnd);
                        int cz = zs[sliceEnd] >> 4;
                        for (int cx : chunkXs) {
                            keys.add(chunkKey(cx, cz));
                        }
                        for (int j = sliceEnd; j < groupEnd; j++) {
                            for (int i = 0; i < xs.length; i++) {
                                int index = all.index(i, j - first);
                                byChunk.computeIfAbsent(chunkKey(xs[i] >> 4, cz), k -> new ArrayList<>()).add(index);
                            }
                        }
                        sliceEnd = groupEnd;
                    }
                    reading.read(keys, (key, array, source) -> {
                        List<Integer> indexes = byChunk.get(key);
                        if (indexes == null) {
                            return;
                        }
                        for (int index : indexes) {
                            int id = array[((all.z(index) & 15) << 4) | (all.x(index) & 15)];
                            if (id >= 0) {
                                all.set(index, id, source);
                            }
                        }
                    });
                    if (predict) {
                        predictSamples(context, reading, dimension, all, (row - first) * xs.length,
                            (sliceEnd - first) * xs.length);
                    }
                    row = sliceEnd;
                    context.reportProgress(row - first, zs.length - first, "read " + (row - first) + " of "
                        + (zs.length - first) + " sample row(s)");
                    if (System.nanoTime() > deadline) {
                        break;
                    }
                }
                complete = row >= zs.length;
                nextCursor = row;
                pageSurvey = all.rows(0, row - first);
                ids = pageSurvey.distinctIds();
                json.addProperty("samples", pageSurvey.size());
                if (cursor != null || !complete) {
                    JsonArray rowsJson = new JsonArray();
                    rowsJson.add(zs[first]);
                    rowsJson.add(zs[row - 1]);
                    json.add("rows", rowsJson);
                }
            }
        }

        final Set<Integer> distinct = ids;
        final List<String> unknownMatch = new ArrayList<>();
        final List<Integer> matchIds = new ArrayList<>();
        final List<Integer> villageIds = new ArrayList<>();
        Map<Integer, String> names = context.onGameThread(() -> {
            Map<Integer, String> found = new HashMap<>();
            for (int id : distinct) {
                found.put(id, nameOf(Biome.getBiome(id)));
            }
            for (String wanted : match) {
                Biome biome = Biome.REGISTRY.getObject(new ResourceLocation(wanted.trim()));
                if (biome == null) {
                    unknownMatch.add(wanted);
                }
                else {
                    matchIds.add(Biome.getIdForBiome(biome));
                }
            }
            if (villages) {
                for (Biome biome : MapGenVillage.VILLAGE_SPAWN_BIOMES) {
                    villageIds.add(Biome.getIdForBiome(biome));
                    found.putIfAbsent(Biome.getIdForBiome(biome), nameOf(biome));
                }
            }
            return found;
        });
        if (!unknownMatch.isEmpty()) {
            return ToolResult.error("No biome is registered as " + unknownMatch + ". Biome ids look like "
                + "minecraft:plains or biomesoplenty:grassland.");
        }

        if (pageChunks != null) {
            json.add("sources", pageChunks.sources());
            json.add("chunks", pageChunks.toJson(names));
        }
        else {
            json.add("sources", pageSurvey.sources());
            if (grid) {
                json.add("grid", pageSurvey.grid(names));
            }
            else {
                json.add("biomes", pageSurvey.tally(names));
            }
            if (!matchIds.isEmpty()) {
                json.add("match", pageSurvey.matching(matchIds));
            }
            if (villages) {
                JsonObject village = pageSurvey.matching(villageIds);
                JsonArray list = new JsonArray();
                for (int id : villageIds) {
                    list.add(names.get(id));
                }
                village.add("biomes", list);
                json.add("villageBiomes", village);
            }
        }
        json.add("reads", reading.reads());
        json.add("ms", reading.timings(started));
        json.addProperty("complete", complete);
        if (!complete) {
            json.addProperty("cursor", String.valueOf(nextCursor));
            json.addProperty("note", "Not the whole box: this page is the rows named, within budgetMs. Call again "
                + "with the same box and this cursor for the rest; counts are this page's own.");
        }
        return ToolResult.structured(json);
    }

    /** Chunk X of each sample column. */
    private static List<Integer> chunkColumns(int[] xs) {
        List<Integer> columns = new ArrayList<>(xs.length);
        for (int x : xs) {
            columns.add(x >> 4);
        }
        return columns;
    }

    /** A chunk's dominant biome over its columns inside the box. */
    private static BiomeChunks.Dominant inBox(int[] array, int cx, int cz, int minX, int maxX, int minZ, int maxZ) {
        int baseX = cx << 4;
        int baseZ = cz << 4;
        return BiomeChunks.dominant(array, Math.max(minX, baseX) - baseX, Math.min(maxX, baseX + 15) - baseX,
            Math.max(minZ, baseZ) - baseZ, Math.min(maxZ, baseZ + 15) - baseZ);
    }

    /** Predicts the samples {@code from..to} still unknown, on the server thread in slices. */
    private static void predictSamples(ToolContext context, Reading reading, int dimension, BiomeSurvey survey,
                                       int from, int to) throws Exception {
        final List<Integer> missing = new ArrayList<>();
        for (int index = from; index < to; index++) {
            if (!survey.known(index)) {
                missing.add(index);
            }
        }
        int at = 0;
        long began = System.nanoTime();
        while (at < missing.size()) {
            final int start = at;
            at = context.onGameThread(() -> {
                BiomeProvider provider = ServerWorldTools.requireWorld(dimension).getBiomeProvider();
                long sliceStart = System.nanoTime();
                int i = start;
                while (i < missing.size() && (i == start || System.nanoTime() - sliceStart < SLICE_NANOS)) {
                    int index = missing.get(i);
                    Biome biome = provider.getBiome(new BlockPos(survey.x(index), 64, survey.z(index)));
                    if (biome != null) {
                        survey.set(index, Biome.getIdForBiome(biome), BiomeSurvey.PREDICTED);
                    }
                    i++;
                }
                return i;
            });
        }
        reading.predictNanos += System.nanoTime() - began;
    }

    /** Predicts the chunks of {@code keys} still unknown, a whole chunk at a time. */
    private static void predictChunks(ToolContext context, Reading reading, int dimension, BiomeChunks chunks,
                                      List<Long> keys, int minX, int maxX, int minZ, int maxZ) throws Exception {
        final List<Long> missing = new ArrayList<>();
        for (long key : keys) {
            if (!chunks.known(chunks.index(chunkX(key), chunkZ(key)))) {
                missing.add(key);
            }
        }
        int at = 0;
        long began = System.nanoTime();
        while (at < missing.size()) {
            final int start = at;
            at = context.onGameThread(() -> {
                BiomeProvider provider = ServerWorldTools.requireWorld(dimension).getBiomeProvider();
                long sliceStart = System.nanoTime();
                int i = start;
                while (i < missing.size() && (i == start || System.nanoTime() - sliceStart < SLICE_NANOS)) {
                    long key = missing.get(i);
                    int cx = chunkX(key);
                    int cz = chunkZ(key);
                    Biome[] biomes = provider.getBiomes(null, cx << 4, cz << 4, 16, 16, false);
                    int[] array = new int[256];
                    for (int c = 0; c < 256; c++) {
                        Biome biome = c < biomes.length ? biomes[c] : null;
                        array[c] = biome == null ? -1 : Biome.getIdForBiome(biome);
                    }
                    chunks.set(chunks.index(cx, cz), inBox(array, cx, cz, minX, maxX, minZ, maxZ),
                        BiomeSurvey.PREDICTED);
                    i++;
                }
                return i;
            });
        }
        reading.predictNanos += System.nanoTime() - began;
    }

    /** Receives one chunk's biome array and where it came from. */
    private interface ChunkSink {
        void accept(long key, int[] biomes, char source);
    }

    /** Opens the region reader once the folder is known, and closes it at the end of the call. */
    private static final class RegionReaderHolder implements AutoCloseable {
        @Nullable
        RegionReader reader;

        @Override
        public void close() {
            if (reader != null) {
                reader.close();
            }
        }
    }

    /** One call's reading: the chunk lookups, their counts and their times. */
    private static final class Reading {
        private final ToolContext context;
        private final int dimension;
        RegionReaderHolder holder;
        volatile File regionDirectory;
        int loaded;
        int unsaved;
        int saved;
        int notSaved;
        int unreadable;
        int possiblyStale;
        boolean pendingUnseen;
        long memoryNanos;
        long diskNanos;
        long predictNanos;

        Reading(ToolContext context, int dimension) {
            this.context = context;
            this.dimension = dimension;
        }

        /** Reads each of {@code keys} once: memory on the server thread, then disk off it. */
        void read(final List<Long> keys, final ChunkSink sink) throws Exception {
            final List<Long> disk = new ArrayList<>();
            final Set<Long> writing = new HashSet<>();
            long began = System.nanoTime();
            int at = 0;
            while (at < keys.size()) {
                final int start = at;
                at = context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    if (regionDirectory == null) {
                        regionDirectory = new File(world.getChunkSaveLocation(), "region");
                    }
                    ChunkProviderServer provider = world.getChunkProvider();
                    Map<ChunkPos, NBTTagCompound> pending = pendingOf(provider);
                    Set<ChunkPos> beingSaved = beingSavedOf(provider);
                    if (pending == null) {
                        pendingUnseen = true;
                    }
                    long sliceStart = System.nanoTime();
                    int i = start;
                    while (i < keys.size() && (i == start || System.nanoTime() - sliceStart < SLICE_NANOS)) {
                        long key = keys.get(i);
                        int x = chunkX(key);
                        int z = chunkZ(key);
                        i++;
                        Chunk chunk = provider.getLoadedChunk(x, z);
                        if (chunk != null) {
                            sink.accept(key, loadedBiomes(chunk), BiomeSurvey.LOADED);
                            loaded++;
                            continue;
                        }
                        ChunkPos pos = new ChunkPos(x, z);
                        NBTTagCompound waiting = pending == null ? null : pending.get(pos);
                        int[] ids = waiting == null ? null : nbtBiomes(waiting.getCompoundTag("Level"));
                        if (ids != null && ids.length == 256) {
                            sink.accept(key, ids, BiomeSurvey.UNSAVED);
                            unsaved++;
                            continue;
                        }
                        disk.add(key);
                        if (beingSaved != null && beingSaved.contains(pos)) {
                            writing.add(key);
                        }
                    }
                    return i;
                });
            }
            memoryNanos += System.nanoTime() - began;

            if (disk.isEmpty() || regionDirectory == null) {
                return;
            }
            began = System.nanoTime();
            if (holder.reader == null) {
                holder.reader = new RegionReader(regionDirectory);
            }
            for (long key : disk) {
                context.getCancellation().throwIfCancelled();
                int x = chunkX(key);
                int z = chunkZ(key);
                try {
                    byte[] nbt = holder.reader.chunk(x, z);
                    if (nbt == null) {
                        notSaved++;
                        continue;
                    }
                    NbtBiomes.Found found = NbtBiomes.read(nbt);
                    if (found.hasPosition && (found.x != x || found.z != z)) {
                        unreadable++;
                        continue;
                    }
                    if (found.biomes == null || found.biomes.length != 256) {
                        notSaved++;
                        continue;
                    }
                    sink.accept(key, found.biomes, BiomeSurvey.SAVED);
                    saved++;
                    if (writing.contains(key)) {
                        possiblyStale++;
                    }
                }
                catch (IOException | RuntimeException e) {
                    unreadable++;
                }
            }
            diskNanos += System.nanoTime() - began;
        }

        JsonObject reads() {
            JsonObject json = new JsonObject();
            json.addProperty("memory", loaded + unsaved);
            json.addProperty("disk", saved);
            if (notSaved > 0) {
                json.addProperty("notSaved", notSaved);
            }
            if (unreadable > 0) {
                json.addProperty("unreadable", unreadable);
            }
            if (possiblyStale > 0) {
                // Being written as it was read: the disk copy may be the one from before.
                json.addProperty("possiblyStale", possiblyStale);
            }
            if (pendingUnseen) {
                json.addProperty("unsavedUnchecked", true);
            }
            return json;
        }

        JsonObject timings(long started) {
            JsonObject json = new JsonObject();
            json.addProperty("memory", memoryNanos / 1_000_000L);
            json.addProperty("disk", diskNanos / 1_000_000L);
            json.addProperty("predict", predictNanos / 1_000_000L);
            json.addProperty("total", (System.nanoTime() - started) / 1_000_000L);
            return json;
        }
    }

    // ------------------------------------------------------------------
    // The chunk saver's queue
    // ------------------------------------------------------------------

    private static volatile Field chunksToSave;
    private static volatile Field chunksBeingSaved;
    private static volatile boolean saverFieldsMissing;

    /**
     * The chunks the saver holds in memory, waiting to be written, or null when this game's saver is
     * not vanilla's. A concurrent map that the save thread only removes from; read on the server thread.
     */
    @Nullable
    @SuppressWarnings("unchecked")
    private static Map<ChunkPos, NBTTagCompound> pendingOf(ChunkProviderServer provider) {
        if (!(provider.chunkLoader instanceof AnvilChunkLoader) || !findSaverFields()) {
            return null;
        }
        try {
            Object value = chunksToSave.get(provider.chunkLoader);
            return value instanceof Map ? (Map<ChunkPos, NBTTagCompound>) value : null;
        }
        catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    /** The chunks the save thread is writing right now, or null. */
    @Nullable
    @SuppressWarnings("unchecked")
    private static Set<ChunkPos> beingSavedOf(ChunkProviderServer provider) {
        if (!(provider.chunkLoader instanceof AnvilChunkLoader) || !findSaverFields()) {
            return null;
        }
        try {
            Object value = chunksBeingSaved.get(provider.chunkLoader);
            return value instanceof Set ? (Set<ChunkPos>) value : null;
        }
        catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    private static boolean findSaverFields() {
        if (chunksToSave != null && chunksBeingSaved != null) {
            return true;
        }
        if (saverFieldsMissing) {
            return false;
        }
        try {
            // SRG names: a released jar has nothing else at run time.
            chunksToSave = ObfuscationReflectionHelper.findField(AnvilChunkLoader.class, "field_75828_a");
            chunksBeingSaved = ObfuscationReflectionHelper.findField(AnvilChunkLoader.class, "field_193415_c");
            return true;
        }
        catch (RuntimeException e) {
            saverFieldsMissing = true;
            Mcmcp.LOGGER.debug("MCMCP cannot see the chunk saver's queue; biome reads use the disk alone", e);
            return false;
        }
    }

    /** A chunk NBT's {@code Level} biome ids, -1 unset, or null when it has none. */
    @Nullable
    private static int[] nbtBiomes(NBTTagCompound level) {
        if (level.hasKey("Biomes", 11)) {
            return level.getIntArray("Biomes");
        }
        if (!level.hasKey("Biomes", 7)) {
            return null;
        }
        byte[] bytes = level.getByteArray("Biomes");
        int[] ids = new int[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            int id = bytes[i] & 255;
            ids[i] = id == 255 ? -1 : id;
        }
        return ids;
    }

    /**
     * A loaded chunk's biome ids, z-major, with -1 for a column not decided yet. Never asks the
     * provider and never writes: {@code Chunk.getBiome} does both for an unset column.
     *
     * <p>An id extender (JEID, RoughlyEnoughIDs, in every Alto pack) keeps the real ids in an int
     * array of its own and hands out a byte array filled with its error biome (#205), so every loaded
     * chunk read as {@code jeid:error_biome}. Its array is reached by the plain name its mixin adds,
     * which is not remapped, so this needs no compile-time dependency.
     */
    static int[] loadedBiomes(Chunk chunk) {
        int[] extended = extendedBiomes(chunk);
        if (extended != null && extended.length == 256) {
            return extended.clone();
        }
        byte[] bytes = chunk.getBiomeArray();
        int[] ids = new int[256];
        for (int i = 0; i < 256; i++) {
            int id = i < bytes.length ? bytes[i] & 255 : 255;
            ids[i] = id == 255 ? -1 : id;
        }
        return ids;
    }

    /** An id extender's {@code getIntBiomeArray()}, if this chunk has one. */
    @Nullable
    private static int[] extendedBiomes(Chunk chunk) {
        java.lang.reflect.Method method = intBiomeArray;
        if (method == null) {
            if (intBiomeArrayMissing) {
                return null;
            }
            try {
                method = chunk.getClass().getMethod("getIntBiomeArray");
                intBiomeArray = method;
            }
            catch (NoSuchMethodException e) {
                intBiomeArrayMissing = true;
                return null;
            }
        }
        try {
            Object value = method.invoke(chunk);
            return value instanceof int[] ? (int[]) value : null;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static volatile java.lang.reflect.Method intBiomeArray;
    private static volatile boolean intBiomeArrayMissing;

    private static String nameOf(Biome biome) {
        if (biome == null) {
            return "?";
        }
        ResourceLocation id = biome.getRegistryName();
        return id == null ? "?" : id.toString();
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    private static int chunkX(long key) {
        return (int) (key >> 32);
    }

    private static int chunkZ(long key) {
        return (int) key;
    }
}
