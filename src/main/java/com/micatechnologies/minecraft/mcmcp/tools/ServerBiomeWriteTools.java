package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.BiomeWrite;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import javax.annotation.Nullable;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityTracker;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;

/**
 * {@code server_set_biomes} (#258): writes the biome of columns, a box, a list or a grid of them, and
 * the biome branch of {@code server_undo restore}.
 *
 * <h2>Where a column's biome is kept</h2>
 *
 * A loaded chunk's own array, and nowhere else: a chunk that is not loaded is not written (with
 * {@code load: true} it is held loaded through the governor first, and one never generated is never
 * loaded). Vanilla keeps a byte per column, 0 to 254, with 255 for a column not decided yet. An id
 * extender (JEID, RoughlyEnoughIDs) keeps an int per column and hands out a byte array of its error
 * biome (#205), so where the chunk has {@code getIntBiomeArray()} that is what is written, and each
 * column is read back after: a column that did not keep its new id is reported as failed rather than
 * counted as changed. {@code Chunk.getBiome} is never called: for an undecided column it asks the
 * provider and writes the answer.
 *
 * <p>Cubic Chunks keeps biomes per cube, not per column, so a cubic world is refused rather than
 * written where the world does not read.
 *
 * <h2>What players see</h2>
 *
 * A client has a chunk's biomes only from a whole-chunk packet, so each changed chunk is sent again
 * to the players who have it, as {@code server_relight} does. The client replaces its chunk with the
 * new one, and the entities standing in it are left out of the new chunk's lists, where the renderer
 * looks for them: each such entity is untracked and tracked again, which sends it afresh.
 */
public final class ServerBiomeWriteTools {

    /** Most columns one call writes: 512 x 512, or limits.maxWriteCells if that is smaller. */
    static final int MAX_COLUMNS = 262_144;

    /** Most chunks one call's columns may lie in: what is held, and resent, is per chunk. */
    static final int MAX_CHUNKS = 4_096;

    /** Chunks one server-thread task resends. */
    private static final int RESEND_SLICE = 64;

    /** The record's names, of their own so a block restore finds no blocks in it. */
    private static final String COLUMNS = "columns";
    private static final String BEFORE = "biomesBefore";
    private static final String AFTER = "biomesAfter";

