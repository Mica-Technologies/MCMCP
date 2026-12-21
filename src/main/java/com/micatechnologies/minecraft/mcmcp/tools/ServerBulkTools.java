package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor;
import com.micatechnologies.minecraft.mcmcp.chunkload.LoadBudget;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.perf.DurationWindow;
import com.micatechnologies.minecraft.mcmcp.regions.PackedIndices;
import com.micatechnologies.minecraft.mcmcp.regions.WorldBounds;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;

/**
 * Writing at the scale of a district (#55), and running many commands at once.
 *
 * <p>{@code server_set_blocks} with {@code mode: "palette"} lands here: a palette and a flat cell list
 * (or a packed box), any size up to {@code limits.maxWriteCells}, applied in game-thread batches, with
 * an optional expected block per cell so a generator never overwrites a cell a person changed since it
 * last read it.
 *
 * <p>{@code server_run_commands} runs a list of commands as one call with a structured result per
 * command and no chat in between, replacing scripts that teleport a player around a region and send
 * commands through chat in groups of 250.
 */
public final class ServerBulkTools {

    /** A palette entry that leaves its cells as they are, for packed boxes with holes. */
    static final String SKIP = "mcmcp:skip";

    /** At most this many conflicts, failures or command results are listed in a reply. */
    private static final int MAX_LISTED = 50;

    /** Cells written per minute, per caller. */
    private static final LoadBudget WRITE_BUDGET = new LoadBudget();

    private ServerBulkTools() {
    }

    public static void register() {
        registerRunCommands();
    }

    // ------------------------------------------------------------------
    // Palette writes
    // ------------------------------------------------------------------

    /** One palette entry: the state to write, its NBT, or skip. */
    static final class Entry {

        @Nullable
        final IBlockState state;
        @Nullable
        final NBTTagCompound nbt;
        final String id;

        Entry(@Nullable IBlockState state, @Nullable NBTTagCompound nbt, String id) {
            this.state = state;
            this.nbt = nbt;
            this.id = id;
        }
    }

    /** An expected block: a block, and a metadata value or -1 for any. */
    static final class Expected {

        final Block block;
        final int meta;
        final String id;

        Expected(Block block, int meta, String id) {
            this.block = block;
            this.meta = meta;
            this.id = id;
        }

        boolean matches(IBlockState state) {
            return state.getBlock() == block && (meta < 0 || state.getBlock().getMetaFromState(state) == meta);
        }
    }

    /**
     * Splits {@code "mod:block"}, {@code "mod:block:3"} or {@code "mod:block 3"} into id and metadata
     * (-1 when none is given).
     */
    static Object[] splitId(String text) {
        String trimmed = text.trim();
        int space = trimmed.indexOf(' ');
        if (space > 0) {
            return new Object[] {trimmed.substring(0, space), Integer.parseInt(trimmed.substring(space + 1).trim())};
        }
        String[] parts = trimmed.split(":");
        if (parts.length == 3 && parts[2].matches("\\d+")) {
            return new Object[] {parts[0] + ":" + parts[1], Integer.parseInt(parts[2])};
        }
        return new Object[] {trimmed, -1};
    }

    @SuppressWarnings("deprecation")
    private static Entry parseEntry(JsonElement element) {
        String text;
        Integer meta = null;
        NBTTagCompound nbt = null;
        if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            text = Json.getString(object, "block", "");
            if (object.has("metadata")) {
                meta = Json.getInt(object, "metadata", 0);
            }
            if (object.has("nbt")) {
                nbt = TileEntityNbt.parse(object.get("nbt"));
            }
        }
        else {
            text = element.getAsString();
        }
        if (SKIP.equals(text.trim())) {
            return new Entry(null, null, SKIP);
        }
        Object[] split = splitId(text);
        Block block = BlockIds.resolve((String) split[0]);
        if (block == null) {
            throw new IllegalArgumentException(BlockIds.describeUnknown((String) split[0], "place"));
        }
        int metadata = meta != null ? meta : Math.max(0, (Integer) split[1]);
        return new Entry(block.getStateFromMeta(metadata), nbt, text.trim());
    }

    private static Expected parseExpected(String text) {
        Object[] split = splitId(text);
        Block block = BlockIds.resolve((String) split[0]);
        if (block == null) {
            throw new IllegalArgumentException(BlockIds.describeUnknown((String) split[0], "expect"));
        }
        return new Expected(block, (Integer) split[1], text.trim());
    }

    /** {@code server_set_blocks} in palette mode. */
    static ToolResult paletteWrite(final ToolContext context) throws Exception {
        final int dimension = context.getInt("dimension", 0);
        final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(dimension);
        JsonObject arguments = context.getArguments();
        JsonArray paletteJson = Json.getArray(arguments, "palette");
        if (paletteJson == null || paletteJson.size() == 0) {
            return ToolResult.error("Palette mode needs 'palette': the blocks the cells refer to by index.");
        }
        final List<Entry> palette = new ArrayList<>();
        final List<Expected> expectPalette = new ArrayList<>();
        final Expected expectAll;
        try {
            for (JsonElement element : paletteJson) {
                palette.add(parseEntry(element));
            }
            for (String text : Json.getStringList(arguments, "expectPalette")) {
                expectPalette.add(parseExpected(text));
            }
            String all = Json.getString(arguments, "expect");
            expectAll = all == null ? null : parseExpected(all);
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }

        // Cells: a flat list, or a dense box with packed indices.
        final int[] xs;
        final int[] ys;
        final int[] zs;
        final int[] values;
        final int[] expects;
        JsonObject origin = Json.getObjectOrEmpty(arguments, "origin");
        int ox = Json.getInt(origin, "x", 0);
        int oy = Json.getInt(origin, "y", 0);
        int oz = Json.getInt(origin, "z", 0);
        if (arguments.has("indices")) {
            int sizeX = Json.getInt(arguments, "sizeX", 0);
            int sizeY = Json.getInt(arguments, "sizeY", 0);
            int sizeZ = Json.getInt(arguments, "sizeZ", 0);
            long count = (long) sizeX * sizeY * sizeZ;
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0 || count > McmcpConfig.getMaxWriteCells()) {
                return ToolResult.error("A packed write needs sizeX, sizeY and sizeZ, at most "
                    + McmcpConfig.getMaxWriteCells() + " cells (limits.maxWriteCells).");
            }
            int[] decoded;
            try {
                decoded = PackedIndices.decode(Json.getString(arguments, "indices", ""), (int) count);
            }
            catch (RuntimeException e) {
                return ToolResult.error("'indices' is not a packed array of " + count + " values: " + e.getMessage());
            }
            // Both corners, in long: an origin near the edge of int plus a size wraps into a position
            // that looks real (#219).
            String outside = WorldBounds.refusal("The box's origin", ox, oy, oz, height);
            if (outside == null) {
                outside = WorldBounds.refusal("The box's far corner", (long) ox + sizeX - 1L, (long) oy + sizeY - 1L,
                    (long) oz + sizeZ - 1L, height);
            }
            if (outside != null) {
                return ToolResult.error(outside);
            }
            xs = new int[(int) count];
            ys = new int[(int) count];
            zs = new int[(int) count];
            values = decoded;
            expects = null;
            for (int i = 0; i < count; i++) {
                xs[i] = ox + i % sizeX;
                zs[i] = oz + (i / sizeX) % sizeZ;
                ys[i] = oy + i / (sizeX * sizeZ);
            }
        }
        else {
            JsonArray cells = Json.getArray(arguments, "cells");
            if (cells == null) {
                return ToolResult.error("Palette mode needs 'cells' ([dx, dy, dz, index, ...] relative to origin) "
                    + "or 'indices' with sizeX, sizeY and sizeZ for a dense box.");
            }
            int stride = expectPalette.isEmpty() ? 4 : 5;
            if (cells.size() % stride != 0) {
                return ToolResult.error("'cells' must be groups of " + stride + " numbers: dx, dy, dz, palette index"
                    + (stride == 5 ? ", expectPalette index (-1 for none)" : "") + ". Got " + cells.size() + " numbers.");
            }
            int count = cells.size() / stride;
            if (count > McmcpConfig.getMaxWriteCells()) {
                return ToolResult.error(count + " cells is over the " + McmcpConfig.getMaxWriteCells()
                    + " one call writes (limits.maxWriteCells). Split it.");
            }
            xs = new int[count];
            ys = new int[count];
            zs = new int[count];
            values = new int[count];
            expects = stride == 5 ? new int[count] : null;
            try {
                for (int i = 0; i < count; i++) {
                    // In long: origin + offset must not wrap round into a position that looks real.
                    long x = (long) ox + cells.get(i * stride).getAsLong();
                    long y = (long) oy + cells.get(i * stride + 1).getAsLong();
                    long z = (long) oz + cells.get(i * stride + 2).getAsLong();
                    String outside = WorldBounds.refusal("Cell " + i, x, y, z, height);
                    if (outside != null) {
                        return ToolResult.error(outside);
                    }
                    xs[i] = (int) x;
                    ys[i] = (int) y;
                    zs[i] = (int) z;
                    values[i] = cells.get(i * stride + 3).getAsInt();
                    if (expects != null) {
                        expects[i] = cells.get(i * stride + 4).getAsInt();
                    }
                }
            }
            catch (RuntimeException notNumbers) {
                return ToolResult.error("'cells' must be whole numbers only: " + notNumbers.getMessage());
            }
        }
        final int count = values.length;
        if (count == 0) {
            // Before anything is derived from the cells (#219): a box round no cells is the whole
            // integer range, and the look for dropped items over it never came back. A generator with
            // nothing left to write sends this, so it is an answer and not an error.
            JsonObject nothing = new PaletteTally().toJson(dimension, 0);
            nothing.addProperty("note", "The call named no cells, so nothing was written.");
            return ToolResult.structured(nothing);
        }
        for (int i = 0; i < count; i++) {
            if (values[i] < 0 || values[i] >= palette.size()) {
                return ToolResult.error("Cell " + i + " names palette index " + values[i] + "; the palette has "
                    + palette.size() + " entries.");
            }
            if (expects != null && (expects[i] < -1 || expects[i] >= expectPalette.size())) {
                return ToolResult.error("Cell " + i + " names expectPalette index " + expects[i] + ".");
            }
            if (!height.contains(ys[i])) {
                return ToolResult.error("Cell " + i + " is at y=" + ys[i] + "; y must be " + height.describe() + ".");
            }
        }

        ToolResult overBudget = chargeWritesBeforeHold(context, count);
        if (overBudget != null) {
            return overBudget;
        }

        final boolean abortOnConflict = "abort".equals(context.getString("onConflict", "skip"));
        final boolean skipTileEntities = context.getBoolean("skipIfTileEntity", false);
        final int flags = context.getBoolean("neighbourUpdates", true) ? 3 : 2 | 16;
        final WriteDrops.Tally drops = new WriteDrops.Tally("keep".equals(context.getString("drops", "discard")));
        final boolean holdPhysics = context.getBoolean("holdPhysics", false);
        final Set<Long> chunks = new LinkedHashSet<>();
        if (holdPhysics) {
            // Held physics is taken from one box round the whole write, and every pending tick between
            // its corners is pulled and put back at each slice: fine for a build, not for two cells at
            // opposite ends of the map.
            int[] span = {xs[0], xs[0], zs[0], zs[0]};
            for (int i = 0; i < count; i++) {
                span[0] = Math.min(span[0], xs[i]);
                span[1] = Math.max(span[1], xs[i]);
                span[2] = Math.min(span[2], zs[i]);
                span[3] = Math.max(span[3], zs[i]);
            }
            String tooWide = WorldBounds.boxRefusal("A holdPhysics write", span[0], span[2], span[1], span[3]);
            if (tooWide != null) {
                return ToolResult.error(tooWide + " Nothing was written.");
            }
        }
        // The call's extent. count > 0 here, so every one of these is a real cell's coordinate.
        int minX = xs[0];
        int minY = ys[0];
        int minZ = zs[0];
        int maxX = xs[0];
        int maxY = ys[0];
        int maxZ = zs[0];
        // In a cubic world, load: true loads the cubes the cells are in (#252).
        final com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.Builder cubes =
            ServerChunkTools.cubeBuilder(context);
        for (int i = 0; i < count; i++) {
            chunks.add(ChunkKeys.ofBlock(xs[i], zs[i]));
            if (cubes != null) {
                cubes.cell(xs[i], ys[i], zs[i]);
            }
            minX = Math.min(minX, xs[i]);
            minY = Math.min(minY, ys[i]);
            minZ = Math.min(minZ, zs[i]);
            maxX = Math.max(maxX, xs[i]);
            maxY = Math.max(maxY, ys[i]);
            maxZ = Math.max(maxZ, zs[i]);
        }
        final int[] extent = {minX, minY, minZ, maxX, maxY, maxZ};
        // Where what the write drops is looked for: the chunks of its cells, never a box round them.
        final long[] dropChunks = DeferredNeighbours.dropChunks(xs, zs);
        final int[] area = UndoPoints.imageArea(minX, minZ, maxX, maxZ);
        final int batch = McmcpConfig.getMaxBlockVolume();

        return withChargedChunks(context, dimension, chunks, ServerChunkTools.built(cubes), count, outcome -> {
            final PaletteTally tally = new PaletteTally();
            if (abortOnConflict && (expectAll != null || expects != null)) {
                for (int from = 0; from < count; from += batch) {
                    final int start = from;
                    final int end = Math.min(count, from + batch);
                    context.onGameThread(() -> {
                        WorldServer world = ServerWorldTools.requireWorld(dimension);
                        for (int i = start; i < end; i++) {
                            Expected expected = expectedFor(i, expectAll, expects, expectPalette);
                            BlockPos pos = new BlockPos(xs[i], ys[i], zs[i]);
                            if (expected != null && world.isBlockLoaded(pos)) {
                                IBlockState actual = world.getBlockState(pos);
                                if (!expected.matches(actual)) {
                                    tally.conflict(pos, expected, actual);
                                }
                            }
                        }
                        return null;
                    });
                }
                if (tally.conflicts > 0) {
                    JsonObject json = tally.toJson(dimension, count);
                    json.addProperty("aborted", true);
                    json.addProperty("note", "onConflict 'abort': nothing was written because " + tally.conflicts
                        + " cell(s) no longer hold what was expected.");
                    return ToolResult.structured(json);
                }
            }

            final UndoPoints.Recorder recorder = ServerUndoTools.start(context, false);
            final BufferedImage beforeImage = recorder == null ? null : ServerUndoTools.drawImage(context, dimension, area);
            final boolean[] twoPartEntry = new boolean[palette.size()];
            final boolean[] suspectEntry = new boolean[palette.size()];
            boolean anyTwoPart = false;
            boolean anySuspect = false;
            // With pairing off no cell is a pair's: each goes the way of any other cell below (#262). Sent
            // to the pair writer, which declines them, they were counted as refused and never written.
            final boolean pairing = context.getBoolean("pairTwoPart", true);
            for (int p = 0; p < palette.size(); p++) {
                IBlockState state = palette.get(p).state;
                TwoPartRule.Verdict verdict = state == null ? TwoPartRule.Verdict.SINGLE : TwoPartBlocks.verdict(state);
                twoPartEntry[p] = pairing && verdict == TwoPartRule.Verdict.PAIR;
                suspectEntry[p] = verdict == TwoPartRule.Verdict.SUSPECTED;
                anyTwoPart |= twoPartEntry[p];
                anySuspect |= suspectEntry[p];
            }
            final java.util.Map<com.micatechnologies.minecraft.mcmcp.regions.CellKey, IBlockState> twoPart =
                new java.util.HashMap<>();
            final TwoPartBlocks.Writer pairs = new TwoPartBlocks.Writer(twoPart, flags);
            pairs.pairing = pairing;
            if (anyTwoPart || anySuspect) {
                for (int i = 0; i < count; i++) {
                    if (twoPartEntry[values[i]]) {
                        twoPart.put(com.micatechnologies.minecraft.mcmcp.regions.CellKey.of(xs[i], ys[i], zs[i]),
                            palette.get(values[i]).state);
                    }
                    else if (suspectEntry[values[i]]) {
                        pairs.suspect(palette.get(values[i]).state);
                    }
                }
            }
            // Expectations of two-part cells are checked against the world as this call found it: the
            // lower half's pair write replaces the upper before the upper's own turn, and a swapped
            // cooler's old upper half was otherwise a conflict and left as air (#85).
            final java.util.Set<Integer> pairConflicts = new java.util.HashSet<>();
            if (anyTwoPart && (expectAll != null || expects != null)) {
                // In slices like the write below (#219): as one task this walked every cell of the call,
                // up to limits.maxWriteCells of them, in a single visit to the server thread.
                for (int from = 0; from < count; from += batch) {
                    final int start = from;
                    final int end = Math.min(count, from + batch);
                    context.onGameThread(() -> {
                        WorldServer world = ServerWorldTools.requireWorld(dimension);
                        for (int i = start; i < end; i++) {
                            if (!twoPartEntry[values[i]]) {
                                continue;
                            }
                            Expected expected = expectedFor(i, expectAll, expects, expectPalette);
                            BlockPos pos = new BlockPos(xs[i], ys[i], zs[i]);
                            if (expected != null && world.isBlockLoaded(pos)
                                && !expected.matches(world.getBlockState(pos))) {
                                pairConflicts.add(i);
                            }
                        }
                        return null;
                    });
                }
            }
            context.noteWriteProgress(0, count);
            final DeferredNeighbours deferred = (flags & 1) != 0 ? new DeferredNeighbours() : null;
            pairs.deferred = deferred;
            final java.util.Set<Integer> itemsBefore = DeferredNeighbours.itemsIn(context, dimension, dropChunks, false);
            final PhysicsHold hold = holdPhysics ? new PhysicsHold(extent, deferred != null, WorldHeight.server(dimension)) : null;
            JsonObject physics = null;
            // A cancel, a timeout or a throw between two batches leaves the earlier ones in the world;
            // what they changed still gets its undo point on the way out, after the held physics is
            // handed back (#219).
            boolean undoSaved = false;
            try {
            try {
            for (int from = 0; from < count; from += batch) {
                final int start = from;
                final int end = Math.min(count, from + batch);
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    TwoPartBlocks.Recorder undo = TwoPartBlocks.undo(world, recorder);
                    WriteDrops.Tally previousDrops = WriteDrops.count(drops);
                    try {
                    for (int i = start; i < end; i++) {
                        BlockPos at = new BlockPos(xs[i], ys[i], zs[i]);
                        try {
                            Entry entry = palette.get(values[i]);
                            if (entry.state == null) {
                                continue;
                            }
                            BlockPos pos = at;
                            if (!world.isBlockLoaded(pos)) {
                                tally.unloaded++;
                                continue;
                            }
                            IBlockState actual = world.getBlockState(pos);
                            Expected expected = expectedFor(i, expectAll, expects, expectPalette);
                            boolean conflict = twoPartEntry[values[i]] ? pairConflicts.contains(i)
                                : expected != null && !expected.matches(actual);
                            if (conflict) {
                                tally.conflict(pos, expected, actual);
                                continue;
                            }
                            if (skipTileEntities && world.getTileEntity(pos) != null) {
                                tally.skippedTileEntity++;
                                continue;
                            }
                            if (twoPartEntry[values[i]]) {
                                TwoPartBlocks.Outcome paired = pairs.write(world, pos, entry.state, null, undo);
                                if (paired == TwoPartBlocks.Outcome.WRITTEN) {
                                    tally.applied++;
                                    if (hold != null) {
                                        hold.changed(world, pos);
                                    }
                                }
                                else if (paired == TwoPartBlocks.Outcome.UNCHANGED) {
                                    tally.unchanged++;
                                }
                                else if (paired == TwoPartBlocks.Outcome.DONE_BY_PARTNER) {
                                    tally.byPartner++;
                                }
                                else {
                                    tally.failed(pos, entry.id);
                                }
                                if (paired != TwoPartBlocks.Outcome.FAILED && entry.nbt != null) {
                                    // Recorded only where the pair was already right (#247): a pair this
                                    // call wrote is in the undo point with its data from before.
                                    TileEntityNbt.mergeRecorded(world, pos, entry.nbt,
                                        paired == TwoPartBlocks.Outcome.UNCHANGED ? recorder : null);
                                }
                                continue;
                            }
                            if (actual == entry.state && entry.nbt == null) {
                                tally.unchanged++;
                                continue;
                            }
                            UndoPoints.Before was = recorder == null ? null : recorder.capture(world, pos);
                            boolean changed = actual != entry.state
                                && BlockWriteFaults.set(world, pos, entry.state, flags, recorder, was, deferred);
                            if (actual != entry.state && !changed) {
                                tally.failed(pos, entry.id);
                                continue;
                            }
                            if (entry.nbt != null) {
                                TileEntityNbt.Outcome merged = TileEntityNbt.merge(world, pos, entry.nbt);
                                changed |= merged == TileEntityNbt.Outcome.APPLIED;
                                if (merged == TileEntityNbt.Outcome.NO_TILE_ENTITY) {
                                    tally.noTileEntity++;
                                }
                            }
                            if (changed) {
                                tally.applied++;
                                if (hold != null) {
                                    hold.changed(world, pos);
                                }
                                if (recorder != null) {
                                    recorder.record(pos, was, world.getBlockState(pos));
                                }
                            }
                            else {
                                tally.unchanged++;
                            }
                        }
                        catch (RuntimeException e) {
                            // A mod hook threw (#81): this cell is refused, the rest still go in.
                            Entry failed = palette.get(values[i]);
                            tally.failed(at, failed.id, BlockWriteFaults.reason(e, at, failed.id));
                        }
                    }
                    }
                    finally {
                        try {
                            if (deferred != null) {
                                deferred.flush(world);
                            }
                        }
                        finally {
                            WriteDrops.count(previousDrops);
                            // Before the world ticks again: the ticks this batch scheduled are where sand falls.
                            if (hold != null) {
                                hold.capture(world);
                            }
                        }
                    }
                    return null;
                });
                context.noteWriteProgress(end, count);
                if (count > batch) {
                    context.reportProgress(end, count, "Wrote " + end + " of " + count + " cells");
                }
            }
            }
            finally {
                if (hold != null) {
                    physics = hold.finish(context, dimension);
                }
            }
            tally.partners = pairs.partnersWritten;
            tally.oldHalves = pairs.oldPartnersCleared;
            JsonObject json = tally.toJson(dimension, count);
            pairs.report(json);
            json.addProperty("neighbourUpdates", flags == 3);
            if (deferred != null) {
                deferred.report(json);
            }
            if (physics != null) {
                json.add("physics", physics);
            }
            // Follow-ups from here on: the write has happened, and dropping these behind other callers'
            // work would fail the call before its undo point is saved (#133).
            int dropped = DeferredNeighbours.itemsDropped(context, dimension, dropChunks, itemsBefore);
            WriteDrops.add(json, drops, dropped);
            json.add("chunks", ServerChunkTools.describeChunks(context, dimension, chunks, outcome, true));
            ServerChunkTools.noteUngenerated(json);
            undoSaved = true;
            if (recorder != null) {
                ServerUndoTools.finish(context, recorder, "server_set_blocks", dimension, area, beforeImage, json, null);
            }
            return ToolResult.structured(json);
            }
            finally {
                if (!undoSaved) {
                    ServerUndoTools.finishInterrupted(context, recorder, "server_set_blocks", dimension, area,
                        beforeImage);
                }
            }
        });
    }

    /**
     * Adds a {@code [x0, y0, z0, x1, y1, z1]} box, corners either way round, to the chunks a call holds
     * and, in a server with Cubic Chunks, its cubes to {@code cubes} (#261).
     */
    static void addHeldBox(JsonArray box, Set<Long> chunks,
                           @Nullable com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.Builder cubes) {
        int x0 = box.get(0).getAsInt();
        int y0 = box.get(1).getAsInt();
        int z0 = box.get(2).getAsInt();
        int x1 = box.get(3).getAsInt();
        int y1 = box.get(4).getAsInt();
        int z1 = box.get(5).getAsInt();
        chunks.addAll(ChunkKeys.box(Math.min(x0, x1), Math.min(z0, z1), Math.max(x0, x1), Math.max(z0, z1)));
        if (cubes != null) {
            cubes.box(x0, y0, z0, x1, y1, z1);
        }
    }

    /**
     * The budget step a write takes before it asks for its chunks to be held; its other half is
     * {@link #chargeWritesInHold}, the first thing inside the hold.
     *
     * <p>An interactive call is only looked at here, and charged once the hold is admitted: charged
     * here, a call whose hold the governor then refused had written nothing and kept its cells spent
     * for a minute, so the retry it was told to make was refused by the budget instead (#219). The look
     * still refuses a call that is over the budget before any chunk is loaded for it. A job part is
     * charged here as before: it waits for the budget, for up to a minute, and must not sit on held
     * chunks while it does. A refused hold still costs a job its cells; the budget has no way to give
     * them back.
     *
     * @return null to go on, or the refusal to return
     */
    @Nullable
    static ToolResult chargeWritesBeforeHold(ToolContext context, long count) {
        return charge(context, count, context.pacesToBudgets());
    }

    /**
     * Runs a write's body with its chunks held, charging {@code cells} to the caller's budget in the
     * right order for who is calling ({@link #chargeWritesBeforeHold} first, by the caller of this), and
     * giving back what a job was charged when the hold was refused and the body never ran: its part
     * wrote nothing, and without the refund its next try waited out a minute for cells it never used.
     *
     * @param cells the cells charged before the hold; 0 or less for a dry run, which charges nothing
     */
    static ToolResult withChargedChunks(final ToolContext context, int dimension, Set<Long> chunks, final long cells,
                                        final ServerChunkTools.WithChunks<ToolResult> body) throws Exception {
        return withChargedChunks(context, dimension, chunks, null, cells, body);
    }

    /**
     * As above, and in a Cubic Chunks world with load: true the saved cubes {@code cubes} names too
     * (#252); null for none.
     */
    static ToolResult withChargedChunks(final ToolContext context, int dimension, Set<Long> chunks,
                                        @Nullable com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest cubes,
                                        final long cells, final ServerChunkTools.WithChunks<ToolResult> body)
        throws Exception {
        final boolean[] entered = {false};
        try {
            return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
                cubes, outcome -> {
                entered[0] = true;
                if (cells > 0L) {
                    ToolResult overBudgetNow = chargeWritesInHold(context, cells);
                    if (overBudgetNow != null) {
                        return overBudgetNow;
                    }
                }
                return body.run(outcome);
            });
        }
        finally {
            if (!entered[0] && cells > 0L && context.pacesToBudgets()) {
                synchronized (WRITE_BUDGET) {
                    WRITE_BUDGET.unrecord(ChunkLoadGovernor.holdCallerOf(context),
                        (int) Math.min(Integer.MAX_VALUE, cells));
                }
            }
        }
    }

    /** See {@link #chargeWritesBeforeHold}. Null to go on, or the refusal to return; nothing was written. */
    @Nullable
    static ToolResult chargeWritesInHold(ToolContext context, long count) {
        return context.pacesToBudgets() ? null : charge(context, count, true);
    }

    /**
     * Charges {@code count} cells to the caller's writes-per-minute budget.
     *
     * <p>A job part waits for the budget instead of being refused (#131), through its context, so a
     * pause or cancel lands within a second of the wait. An interactive call is refused at once.
     *
     * @return null if they fit, or the refusal to return, with busy.retryAfterMs
     */
    @Nullable
    static ToolResult chargeWrites(ToolContext context, long count) {
        return charge(context, count, true);
    }

    /** @param record false to answer whether the cells fit now without spending them */
    @Nullable
    private static ToolResult charge(ToolContext context, long count, boolean record) {
        // Per agent, as chunk holds are (#121): keyed on the endpoint alone, every agent behind the
        // orchestrator shared one budget, and one bulk write starved the rest.
        final String caller = ChunkLoadGovernor.holdCallerOf(context);
        final boolean paced = context.pacesToBudgets();
        int cells = (int) Math.min(Integer.MAX_VALUE, count);
        while (true) {
            long now = System.currentTimeMillis();
            int perMinute = McmcpConfig.getWriteCellsPerMinutePerCaller();
            long wait;
            synchronized (WRITE_BUDGET) {
                long used = WRITE_BUDGET.lastMinute(caller, now);
                if (WritePacing.fits(used, cells, perMinute, paced)) {
                    if (record) {
                        WRITE_BUDGET.record(caller, cells, now);
                    }
                    return null;
                }
                if (!paced) {
                    JsonObject busy = new JsonObject();
                    busy.addProperty("reason", "limit");
                    busy.addProperty("limit", "limits.writeCellsPerMinutePerCaller");
                    busy.addProperty("retryAfterMs", Math.max(1000L,
                        WRITE_BUDGET.millisUntilRoom(caller, now, Integer.MAX_VALUE, perMinute)));
                    JsonObject structured = new JsonObject();
                    structured.add("busy", busy);
                    return ToolResult.error(count + " more cells would pass the " + perMinute
                        + " a caller may write in a minute (limits.writeCellsPerMinutePerCaller). A job "
                        + "(server_job_submit) waits for the budget instead.").withStructured(structured);
                }
                wait = WRITE_BUDGET.millisUntilFits(caller, cells, now, perMinute);
            }
            context.awaitBudget(WritePacing.waitStep(wait), "Waiting for the write budget "
                + "(limits.writeCellsPerMinutePerCaller, " + perMinute + " a minute): " + cells + " cells fit in about "
                + Math.max(1L, (wait + 999L) / 1000L) + " s");
        }
    }

    @Nullable
    private static Expected expectedFor(int i, @Nullable Expected all, @Nullable int[] expects, List<Expected> palette) {
        if (expects != null && expects[i] >= 0) {
            return palette.get(expects[i]);
        }
        return all;
    }

    /** What a palette write did. Written on the game thread, read after the last batch. */
    private static final class PaletteTally {

        int applied;
        int unchanged;
        int conflicts;
        int skippedTileEntity;
        int unloaded;
        int failedCount;
        int noTileEntity;
        /** Second halves of a pair written by their first half's cell. */
        int byPartner;
        /** Second halves placed although the write did not list them. */
        int partners;
        /** Other doors' halves removed so a new pair could go in. */
        int oldHalves;
        final JsonArray conflictList = new JsonArray();
        final JsonArray failedList = new JsonArray();

        void conflict(BlockPos pos, Expected expected, IBlockState actual) {
            conflicts++;
            if (conflictList.size() < MAX_LISTED) {
                JsonObject item = new JsonObject();
                item.add("pos", GameJson.blockPos(pos));
                item.addProperty("expected", expected.id);
                item.addProperty("actual", ServerRegionTools.describe(Block.getStateId(actual)));
                conflictList.add(item);
            }
        }

        void failed(BlockPos pos, String id) {
            failed(pos, id, null);
        }

        void failed(BlockPos pos, String id, @Nullable String reason) {
            failedCount++;
            if (failedList.size() < MAX_LISTED) {
                JsonObject item = new JsonObject();
                item.add("pos", GameJson.blockPos(pos));
                item.addProperty("block", id);
                if (reason != null) {
                    item.addProperty("reason", reason);
                }
                failedList.add(item);
            }
        }

        JsonObject toJson(int dimension, int cells) {
            JsonObject json = new JsonObject();
            json.addProperty("dimension", dimension);
            json.addProperty("cells", cells);
            json.addProperty("attempted", cells);
            json.addProperty("applied", applied);
            json.addProperty("written", applied);
            json.addProperty("unchanged", unchanged);
            json.addProperty("conflicts", conflicts);
            json.addProperty("skippedTileEntity", skippedTileEntity);
            json.addProperty("unloaded", unloaded);
            json.addProperty("failed", failedCount);
            json.addProperty("refused", failedCount);
            if (noTileEntity > 0) {
                json.addProperty("nbtWithoutTileEntity", noTileEntity);
            }
            if (byPartner + partners + oldHalves > 0) {
                JsonObject pairs = new JsonObject();
                pairs.addProperty("byPartner", byPartner);
                pairs.addProperty("partnersAdded", partners);
                pairs.addProperty("oldHalvesCleared", oldHalves);
                json.add("pairs", pairs);
            }
            if (conflictList.size() > 0) {
                json.add("conflictList", conflictList);
            }
            if (failedList.size() > 0) {
                json.add("failedList", failedList);
            }
            return json;
        }
    }

    // ------------------------------------------------------------------
    // Many commands
    // ------------------------------------------------------------------

    private static void registerRunCommands() {
        McpRegistry.registerTool(McpTool.named("server_run_commands")
            .title("Run many commands")
            .description("Run a list of commands on the server in one call, in order, with a structured "
                + "result for each and nothing sent to chat. For a build made of hundreds of /setblock, "
                + "/fill or /blockdata commands, instead of sending them through a player's chat in groups. "
                + "Runs as asPlayer when given, else with the console's authority (through the companion: as "
                + "you). A /fill or /clone leaves an undo point; the whole call leaves one. Commands on "
                + "permissions.blockedCommands are refused before anything runs.\n\n"
                + "Commands only act on loaded chunks, so the chunks their coordinates name are loaded first "
                + "and released afterwards (relative coordinates resolve against the player, or world spawn "
                + "for the console); load: false skips that, and loadMargin grows what is loaded. When any "
                + "command fails, a top-level warning says how many, and how many wrote outside a loaded "
                + "chunk; one also quotes replies that said something was unloaded, success or not. A call "
                + "that runs past two minutes stops and returns nextIndex: call again from there.\n\n"
                + "To find out which command stalls the server, pass profile: {}. The result adds tickMs (the "
                + "worst tick the commands ran in), commandMs, slowestCommands, commandMs on each listed "
                + "result, and a stack sample of the commands (see game_cpu_sample).\n\n"
                + "For a mod command that reads its sender's own position (it takes no coordinates), give "
                + "at with asPlayer: the player is moved there for that command only and put back "
                + "(position, rotation, flying) in the same tick, even if it fails; movedFrom says where "
                + "from. at applies to every command, or per command as {command, at}.")
            .schema(JsonSchema.object()
                .array("commands", "The commands, with or without the leading slash: each a string, or "
                    + "{command, at} to run that one at its own position. At most 10,000.", commandItem())
                .property("at", atSchema("With asPlayer: run each command with the player moved here, and "
                    + "put them back after it. A command's own at wins."))
                .string("asPlayer", "Run as this connected player. Omit for console authority. Refused "
                    + "while another agent holds that player's lease (server_player_lease).")
                .string(ServerPlayerLeaseTools.LEASE_TOKEN, ServerPlayerLeaseTools.LEASE_TOKEN_DESCRIPTION)
                .bool("stopOnError", "Stop at the first command that does not succeed. Default false.")
                .bool("allResults", "List every command's result, not just the ones that failed. Default false.")
                .integer("maxOutputLines", "Output lines kept per listed command. Default 20, at most "
                    + CommandBatch.OutputCut.MAX_LINES + ", and " + CommandBatch.OutputCut.TOTAL_CHARS / 1024
                    + " KB across the call; a command with more says how many were dropped in outputTruncated.",
                    1, CommandBatch.OutputCut.MAX_LINES)
                .stringArray("filter", "Keep only output lines containing one of these texts (ignoring case), "
                    + "before maxOutputLines is applied; outputFiltered counts the rest. Every line is still "
                    + "read for 'unloaded'.")
                .bool("load", "Default true. Load the chunks the commands' coordinates name, and release them "
                    + "afterwards; false runs the commands on whatever is loaded. "
                    + "Vanilla build commands are read exactly; another mod's command by the shape of its "
                    + "numbers: two in a row an x z column, six a box, three a point.")
                .array("loadBoxes", "Also load these, for coordinates no command spells out: each "
                    + "[x0, z0, x1, z1], [x, z, radius], or [x0, y0, z0, x1, y1, z1], whose y a Cubic "
                    + "Chunks world loads the saved cubes of. Implies load.", Json.obj("type", "array"))
                .object("profile", CommandProfiling.DESCRIPTION, CommandProfiling.schema())
                .integer("loadMargin", "Blocks to grow every command's load box by on x and z, for a command "
                    + "whose effect reaches past the coordinates it names (one that builds around the column "
                    + "it is given). Default 0.", 0, CommandBatch.MAX_LOAD_MARGIN)
                .required("commands")
                .build())
            .serverOnly()
            .destructive()
            .handler(ServerBulkTools::runCommands)
            .build());
    }

    /** The schema of an {@code at}: a position, and optionally a rotation, for one command's player. */
    static JsonObject atSchema(String description) {
        return JsonSchema.object()
            .describe(description)
            .number("x", null, -CommandBatch.MAX_HORIZONTAL, CommandBatch.MAX_HORIZONTAL)
            .number("y", null)
            .number("z", null, -CommandBatch.MAX_HORIZONTAL, CommandBatch.MAX_HORIZONTAL)
            .number("yaw", "Degrees. Default: the player's own.", -360, 360)
            .number("pitch", "Degrees. Default: the player's own.", -90, 90)
            .required("x", "y", "z")
            .build();
    }

    /** An item of {@code commands}: a string, or {@code {command, at}}. */
    private static JsonObject commandItem() {
        JsonArray kinds = new JsonArray();
        kinds.add(Json.obj("type", "string"));
        kinds.add(JsonSchema.object()
            .string("command", null)
            .property("at", atSchema("Run this one with the player moved here."))
            .required("command")
            .build());
        return Json.obj("anyOf", kinds);
    }

    private static ToolResult runCommands(final ToolContext context) throws Exception {
        String denied = context.refusal(Capability.COMMANDS, McmcpConfig.isAllowCommands(),
            "Command execution is disabled by permissions.allowCommands in the MCMCP config.");
        if (denied != null) {
            return ToolResult.error(denied);
        }
        final List<CommandBatch.Entry> entries;
        try {
            double[] callAt = CommandBatch.parseAt(context.getArguments().get("at"), "at", WorldHeight.tallestServer());
            entries = CommandBatch.parse(Json.getArray(context.getArguments(), "commands"), callAt);
        }
        catch (IllegalArgumentException malformed) {
            return ToolResult.error(malformed.getMessage());
        }
        final List<String> commands = new ArrayList<>();
        for (CommandBatch.Entry entry : entries) {
            String fixed = CommandBatch.withModeBeforeTag(entry.command);
            commands.add(fixed != null ? fixed : entry.command);
        }
        if (commands.isEmpty()) {
            return ToolResult.error("'commands' is empty.");
        }
        if (commands.size() > 10_000) {
            return ToolResult.error(commands.size() + " commands is over the 10,000 one call runs. Split it.");
        }
        for (int i = 0; i < commands.size(); i++) {
            if (McmcpConfig.isCommandBlocked(commands.get(i))) {
                return ToolResult.error("Command " + i + " ('" + commands.get(i).split(" ")[0] + "') is on "
                    + "permissions.blockedCommands. Nothing was run.");
            }
        }
        final String asPlayer = context.getString("asPlayer", null);
        // Commands run as a player borrow that player; another agent's lease on them refuses the batch
        // before any of it runs (#217). The console borrows nobody.
        ToolResult leased = ServerPlayerLeaseTools.refusal(context, asPlayer);
        if (leased != null) {
            return leased;
        }
        final boolean stopOnError = context.getBoolean("stopOnError", false);
        final boolean allResults = context.getBoolean("allResults", false);
        List<String> filter = Json.getStringList(context.getArguments(), "filter");
        if (filter.isEmpty() && context.has("filter")) {
            // One text given bare rather than as a list.
            filter = java.util.Collections.singletonList(context.getString("filter", ""));
        }
        final CommandBatch.OutputCut maxOutputLines = new CommandBatch.OutputCut(
            Math.max(1, context.getInt("maxOutputLines", 20)), filter);
        final int loadMargin = context.getBoundedInt("loadMargin", 0, 0, CommandBatch.MAX_LOAD_MARGIN);
        if (CommandBatch.anyAt(entries) && (asPlayer == null || asPlayer.trim().isEmpty())) {
            return ToolResult.error("'at' moves the player the commands run as, so it needs asPlayer. The "
                + "console has no position to move: give the command its coordinates, or name a player.");
        }

        // The chunks the commands name, for load: true.
        final int[] base = context.onGameThread(() -> {
            MinecraftServer server = ServerThreadBridge.server();
            if (server == null) {
                throw new IllegalStateException("No Minecraft server is running");
            }
            if (asPlayer != null && !asPlayer.isEmpty()) {
                EntityPlayerMP player = server.getPlayerList().getPlayerByUsername(asPlayer);
                if (player == null) {
                    throw new IllegalStateException("No player named '" + asPlayer + "' is connected.");
                }
                BlockPos at = GameJson.blockPosOf(player);
                return new int[] {at.getX(), at.getY(), at.getZ(), player.dimension};
            }
            BlockPos spawn = server.getWorld(0).getSpawnPoint();
            return new int[] {spawn.getX(), spawn.getY(), spawn.getZ(), 0};
        });
        final Set<Long> chunks = new LinkedHashSet<>();
        // In a cubic world, the cubes of the boxes the commands name (#252), and of the loadBoxes that give a y (#261).
        final com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.Builder commandCubes =
            ServerChunkTools.cubeBuilder(true);
        final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(base[3]);
        int unread = 0;
        for (CommandBatch.Entry entry : entries) {
            // A command run at a position of its own resolves ~ against it, and its player stands
            // there: that chunk is loaded as a command's coordinates are (#127).
            int[] from = entry.at == null ? base : CommandBatch.blockOf(entry.at);
            List<int[]> boxes = new ArrayList<>(CommandTargets.loadBoxes(entry.command, from, height));
            if (boxes.isEmpty()) {
                unread++;
            }
            if (entry.at != null) {
                boxes.add(new int[] {from[0] - CommandTargets.MARGIN, from[1], from[2] - CommandTargets.MARGIN,
                    from[0] + CommandTargets.MARGIN, from[1], from[2] + CommandTargets.MARGIN});
            }
            for (int[] box : boxes) {
                int[] grown = CommandBatch.grow(box, loadMargin);
                chunks.addAll(ChunkKeys.box(grown[0], grown[2], grown[3], grown[5]));
                if (commandCubes != null) {
                    commandCubes.box(grown[0], grown[1], grown[2], grown[3], grown[4], grown[5]);
                }
            }
        }
        JsonArray extra = Json.getArray(context.getArguments(), "loadBoxes");
        if (extra != null) {
            for (com.google.gson.JsonElement element : extra) {
                int size = element.isJsonArray() ? element.getAsJsonArray().size() : 0;
                if (size != 3 && size != 4 && size != 6) {
                    return ToolResult.error("Each loadBoxes entry is [x0, z0, x1, z1], [x, z, radius] or "
                        + "[x0, y0, z0, x1, y1, z1]; got " + element + ".");
                }
                JsonArray box = element.getAsJsonArray();
                if (size == 6) {
                    addHeldBox(box, chunks, commandCubes);
                    continue;
                }
                int a = box.get(0).getAsInt();
                int b = box.get(1).getAsInt();
                if (box.size() == 3) {
                    int r = Math.max(0, Math.min(256, box.get(2).getAsInt()));
                    chunks.addAll(ChunkKeys.box(a - r, b - r, a + r, b + r));
                }
                else {
                    chunks.addAll(ChunkKeys.box(Math.min(a, box.get(2).getAsInt()), Math.min(b, box.get(3).getAsInt()),
                        Math.max(a, box.get(2).getAsInt()), Math.max(b, box.get(3).getAsInt())));
                }
            }
        }
        // On by default (#117): a /setblock into an unloaded chunk fails one line at a time, the batch
        // still returns, and two agents' scripts reported "applied" for rails and signs never written.
        final boolean load = context.getBoolean("load", true) || extra != null && extra.size() > 0;
        final int unreadCommands = unread;

        // The boxes are read from the commands' numbers, some of them guessed (an x z pair stands for a
        // whole column), and load is on by default: a batch whose guesses reach more cubes than one call may load
        // keeps the columns-only loading it had before, and its reply's note says no cubes were loaded.
        com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest commandRequest = ServerChunkTools.built(commandCubes);
        if (commandRequest != null && commandRequest.count(chunks) > McmcpConfig.getChunkMaxCubesPerCall()) {
            commandRequest = null;
        }
        return ServerChunkTools.withChunks(context, base[3], chunks, load, false, commandRequest,
            outcome -> {
            final CommandProfiling profiling = CommandProfiling.start(context);
            try {
                return runCommandsOnLoaded(context, commands, entries, asPlayer, stopOnError, allResults,
                    maxOutputLines, load, unreadCommands, outcome, profiling);
            }
            finally {
                if (profiling != null) {
                    profiling.stop();
                }
            }
        });
    }

    private static ToolResult runCommandsOnLoaded(final ToolContext context, final List<String> commands,
                                                  final List<CommandBatch.Entry> entries,
                                                  final String asPlayer, final boolean stopOnError,
                                                  final boolean allResults,
                                                  final CommandBatch.OutputCut maxOutputLines,
                                                  final boolean load, final int unreadCommands,
                                                  @Nullable final ChunkLoadGovernor.Outcome outcome,
                                                  @Nullable final CommandProfiling profiling) throws Exception {
        final long deadline = System.currentTimeMillis() + 120_000L;
        final UndoPoints.Recorder recorder = ServerUndoTools.start(context, false);
        final Object[] undo = new Object[3];
        // Succeeded, failed, and of the failures how many a mod cancelled.
        final int[] counts = new int[3];
        final JsonArray results = new JsonArray();
        // A slice's listed results, {item, lines, sender}, finished once its capture is done.
        final List<Object[]> pending = new ArrayList<>();
        final java.util.concurrent.CompletableFuture<?>[] sliceCapture = new java.util.concurrent.CompletableFuture<?>[1];
        final int[] next = {0};
        final int[] unloadedReplies = {0};
        final int[] outsideWorld = {0};
        final int[] movedCount = {0};
        final int[] unloadedSucceeded = {0};
        final List<String> unloadedLines = new ArrayList<>();
        final boolean[] stopped = {false};
        try {
        while (next[0] < commands.size() && !stopped[0]) {
            if (System.currentTimeMillis() > deadline || context.getCancellation().isCancelled()) {
                break;
            }
            // While profiling, a slow command is the one being looked for: wait it out, not 5 s.
            context.onGameThread(() -> {
                MinecraftServer server = ServerThreadBridge.server();
                ICommandSender origin = server;
                if (asPlayer != null && !asPlayer.isEmpty()) {
                    EntityPlayerMP player = server.getPlayerList().getPlayerByUsername(asPlayer);
                    if (player == null) {
                        throw new IllegalStateException("'" + asPlayer + "' left the server.");
                    }
                    origin = player;
                }
                // As the player itself where its connection allows, so commands that need their
                // sender to be a player work; each command's chat goes to its own sender (#64).
                PlayerChatCapture capture = origin instanceof EntityPlayerMP
                    ? PlayerChatCapture.attach((EntityPlayerMP) origin) : null;
                try {
                    // A slice of at most 25 ms of the tick, so a long list never holds one tick.
                    long sliceEnd = System.nanoTime() + 25_000_000L;
                    while (next[0] < commands.size() && System.nanoTime() < sliceEnd && !stopped[0]) {
                        int index = next[0]++;
                        String command = commands.get(index);
                        double[] at = entries.get(index).at;
                        CapturingCommandSender sender = new CapturingCommandSender(origin);
                        if (capture != null) {
                            capture.into(sender, CommandText.deliversToPlayer(command));
                        }
                        // Moved for this command only, and put back in the same task, whatever the
                        // command does: no tick sees the player at the borrowed position (#127). The
                        // move and the restore count in commandMs, as part of running it there.
                        long moveNanos = System.nanoTime();
                        PlayerAt moved = at == null ? null : PlayerAt.move((EntityPlayerMP) origin, at);
                        moveNanos = System.nanoTime() - moveNanos;
                        boolean restored = moved == null;
                        String restoreNote = null;
                        int value = 0;
                        boolean cancelled = false;
                        String thrown = null;
                        long tookNanos = 0L;
                        try {
                            CommandUndo.Snapshot snapshot = recorder == null ? null : CommandUndo.before(sender, command, recorder);
                            if (snapshot != null && undo[0] == null) {
                                undo[0] = snapshot.world.provider.getDimension();
                                undo[1] = snapshot.area();
                                undo[2] = undo[1] == null ? null : UndoPoints.drawArea(snapshot.world, (int[]) undo[1]);
                            }
                            long startedNanos = 0L;
                            if (profiling != null) {
                                profiling.begin();
                                startedNanos = System.nanoTime();
                            }
                            try {
                                CommandRunner.Outcome ran = CommandRunner.run(server, origin,
                                    capture != null ? origin : sender, command);
                                value = ran.result;
                                cancelled = ran.cancelled;
                            }
                            catch (RuntimeException e) {
                                value = 0;
                                thrown = String.valueOf(e.getMessage());
                            }
                            finally {
                                if (!restored) {
                                    restored = true;
                                    restoreNote = moved.restore();
                                }
                                if (profiling != null) {
                                    tookNanos = System.nanoTime() - startedNanos + moveNanos;
                                    profiling.end();
                                    profiling.record(index, command, tookNanos);
                                }
                            }
                            if (snapshot != null) {
                                snapshot.recordChanges(recorder);
                            }
                        }
                        finally {
                            // Put back even when the undo snapshot threw before the command ran.
                            if (!restored) {
                                restoreNote = moved.restore();
                            }
                            if (moved != null) {
                                movedCount[0]++;
                            }
                        }
                        boolean ok = value != 0 && !cancelled;
                        counts[ok ? 0 : 1]++;
                        if (cancelled) {
                            counts[2]++;
                        }
                        // Every reply is read for "unloaded", so a success that skipped its work is
                        // listed rather than counted (#106, #119); the rest are dropped below.
                        if (pending.size() < 10_000) {
                            JsonObject item = new JsonObject();
                            item.addProperty("i", index);
                            item.addProperty("succeeded", ok);
                            item.addProperty("result", value);
                            if (cancelled) {
                                item.addProperty("cancelled", true);
                            }
                            if (moved != null) {
                                item.add("movedFrom", moved.movedFrom());
                                if (restoreNote != null) {
                                    item.addProperty("restore", restoreNote);
                                }
                            }
                            if (profiling != null) {
                                item.addProperty("commandMs", DurationWindow.millis(tookNanos));
                            }
                            // A failure is reported to the sender both as an error and as output.
                            Set<String> unique = new LinkedHashSet<>();
                            if (cancelled) {
                                unique.add(CommandRunner.cancelledMessage(origin, capture != null));
                            }
                            if (thrown != null) {
                                unique.add(thrown);
                            }
                            // The output is added once the capture has it, after this slice.
                            pending.add(new Object[] {item, unique, sender});
                        }
                        if (!ok && stopOnError) {
                            stopped[0] = true;
                        }
                    }
                }
                finally {
                    if (capture != null) {
                        sliceCapture[0] = capture.detach();
                    }
                }
                return null;
            }, profiling == null ? 0L : CommandProfiling.GAME_THREAD_TIMEOUT_MILLIS);
            PlayerChatCapture.await(sliceCapture[0]);
            sliceCapture[0] = null;
            for (Object[] entry : pending) {
                JsonObject item = (JsonObject) entry[0];
                @SuppressWarnings("unchecked")
                Set<String> unique = (Set<String>) entry[1];
                CapturingCommandSender sender = (CapturingCommandSender) entry[2];
                Set<String> lines = new LinkedHashSet<>(unique);
                lines.addAll(sender.getErrors());
                lines.addAll(sender.getOutput());
                List<String> listed = new ArrayList<>(lines);
                boolean saysUnloaded = false;
                if (!item.get("succeeded").getAsBoolean()) {
                    for (String line : listed) {
                        if (line.toLowerCase(java.util.Locale.ROOT).contains("outside of the world")) {
                            outsideWorld[0]++;
                            break;
                        }
                    }
                }
                // Every reply is read for "unloaded", so a success that skipped its work is listed
                // and said at the top, with the lines quoted (#106, #119).
                for (String line : listed) {
                    if (CommandBatch.saysUnloaded(line)) {
                        if (!saysUnloaded && item.get("succeeded").getAsBoolean()) {
                            unloadedSucceeded[0]++;
                        }
                        saysUnloaded = true;
                        if (unloadedLines.size() < CommandBatch.QUOTED_LINES) {
                            unloadedLines.add("#" + item.get("i").getAsInt() + " " + line);
                        }
                    }
                }
                if (saysUnloaded) {
                    item.addProperty("saysUnloaded", true);
                    unloadedReplies[0]++;
                }
                else if (!allResults && item.get("succeeded").getAsBoolean() && !item.has("movedFrom")) {
                    continue;
                }
                if (!listed.isEmpty()) {
                    // Cut at five lines without a word, a builder's 18-line report read as a command that
                    // stopped after its first step (#103).
                    maxOutputLines.apply(item, listed);
                }
                if (results.size() < 2000) {
                    results.add(item);
                }
            }
            pending.clear();
            context.reportProgress(next[0], commands.size(), "Ran " + next[0] + " of " + commands.size());
        }
        }
        catch (RuntimeException interrupted) {
            // The commands already run are in the world: their undo point is saved before this goes on.
            if (undo[0] != null) {
                ServerUndoTools.finishInterrupted(context, recorder, "server_run_commands", (Integer) undo[0],
                    (int[]) undo[1], (BufferedImage) undo[2]);
            }
            throw interrupted;
        }
        JsonObject json = new JsonObject();
        json.addProperty("commands", commands.size());
        json.addProperty("ran", next[0]);
        json.addProperty("succeeded", counts[0]);
        json.addProperty("failed", counts[1]);
        if (counts[2] > 0) {
            json.addProperty("cancelled", counts[2]);
        }
        json.addProperty("ranAs", asPlayer == null ? "server console" : asPlayer);
        String ranAsWhy = com.micatechnologies.minecraft.mcmcp.companion.CompanionPolicy.ranAsSelfNote(
            context.getPrincipal(), asPlayer);
        if (ranAsWhy != null) {
            json.addProperty("ranAsWhy", ranAsWhy);
        }
        if (movedCount[0] > 0) {
            json.addProperty("moved", movedCount[0]);
        }
        if (next[0] < commands.size()) {
            json.addProperty("nextIndex", next[0]);
            json.addProperty("stopReason", stopped[0] ? "stopOnError" : "time limit for one call");
        }
        json.add("results", results);
        if (outcome != null) {
            json.add("chunks", outcome.toJson());
            if (unreadCommands > 0) {
                json.addProperty("noCoordinatesRead", unreadCommands);
            }
        }
        // Said at the top, not only per command: a script that checks the call returned saw a batch
        // with failures in it as applied (#117).
        List<String> warnings = new ArrayList<>();
        List<Integer> modeInserted = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (!entries.get(i).command.equals(commands.get(i))) {
                modeInserted.add(i);
            }
        }
        if (!modeInserted.isEmpty()) {
            warnings.add(CommandBatch.modeInsertedWarning(modeInserted));
        }
        if (counts[1] > 0) {
            warnings.add(counts[1] + " of " + next[0] + " command(s) failed; see results."
                + (outsideWorld[0] > 0 ? " " + outsideWorld[0] + " of them answered 'outside of the world', "
                    + "which vanilla says both for a y outside the world and for a chunk that is not loaded: check "
                    + "their y, and " + (load ? "for their chunks hold the area with server_keep_loaded or name "
                    + "it with loadBoxes" : "run them with load on") + "." : ""));
        }
        if (outsideWorld[0] > 0) {
            json.addProperty("outsideLoadedChunks", outsideWorld[0]);
            long ungenerated = outcome == null ? 0L : Json.getLong(outcome.toJson(), "ungenerated", 0L);
            if (ungenerated > 0) {
                warnings.add(ungenerated + " chunk(s) the commands name were never generated, and MCMCP does "
                    + "not generate terrain (see chunks.ungeneratedChunks): a player has to go there first.");
            }
        }
        if (unloadedReplies[0] > 0) {
            warnings.add(CommandBatch.unloadedWarning(unloadedReplies[0], unloadedSucceeded[0], unloadedLines, load));
        }
        maxOutputLines.describe(json, warnings);
        if (!warnings.isEmpty()) {
            json.addProperty("warning", String.join(" ", warnings));
        }
        if (recorder != null && undo[0] != null) {
            ServerUndoTools.finish(context, recorder, "server_run_commands", (Integer) undo[0], (int[]) undo[1],
                (BufferedImage) undo[2], json, null);
        }
        if (profiling != null) {
            profiling.finish(context, json);
        }
        return ToolResult.structured(json);
    }
}