    private ServerBiomeWriteTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_set_biomes")
            .title("Set the biome of columns")
            .description("Write the biome of block columns, which sets grass and foliage colour, rain or snow, "
                + "and what spawns. Name the columns one way: 'biome' fills the box x, z to toX, toZ; 'palette' "
                + "and 'cells' list columns from x, z; or 'grid' is a server_get_biomes format 'grid' read at step "
                + "1 (palette, width, indexes; -1 leaves a column alone), placed with its lowest corner at x, z, so "
                + "a read can be edited and written back. 'expect' (or per column, expectPalette or expectGrid) "
                + "writes a column only if its biome is still that; the others are conflicts, skipped or, with "
                + "onConflict 'abort', nothing is written. Only loaded chunks are written (load: true holds them "
                + "first; never generates). dryRun counts old -> new biome without writing. Changed chunks are sent "
                + "again to players who have them (refresh, default true). Leaves an undo point that server_undo "
                + "restore puts back. At most " + MAX_COLUMNS + " columns and " + MAX_CHUNKS + " chunks a call. "
                + "Disabled unless permissions.allowWorldEdits is on. Refused in a Cubic Chunks world.")
            .schema(ServerChunkTools.loadArgument(JsonSchema.object()
                .integer("x", "X of the box's corner, or of the origin cells and grid count from.")
                .integer("z", "Z of the box's corner, or of the origin.")
                .integer("toX", "Box: X of the opposite corner. Default x.")
                .integer("toZ", "Box: Z of the opposite corner. Default z.")
                .string("biome", "Box: the biome to write, e.g. 'minecraft:ice_flats'.")
                .array("palette", "cells: the biome ids cells refer to by index.", Json.obj("type", "string"))
                .array("cells", "Flat numbers, three per column: dx, dz (from x, z) and palette index; four with "
                    + "expectPalette, the fourth its index there or -1 for none.", Json.obj("type", "integer"))
                .object("grid", "A dense grid, as server_get_biomes format 'grid' returns it at step 1: rows along X "
                    + "from the lowest Z.", gridSchema())
                .object("expectGrid", "grid: per column, the biome it must hold now, same width and size as grid "
                    + "(a read of the same box fits). -1 for none.", gridSchema())
                .string("expect", "Write a column only if its biome is now this id.")
                .array("expectPalette", "cells: per-column expectations, referred to by the cells' fourth number.",
                    Json.obj("type", "string"))
                .enumeration("onConflict", "'skip' (default) writes the rest; 'abort' writes nothing if any column "
                    + "conflicts.", "skip", "abort")
                .bool("dryRun", "Count what would change, old -> new biome, and the conflicts, without writing.")
                .bool("refresh", "Send each changed chunk again to the players who have it, so the change shows "
                    + "without a relog. Default true.")
                .integer("dimension", "Dimension id. Default 0.")
                .bool(ServerUndoTools.SKIP_ARGUMENT, ServerUndoTools.SKIP_DESCRIPTION))
                .required("x", "z")
                .build())
            .serverOnly()
            .destructive()
            .handler(ServerBiomeWriteTools::write)
            .build());
    }

    private static JsonSchema gridSchema() {
        return JsonSchema.object()
            .integer("width", "Columns along X in a row.", 1, 4096)
            .integer("depth", "Rows. Optional: the indexes say it.")
            .array("palette", "Biome ids the indexes refer to.", Json.obj("type", "string"))
            .array("indexes", "Palette index per column; -1 leaves the column alone ('indices' is read too).",
                Json.obj("type", "integer"));
    }

    /** Most columns a call may write now. */
    private static int maxColumns() {
        return Math.min(MAX_COLUMNS, McmcpConfig.getMaxWriteCells());
    }

    // ------------------------------------------------------------------
    // server_set_biomes
    // ------------------------------------------------------------------

    private static ToolResult write(final ToolContext context) throws Exception {
        String denied = context.refusal(Capability.WORLD_EDITS, McmcpConfig.isAllowWorldEdits(),
            "Writing biomes changes the world, which is disabled by permissions.allowWorldEdits in the MCMCP "
                + "config. Ask the server operator to enable it.");
        if (denied != null) {
            return ToolResult.error(denied);
        }
        final int dimension = context.getInt("dimension", 0);
        final boolean dryRun = context.getBoolean("dryRun", false);
        final boolean refresh = context.getBoolean("refresh", true);
        final boolean abort = "abort".equals(context.getString("onConflict", "skip"));
        final JsonObject arguments = context.getArguments();
        final int x = context.requireInt("x");
        final int z = context.requireInt("z");
        final int max = maxColumns();

        int ways = (context.has("biome") ? 1 : 0) + (context.has("cells") ? 1 : 0) + (context.has("grid") ? 1 : 0);
        if (ways == 0) {
            return ToolResult.error("Name the columns: 'biome' for the box x, z to toX, toZ; 'palette' and 'cells'; "
                + "or 'grid'. Nothing was written.");
        }
        if (ways > 1) {
            return ToolResult.error("Give one of 'biome' (a box), 'cells' or 'grid', not several. Nothing was written.");
        }

        final List<String> palette;
        final List<String> expectPalette;
        final BiomeWrite.Columns columns;
        try {
            if (context.has("biome")) {
                if (context.has("expectPalette") || context.has("expectGrid")) {
                    return ToolResult.error("A box takes 'expect', one biome for every column; expectPalette goes with "
                        + "'cells' and expectGrid with 'grid'. Nothing was written.");
                }
                palette = Collections.singletonList(context.getString("biome", ""));
                expectPalette = Collections.emptyList();
                columns = BiomeWrite.box(x, z, context.getInt("toX", x), context.getInt("toZ", z), max);
            }
            else if (context.has("cells")) {
                if (context.has("expectGrid")) {
                    return ToolResult.error("expectGrid goes with 'grid'; with 'cells' use expectPalette and a fourth "
                        + "number per column. Nothing was written.");
                }
                palette = strings(arguments, "palette");
                if (palette.isEmpty()) {
                    return ToolResult.error("'cells' needs a 'palette' of biome ids for its indexes to name. Nothing "
                        + "was written.");
                }
                expectPalette = strings(arguments, "expectPalette");
                JsonArray cells = Json.getArray(arguments, "cells");
                if (cells == null) {
                    return ToolResult.error("'cells' must be an array of numbers, three per column: dx, dz, palette "
                        + "index. Nothing was written.");
                }
                columns = BiomeWrite.cells(x, z, cells, palette.size(),
                    context.has("expectPalette") ? expectPalette.size() : -1, max);
            }
            else {
                if (context.has("expectPalette")) {
                    return ToolResult.error("expectPalette goes with 'cells'; with 'grid' use expectGrid. Nothing was "
                        + "written.");
                }
                JsonObject grid = Json.getObject(arguments, "grid");
                if (grid == null) {
                    return ToolResult.error("'grid' must be an object: {width, palette, indexes}, as server_get_biomes "
                        + "format 'grid' returns it. Nothing was written.");
                }
                JsonObject expectGrid = Json.getObject(arguments, "expectGrid");
                palette = strings(grid, "palette");
                expectPalette = expectGrid == null ? Collections.<String>emptyList() : strings(expectGrid, "palette");
                int width = Json.getInt(grid, "width", 0);
                if (expectGrid != null && Json.getInt(expectGrid, "width", width) != width) {
                    return ToolResult.error("expectGrid's width must be grid's (" + width + "). Nothing was written.");
                }
                Integer depth = Json.has(grid, "depth") ? Json.getInt(grid, "depth", 0) : null;
                columns = BiomeWrite.grid(x, z, width, depth, indexesOf(grid), palette.size(),
                    expectGrid == null ? null : indexesOf(expectGrid), expectPalette.size(), max);
            }
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        final int count = columns.size();
        if (count == 0) {
            return ToolResult.error("The call names no columns ('cells' is empty, or every grid index is -1), so "
                + "nothing was written.");
        }
        final Set<Long> chunks = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            chunks.add(ChunkKeys.ofBlock(columns.xs[i], columns.zs[i]));
            if (chunks.size() > MAX_CHUNKS) {
                return ToolResult.error("Those columns lie in more than " + MAX_CHUNKS + " chunks; one call writes "
                    + "at most that many. Split it. Nothing was written.");
            }
        }

        // Ids from names, only of the entries some column uses: a read's palette may name '?' for a
        // biome it could not name, and a column left at -1 never asks for it.
        final boolean[] used = columns.used(palette.size());
        final boolean[] usedExpect = columns.usedExpectations(expectPalette.size());
        final String expectAll = context.getString("expect", null);
        final Resolved resolved = context.onGameThread(() -> {
            WorldServer world = ServerWorldTools.requireWorld(dimension);
            Resolved out = new Resolved();
            out.cubic = WorldHeight.isCubic(world);
            out.extended = extenderPresent();
            out.palette = new int[palette.size()];
            for (int p = 0; p < palette.size(); p++) {
                out.palette[p] = used[p] ? idOf(palette.get(p), false, out.unknown) : BiomeWrite.NO_EXPECTATION;
            }
            out.expectPalette = new int[expectPalette.size()];
            for (int p = 0; p < expectPalette.size(); p++) {
                out.expectPalette[p] = usedExpect[p] ? idOf(expectPalette.get(p), true, out.unknown)
                    : BiomeWrite.NO_EXPECTATION;
            }
            out.expectAll = expectAll == null ? BiomeWrite.NO_EXPECTATION : idOf(expectAll, true, out.unknown);
            return out;
        });
        if (resolved.cubic) {
            return ToolResult.error("This world uses Cubic Chunks, which keeps biomes per cube rather than per column; "
                + "server_set_biomes writes the column array, which that world does not read. Nothing was written.");
        }
        if (!resolved.unknown.isEmpty()) {
            return ToolResult.error("No biome is registered as " + resolved.unknown + ". Biome ids look like "
                + "minecraft:plains or biomesoplenty:grassland ('#12' names one by number). Nothing was written.");
        }
        for (int p = 0; p < palette.size(); p++) {
            if (used[p] && !BiomeWrite.fits(resolved.palette[p], resolved.extended)) {
                return ToolResult.error(palette.get(p) + " has id " + resolved.palette[p] + "; without an id extender "
                    + "(JEID, RoughlyEnoughIDs) a chunk holds biome ids 0 to " + BiomeWrite.MAX_BYTE_ID
                    + ". Nothing was written.");
            }
        }

        final int[] xs = columns.xs;
        final int[] zs = columns.zs;
        final int[] targets = new int[count];
        int[] expectedIds = new int[count];
        boolean anyExpectation = false;
        for (int i = 0; i < count; i++) {
            targets[i] = resolved.palette[columns.values[i]];
            int expect = columns.expects != null && columns.expects[i] >= 0
                ? resolved.expectPalette[columns.expects[i]] : resolved.expectAll;
            expectedIds[i] = expect;
            anyExpectation |= expect != BiomeWrite.NO_EXPECTATION;
        }
        final int[] expected = anyExpectation ? expectedIds : null;
        final int[] bounds = columns.bounds();

        if (!dryRun) {
            ToolResult overBudget = ServerBulkTools.chargeWritesBeforeHold(context, count);
            if (overBudget != null) {
                return overBudget;
            }
        }

        return ServerBulkTools.withChargedChunks(context, dimension, chunks, dryRun ? 0L : count, outcome -> {
            if (abort && expected != null && !dryRun) {
                BiomeWrite.Tally check = new BiomeWrite.Tally();
                apply(context, dimension, xs, zs, targets, expected, false, null, check, null);
                if (check.conflicts > 0) {
                    JsonObject json = head(dimension, count, bounds, false);
                    merge(json, check.toJson(names(context, check.ids(), false), true));
                    json.addProperty("aborted", true);
                    json.addProperty("note", "onConflict 'abort': nothing was written because " + check.conflicts
                        + " column(s) do not hold the biome expected.");
                    json.add("chunks", ServerChunkTools.describeChunks(context, dimension, chunks, outcome, false));
                    return ToolResult.structured(json);
                }
            }

            final BiomeWrite.UndoRecord record = !dryRun && ServerUndoTools.start(context, false) != null
                ? new BiomeWrite.UndoRecord() : null;
            final BiomeWrite.Tally tally = new BiomeWrite.Tally();
            final Set<Long> changed = new LinkedHashSet<>();
            boolean undoSaved = false;
            try {
                apply(context, dimension, xs, zs, targets, expected, !dryRun, record, tally, changed);
                // Follow-ups from here on when anything was written: dropped behind other callers' work,
                // they would fail the call before its undo point is saved (#133).
                boolean followUp = !dryRun;
                JsonObject json = head(dimension, count, bounds, dryRun);
                merge(json, tally.toJson(names(context, tally.ids(), followUp), dryRun));
                if (dryRun && abort && tally.conflicts > 0) {
                    json.addProperty("note", "With onConflict 'abort' this write would write nothing: "
                        + tally.conflicts + " column(s) conflict.");
                }
                if (!dryRun) {
                    if (refresh) {
                        json.add("refresh", resend(context, dimension, changed));
                    }
                    else {
                        json.addProperty("refresh", false);
                    }
                }
                if (tally.unloaded > 0 && outcome == null) {
                    json.addProperty("unloadedNote", tally.unloaded + " column(s) are in chunks that are not loaded "
                        + "and were not " + (dryRun ? "counted" : "written") + ". Pass load: true to hold them first.");
                }
                json.add("chunks", ServerChunkTools.describeChunks(context, dimension, chunks, outcome, followUp));
                undoSaved = true;
                if (record != null) {
                    saveUndo(context, record, "server_set_biomes", dimension, json, null);
                }
                return ToolResult.structured(json);
            }
            finally {
                if (!undoSaved) {
                    saveInterrupted(context, record, "server_set_biomes", dimension);
                }
            }
        });
    }

    /** The names a call resolved, and whether the world can be written. Built on the game thread. */
    private static final class Resolved {
        boolean cubic;
        boolean extended;
        int[] palette;
        int[] expectPalette;
        int expectAll;
        final List<String> unknown = new ArrayList<>();
    }

    /** A palette array of strings, every entry kept in place: a dropped entry would shift every index after it. */
    private static List<String> strings(JsonObject parent, String key) {
        JsonArray array = Json.getArray(parent, key);
        List<String> values = new ArrayList<>();
        if (array == null) {
            return values;
        }
        for (JsonElement element : array) {
            values.add(element != null && element.isJsonPrimitive() ? element.getAsString() : "");
        }
        return values;
    }

    @Nullable
    private static JsonArray indexesOf(JsonObject grid) {
        JsonArray indexes = Json.getArray(grid, "indexes");
        return indexes != null ? indexes : Json.getArray(grid, "indices");
    }

    /** A biome reference's id, or {@link BiomeWrite#NO_EXPECTATION} with the reference added to {@code unknown}. Game thread. */
    private static int idOf(@Nullable String reference, boolean expectation, List<String> unknown) {
        String text = reference == null ? "" : reference.trim();
        if (expectation && "unset".equalsIgnoreCase(text)) {
            return BiomeWrite.UNSET;
        }
        Biome biome;
        try {
            Integer number = BiomeWrite.numericId(text);
            biome = number != null ? Biome.getBiomeForId(number)
                : text.isEmpty() ? null : Biome.REGISTRY.getObject(new ResourceLocation(text));
        }
        catch (RuntimeException e) {
            biome = null;
        }
        if (biome == null) {
            unknown.add(text.isEmpty() ? "'' (an empty or non-string entry)" : reference);
            return BiomeWrite.NO_EXPECTATION;
        }
        return Biome.getIdForBiome(biome);
    }

    /** Registry names for ids, for a result. */
    private static Map<Integer, String> names(ToolContext context, final Set<Integer> ids, boolean followUp) {
        Callable<Map<Integer, String>> task = () -> {
            Map<Integer, String> found = new HashMap<>();
            for (int id : ids) {
                if (id < 0) {
                    continue;
                }
                Biome biome = Biome.getBiomeForId(id);
                ResourceLocation name = biome == null ? null : biome.getRegistryName();
                if (name != null) {
                    found.put(id, name.toString());
                }
            }
            return found;
        };
        return followUp ? context.onGameThreadFollowUp(task) : context.onGameThread(task);
    }

    private static JsonObject head(int dimension, int count, int[] bounds, boolean dryRun) {
        JsonObject json = new JsonObject();
        json.addProperty("dimension", dimension);
        json.addProperty("columns", count);
        json.add("from", column(bounds[0], bounds[1]));
        json.add("to", column(bounds[2], bounds[3]));
        if (dryRun) {
            json.addProperty("dryRun", true);
        }
        return json;
    }

    private static JsonObject column(int x, int z) {
        JsonObject json = new JsonObject();
        json.addProperty("x", x);
        json.addProperty("z", z);
        return json;
    }

    private static void merge(JsonObject into, JsonObject from) {
        for (Map.Entry<String, JsonElement> entry : from.entrySet()) {
            into.add(entry.getKey(), entry.getValue());
        }
    }

    // ------------------------------------------------------------------
    // Writing, shared with the restore
    // ------------------------------------------------------------------

    /**
     * Visits each column on the game thread, in slices of limits.maxBlockVolume columns: a column in a
     * chunk that is not loaded is counted and left; one whose biome is not {@code expected[i]} is a
     * conflict and left; otherwise, when {@code write}, it is set to {@code targets[i]}, read back, and
     * recorded.
     *
     * @param expected per column the id it must hold now, {@link BiomeWrite#NO_EXPECTATION} for none; or null
     * @param changed  gets the chunk of every column written; null when nothing is written
     */
    private static void apply(final ToolContext context, final int dimension, final int[] xs, final int[] zs,
                              final int[] targets, @Nullable final int[] expected, final boolean write,
                              @Nullable final BiomeWrite.UndoRecord record, final BiomeWrite.Tally tally,
                              @Nullable final Set<Long> changed) {
        final int count = xs.length;
        final int batch = Math.max(1, McmcpConfig.getMaxBlockVolume());
        if (write) {
            context.noteWriteProgress(0, count);
        }
        for (int from = 0; from < count; from += batch) {
            final int start = from;
            final int end = Math.min(count, from + batch);
            context.onGameThread(() -> {
                ColumnAccess access = new ColumnAccess(ServerWorldTools.requireWorld(dimension));
                for (int i = start; i < end; i++) {
                    int x = xs[i];
                    int z = zs[i];
                    if (!access.at(x, z)) {
                        tally.unloaded++;
                        continue;
                    }
                    int current = access.get(x, z);
                    int expect = expected == null ? BiomeWrite.NO_EXPECTATION : expected[i];
                    if (expect != BiomeWrite.NO_EXPECTATION && current != expect) {
                        tally.conflict(x, z, expect, current);
                        continue;
                    }
                    int target = targets[i];
                    if (current == target) {
                        tally.unchanged++;
                        continue;
                    }
                    if (!write) {
                        tally.change(current, target);
                        continue;
                    }
                    if (!access.canHold(target)) {
                        tally.failed(x, z, target, current);
                        continue;
                    }
                    int kept = access.set(x, z, target);
                    if (kept != current) {
                        if (record != null) {
                            record.record(x, z, current, kept);
                        }
                        if (changed != null) {
                            changed.add(ChunkKeys.ofBlock(x, z));
                        }
                    }
                    if (kept == target) {
                        tally.change(current, target);
                    }
                    else {
                        tally.failed(x, z, target, kept);
                    }
                }
                return null;
            });
            if (write) {
                context.noteWriteProgress(end, count);
            }
            if (count > batch) {
                context.reportProgress(end, count, (write ? "Wrote " : "Read ") + end + " of " + count + " columns");
            }
        }
    }

    /** Reads and writes the biome of columns, a chunk at a time. Game thread only, and within one task. */
    private static final class ColumnAccess {
        private final ChunkProviderServer provider;
        private boolean positioned;
        private long key;
        @Nullable
        private Chunk chunk;
        @Nullable
        private int[] extended;

        ColumnAccess(WorldServer world) {
            this.provider = world.getChunkProvider();
        }

        /** Moves to the chunk of {@code x, z}: false when it is not loaded. Never loads one. */
        boolean at(int x, int z) {
            long wanted = ChunkKeys.ofBlock(x, z);
            if (!positioned || wanted != key) {
                positioned = true;
                key = wanted;
                chunk = provider.getLoadedChunk(x >> 4, z >> 4);
                extended = chunk == null ? null : extendedBiomes(chunk);
            }
            return chunk != null;
        }

        int get(int x, int z) {
            int index = BiomeWrite.index(x, z);
            return extended != null ? extended[index] : BiomeWrite.fromByte(chunk.getBiomeArray()[index]);
        }

        boolean canHold(int id) {
            return BiomeWrite.fits(id, extended != null);
        }

        /** Writes the column and returns what it holds afterwards, read back from the chunk. */
        int set(int x, int z, int id) {
            int index = BiomeWrite.index(x, z);
            if (extended != null) {
                extended[index] = id;
                storeExtendedBiomes(chunk, extended);
                int[] fresh = extendedBiomes(chunk);
                if (fresh != null) {
                    extended = fresh;
                }
                chunk.markDirty();
                return extended[index];
            }
            // Vanilla hands out its own array, so this is the write.
            chunk.getBiomeArray()[index] = BiomeWrite.toByte(id);
            chunk.markDirty();
            return BiomeWrite.fromByte(chunk.getBiomeArray()[index]);
        }
    }

    // ------------------------------------------------------------------
    // The id extender's array
    // ------------------------------------------------------------------

    private static volatile Method getIntBiomeArray;
    private static volatile Method setIntBiomeArray;
    private static volatile boolean extenderLooked;

    /**
     * Whether an id extender's int biome array is mixed into {@code Chunk}. Found by its plain name,
     * which its mixin adds unremapped, so there is no compile-time dependency (as the read, #205).
     */
    static boolean extenderPresent() {
        if (!extenderLooked) {
            try {
                getIntBiomeArray = Chunk.class.getMethod("getIntBiomeArray");
            }
            catch (NoSuchMethodException | RuntimeException e) {
                getIntBiomeArray = null;
            }
            try {
                setIntBiomeArray = Chunk.class.getMethod("setIntBiomeArray", int[].class);
            }
            catch (NoSuchMethodException | RuntimeException e) {
                setIntBiomeArray = null;
            }
            extenderLooked = true;
        }
        return getIntBiomeArray != null;
    }

    /** The chunk's int biome array, 256 long, or null when it has none. */
    @Nullable
    static int[] extendedBiomes(Chunk chunk) {
        if (!extenderPresent()) {
            return null;
        }
        try {
            Object value = getIntBiomeArray.invoke(chunk);
            return value instanceof int[] && ((int[]) value).length == 256 ? (int[]) value : null;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Hands the array back, for an extender whose getter gives a copy. Its own array given back is harmless. */
    static void storeExtendedBiomes(Chunk chunk, int[] biomes) {
        Method setter = setIntBiomeArray;
        if (setter == null) {
            return;
        }
        try {
            setter.invoke(chunk, (Object) biomes);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            Mcmcp.LOGGER.debug("MCMCP could not hand a chunk its biome array back", e);
        }
    }

    // ------------------------------------------------------------------
    // Clients
    // ------------------------------------------------------------------

    /**
     * Sends each of {@code chunks} again, whole, to the players who have it, and each non-player entity
     * standing in it afresh. Follow-ups, in slices: the write has happened.
     */
    private static JsonObject resend(final ToolContext context, final int dimension, Set<Long> chunks) {
        final long[] keys = new long[chunks.size()];
        int n = 0;
        for (long key : chunks) {
            keys[n++] = key;
        }
        final Set<String> players = new HashSet<>();
        final int[] counts = new int[2];
        for (int from = 0; from < keys.length; from += RESEND_SLICE) {
            final int start = from;
            final int end = Math.min(keys.length, from + RESEND_SLICE);
            context.onGameThreadFollowUp(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                PlayerChunkMap map = world.getPlayerChunkMap();
                EntityTracker tracker = world.getEntityTracker();
                for (int i = start; i < end; i++) {
                    int cx = ChunkKeys.x(keys[i]);
                    int cz = ChunkKeys.z(keys[i]);
                    Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
                    PlayerChunkMapEntry entry = chunk == null ? null : map.getEntry(cx, cz);
                    if (entry == null || !entry.isSentToPlayers()) {
                        continue;
                    }
                    List<EntityPlayerMP> watching = entry.getWatchingPlayers();
                    if (watching.isEmpty()) {
                        continue;
                    }
                    // Biomes travel only in a whole-chunk packet.
                    SPacketChunkData packet = new SPacketChunkData(chunk, 65535);
                    for (EntityPlayerMP player : watching) {
                        if (player.connection != null) {
                            player.connection.sendPacket(packet);
                            players.add(player.getName());
                        }
                    }
                    counts[0]++;
                    // The client puts a new chunk in place of its old one, and an entity that does not move
                    // is never added to the new one's lists, where it is drawn from: an item frame went
                    // unseen. Sent again, each is added afresh. Players are left alone: untracking one
                    // takes every entity off its own client.
                    List<Entity> standing = new ArrayList<>();
                    for (ClassInheritanceMultiMap<Entity> list : chunk.getEntityLists()) {
                        for (Entity entity : list) {
                            if (!(entity instanceof EntityPlayer)) {
                                standing.add(entity);
                            }
                        }
                    }
                    for (Entity entity : standing) {
                        if (tracker.getTrackingPlayers(entity).isEmpty()) {
                            continue;
                        }
                        try {
                            tracker.untrack(entity);
                            tracker.track(entity);
                            counts[1]++;
                        }
                        catch (RuntimeException e) {
                            Mcmcp.LOGGER.debug("MCMCP could not send an entity again after a biome write", e);
                        }
                    }
                }
                return null;
            });
        }
        JsonObject json = new JsonObject();
        json.addProperty("chunks", keys.length);
        json.addProperty("resent", counts[0]);
        json.addProperty("players", players.size());
        if (counts[1] > 0) {
            json.addProperty("entitiesResent", counts[1]);
        }
        return json;
    }

    // ------------------------------------------------------------------
    // Undo
    // ------------------------------------------------------------------

    /** Saves a biome undo point and names it in {@code result}. Never throws; see ServerUndoTools.finish. */
    @Nullable
    private static String saveUndo(ToolContext context, BiomeWrite.UndoRecord record, String tool,
                                   final int dimension, JsonObject result, @Nullable String undoes) {
        if (record.count() == 0) {
            return null;
        }
        final NBTTagCompound tag = new NBTTagCompound();
        tag.setInteger("version", 1);
        tag.setString("kind", BiomeWrite.UNDO_KIND);
        tag.setIntArray(COLUMNS, record.columns());
        tag.setIntArray(BEFORE, record.befores());
        tag.setIntArray(AFTER, record.afters());
        int[] box = record.bounds();
        final JsonObject bounds = new JsonObject();
        bounds.add("from", column(box[0], box[1]));
        bounds.add("to", column(box[2], box[3]));
        JsonObject listing = new JsonObject();
        listing.addProperty("kind", BiomeWrite.UNDO_KIND);
        listing.addProperty("columns", record.count());
        return ServerUndoTools.saveRecord(context, tool, dimension, 0, listing,
            () -> new Object[] {UndoPoints.folder(ServerWorldTools.requireWorld(dimension)), tag, bounds},
            null, null, result, undoes);
    }

    /**
     * Saves what a biome write recorded when it stopped part way (a cancel, a timeout, a throw between
     * two slices): the slices before it are in the world. As ServerUndoTools.finishInterrupted; never throws.
     */
    private static void saveInterrupted(ToolContext context, @Nullable BiomeWrite.UndoRecord record, String tool,
                                        int dimension) {
        if (record == null) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            // On the game thread, behind any slice still running after a timeout, so it holds all of it.
            BiomeWrite.UndoRecord taken = context.onGameThreadFollowUp(record::copy);
            if (taken.count() == 0) {
                return;
            }
            String id = saveUndo(context, taken, tool, dimension, new JsonObject(), null);
            if (id != null) {
                Mcmcp.LOGGER.warn("MCMCP: " + tool + " stopped part way; the " + taken.count()
                    + " column(s) it had changed are in undo point " + id);
                context.noteFailureDetail("undoPoint", new com.google.gson.JsonPrimitive(id));
            }
            JsonObject partial = new JsonObject();
            partial.addProperty("written", taken.count());
            long[] progress = context.writeProgress();
            if (progress != null) {
                partial.addProperty("of", progress[1]);
                partial.addProperty("lastIndex", progress[0] - 1L);
            }
            context.noteFailureDetail("partial", partial);
        }
        catch (RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP could not save an undo point for the part of " + tool + " that was written", e);
        }
        finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * {@code server_undo restore} of a biome point: holds the record's own chunks (a strip's bounding box
     * can cover far more), refuses where a column has changed since unless {@code force}, puts the old
     * biomes back newest first, and leaves an undo point of its own.
     */
    static ToolResult restorePoint(final ToolContext context, final File folder, final JsonObject point,
                                   final boolean force) throws Exception {
        final String id = Json.getString(point, "id", "");
        final int dimension = Json.getInt(point, "dimension", 0);
        final BiomeWrite.UndoRecord stored;
        try {
            NBTTagCompound tag = UndoPoints.read(folder, id);
            stored = new BiomeWrite.UndoRecord(tag.getIntArray(COLUMNS), tag.getIntArray(BEFORE),
                tag.getIntArray(AFTER));
        }
        catch (IOException | IllegalArgumentException e) {
            return ToolResult.error("Undo point " + id + " cannot be restored: " + e.getMessage() + ".");
        }
        final int total = stored.count();
        if (total == 0) {
            return ToolResult.error("Undo point " + id + " records no biome columns, so there is nothing to restore.");
        }
        // Newest first, so a column written twice ends at its first before.
        final int[] xs = new int[total];
        final int[] zs = new int[total];
        final int[] targets = new int[total];
        final int[] expected = new int[total];
        final Set<Long> chunks = new LinkedHashSet<>();
        for (int i = 0; i < total; i++) {
            int from = total - 1 - i;
            xs[i] = stored.x(from);
            zs[i] = stored.z(from);
            targets[i] = stored.before(from);
            expected[i] = stored.after(from);
            chunks.add(ChunkKeys.ofBlock(xs[i], zs[i]));
        }
        return ServerChunkTools.withChunks(context, dimension, chunks, outcome -> {
            BiomeWrite.Tally check = new BiomeWrite.Tally();
            apply(context, dimension, xs, zs, targets, expected, false, null, check, null);
            if (check.unloaded > 0) {
                return ToolResult.error(check.unloaded + " of the " + total + " columns this would put back are in "
                    + "chunks that are not loaded, so nothing was restored. Restore with load: true, or hold the area "
                    + "with server_keep_loaded.");
            }
            if (check.conflicts > 0 && !force) {
                StringBuilder where = new StringBuilder();
                for (int[] conflict : check.conflictsAt()) {
                    if (where.length() > 0) {
                        where.append("; ");
                    }
                    where.append("x=").append(conflict[0]).append(", z=").append(conflict[1]);
                    if (where.length() > 120) {
                        break;
                    }
                }
                return ToolResult.error(check.conflicts + " of the " + total + " columns this would put back have "
                    + "a different biome since the write, for example at " + where + ". Restoring would overwrite "
                    + "that. Pass force: true to restore anyway.");
            }
            final BiomeWrite.UndoRecord again = ServerUndoTools.start(context, false) != null
                ? new BiomeWrite.UndoRecord() : null;
            final BiomeWrite.Tally tally = new BiomeWrite.Tally();
            final Set<Long> changed = new LinkedHashSet<>();
            boolean undoSaved = false;
            try {
                apply(context, dimension, xs, zs, targets, force ? null : expected, true, again, tally, changed);
                JsonObject json = new JsonObject();
                json.addProperty("restored", id);
                json.addProperty("kind", BiomeWrite.UNDO_KIND);
                json.addProperty("columns", total);
                json.addProperty("changedSince", check.conflicts);
                json.addProperty("forced", force && check.conflicts > 0);
                merge(json, tally.toJson(names(context, tally.ids(), true), false));
                json.add("refresh", resend(context, dimension, changed));
                undoSaved = true;
                if (again != null) {
                    String undoneBy = saveUndo(context, again, "server_undo", dimension, json, id);
                    if (undoneBy != null) {
                        try {
                            UndoPoints.markRestored(folder, id, undoneBy);
                        }
                        catch (IOException e) {
                            Mcmcp.LOGGER.warn("MCMCP could not mark undo point " + id + " restored", e);
                        }
                    }
                }
                return ToolResult.structured(json);
            }
            finally {
                if (!undoSaved) {
                    saveInterrupted(context, again, "server_undo", dimension);
                }
            }
        });
    }
}
