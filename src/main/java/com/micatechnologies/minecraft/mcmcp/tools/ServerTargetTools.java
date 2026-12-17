package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.BuildTarget;
import com.micatechnologies.minecraft.mcmcp.regions.CellKey;
import com.micatechnologies.minecraft.mcmcp.regions.CellOverlay;
import com.micatechnologies.minecraft.mcmcp.regions.SectionKey;
import com.micatechnologies.minecraft.mcmcp.regions.StateFilter;
import com.micatechnologies.minecraft.mcmcp.regions.TargetDiff;
import com.micatechnologies.minecraft.mcmcp.regions.TargetNbt;
import com.micatechnologies.minecraft.mcmcp.regions.TargetStore;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.command.CommandBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

/**
 * Build targets: what an area should be, kept by the server under a name, and the checks against them.
 *
 * <p>A builder's checks were Python: replay the generator into a map, read the box back, print the
 * differences. They were the second-largest share of its context, after running the generators
 * themselves (measured 2026-10-26). Here a write saves the target as it goes ({@code saveTarget} on
 * {@code server_apply_ops}), and {@code server_verify} answers with counts and a few samples.
 * {@code server_repair} rewrites only the cells that differ, through {@code server_apply_ops}, so a fix
 * never needs the ops sent again.
 */
public final class ServerTargetTools {

    private static final long SLICE_NANOS = 25_000_000L;
    /** Most cells one capture reads. */
    static final int MAX_CAPTURE_CELLS = 2_000_000;
    /** Most cells one accept takes, named or found by a verify. */
    static final int MAX_ACCEPT_CELLS = 100_000;
    /** Most differences a detail file lists. */
    private static final int MAX_DETAIL_LINES = 1_000_000;

    /** Most differing cells one verify returns inline; the rest are paged with detailOffset. */
    static final int MAX_INLINE_LINES = 2_000;

    /**
     * Most cells one repair writes: two of server_apply_ops' largest calls. The fixes are held as text
     * until they are written, and a target of millions of cells checked against a flattened site was
     * every one of them in the heap at once (#219). The rest are counted, and the next call takes them.
     */
    static final int MAX_REPAIR_FIXES = 100_000;

    private ServerTargetTools() {
    }

    /** The current world's targets. Worker thread or game thread. */
    static TargetStore store() {
        File root = DimensionManager.getCurrentSaveRootDirectory();
        if (root == null) {
            throw new IllegalStateException("No world is loaded.");
        }
        return new TargetStore(new File(root, TargetStore.FOLDER));
    }

    /**
     * Saves a replay's cells as a target layer.
     *
     * @param stateOf the state text for an overlay value
     * @return the layer's entry, for the reply
     */
    static JsonObject saveOverlay(String name, boolean replace, int dimension, CellOverlay overlay,
                                  IntFunction<String> stateOf) throws IOException {
        return saveOverlay(name, replace, dimension, overlay, stateOf, null, null);
    }

    /**
     * As above, adding the second half of each two-part block whose first half the ops place and whose
     * other cell they leave out: the block makes that half itself, and a target without it reported
     * every one as extra (#150).
     *
     * <p>A cell whose ops carried {@code {nbt}} keeps that data in the target (#238), so
     * {@code server_verify compareNbt} can check it and {@code server_repair} write it back. Only what
     * the ops gave is kept, never the whole tile entity: a target stays the size of what was asked for.
     *
     * @param stateAt the ops' state per cell value, or null to add no halves
     * @param tags    the tile-entity data the ops left per cell, or null
     */
    static JsonObject saveOverlay(String name, boolean replace, int dimension, CellOverlay overlay,
                                  IntFunction<String> stateOf, @Nullable IntFunction<IBlockState> stateAt,
                                  @Nullable Map<CellKey, NBTTagCompound> tags)
        throws IOException {
        final BuildTarget target = new BuildTarget(dimension);
        final List<Object[]> firstHalves = new ArrayList<>();
        final int[] tooLarge = {0};
        for (SectionKey key : overlay.sectionsBottomUp()) {
            overlay.visit(key, (x, y, z, value) -> {
                NBTTagCompound tag = tags == null || tags.isEmpty() ? null : tags.get(CellKey.of(x, y, z));
                byte[] nbt = tag == null || tag.isEmpty() ? null : TileEntityNbt.storedBytes(tag);
                if (nbt != null && nbt.length > TargetNbt.MAX_CELL_BYTES) {
                    tooLarge[0]++;
                    nbt = null;
                }
                target.put(x, y, z, stateOf.apply(value), false, nbt);
                IBlockState state = stateAt == null ? null : stateAt.apply(value);
                if (state != null && TwoPartBlocks.isTwoPart(state) && !TwoPartBlocks.isSecondHalf(state)) {
                    firstHalves.add(new Object[] {new BlockPos(x, y, z), state});
                }
            });
        }
        for (Object[] half : firstHalves) {
            BlockPos pos = (BlockPos) half[0];
            IBlockState state = (IBlockState) half[1];
            BlockPos other = TwoPartBlocks.partnerPos(state, pos);
            String there = target.get(other.getX(), other.getY(), other.getZ());
            if (WorldHeight.server(dimension).contains(other.getY()) && (there == null || there.startsWith("minecraft:air"))) {
                target.put(other.getX(), other.getY(), other.getZ(), TwoPartBlocks.derivedSecondHalf(state).toString());
            }
        }
        JsonObject json = store().save(name, target, replace, System.currentTimeMillis()).toJson();
        if (target.hasNbt()) {
            json.addProperty("nbtCells", target.nbtCells());
        }
        if (tooLarge[0] > 0) {
            json.addProperty("nbtTooLarge", tooLarge[0]);
        }
        return json;
    }

    public static void register() {
        registerTarget();
        registerVerify();
        registerRepair();
    }

    // ------------------------------------------------------------------
    // server_target
    // ------------------------------------------------------------------

    private static void registerTarget() {
        McpRegistry.registerTool(McpTool.named("server_target")
            .title("Manage build targets")
            .description("Build targets are what an area should be, kept by the server under a name. A write "
                + "saves one with server_apply_ops' saveTarget. Names are layered with '/': 'tower/structure', "
                + "'tower/fitout-l3', 'tower/life'; 'tower/*' means every layer under it, merged in the order "
                + "they were created, later layers winning per cell. op 'list' (default) lists them; 'info' "
                + "describes a name or pattern; 'capture' saves the live blocks of a box as a layer (\"this is "
                + "right\"); 'protect' does the same but marks the cells must-stay-as-is (a hand edit): "
                + "server_verify reports them apart and server_repair never writes them; 'accept' captures "
                + "many live cells into a layer in one call, from 'cells' ([[x,y,z],...]) and/or 'fromVerify' "
                + "(the cells of 'source', default this name, that differ from the world, narrowed by "
                + "'filter' {want, is} id patterns such as {want: 'csm:kiddesmoke*'}): \"these differences are "
                + "right\". With nbt (id patterns), capture, protect and accept also keep matching cells' "
                + "tile-entity data, for server_verify's compareNbt. capture, protect and accept write no block, so "
                + "a paused server still takes them "
                + "(unless load is set); 'delete' removes a name or pattern. 'defaults' shows this world's verify defaults, or with 'rules' "
                + "({ignore, compare, sameAs, ignoreFor}) replaces them: a modpack's runtime state set once, "
                + "e.g. {ignoreFor: {'csm:*': ['state']}}.")
            .schema(ServerChunkTools.loadArgument(JsonSchema.object()
                .enumeration("op", "What to do. Default list.", "list", "info", "capture", "protect", "accept",
                    "delete", "defaults")
                .property("cells", described("array", "accept: live cells to capture, each [x, y, z]. At most "
                    + MAX_ACCEPT_CELLS + "."))
                .bool("fromVerify", "accept: capture the cells of 'source' that server_verify would report as "
                    + "differing (protected cells are left), narrowed by 'filter'.")
                .string("source", "accept with fromVerify: the target or pattern to compare with the world. "
                    + "Defaults to name.")
                .property("filter", described("object", "accept with fromVerify: {want, is}, block-id patterns "
                    + "('*' any run) for what the target wanted and what the world holds, e.g. "
                    + "{want: 'csm:kiddesmoke*', is: 'csm:kiddesmoke*'}. Either may be left out."))
                .string("name", "Target name, or a pattern ending '/*' for info and delete.")
                .integer("x", "capture/protect: X of one corner.")
                .integer("y", "capture/protect: Y of one corner.")
                .integer("z", "capture/protect: Z of one corner.")
                .integer("toX", "X of the opposite corner. Defaults to x.")
                .integer("toY", "Y of the opposite corner. Defaults to y.")
                .integer("toZ", "Z of the opposite corner. Defaults to z.")
                .integer("dimension", "Dimension id. Defaults to 0.")
                .bool("skipAir", "capture/protect: leave air cells out (don't care) instead of wanting them clear.")
                .bool("replace", "capture/protect: start the layer over instead of merging into it.")
                .property("nbt", patternList("capture/protect/accept: also keep the tile-entity data of cells whose "
                    + "block matches one of these id patterns ('*' any run), e.g. ['chiselsandbits:*'], for "
                    + "server_verify's compareNbt. Up to " + TargetNbt.MAX_CELL_BYTES / 1024 + " KB a cell and "
                    + TargetNbt.MAX_CAPTURE_BYTES / (1024 * 1024) + " MB a call; cells past that are kept "
                    + "without it, and counted."))
                .property("rules", Json.obj("type", "object")))
                .build())
            .serverOnly()
            .idempotent()
            .handler(ServerTargetTools::target)
            .build());
    }

    private static ToolResult target(ToolContext context) throws Exception {
        String op = context.getString("op", "list");
        String name = TargetStore.normalise(context.getString("name", null));
        TargetStore store = store();
        switch (op) {
            case "list": {
                JsonArray layers = new JsonArray();
                for (TargetStore.Entry entry : store.list()) {
                    layers.add(entry.toJson());
                }
                return ToolResult.structured(Json.obj("targets", layers));
            }
            case "info": {
                if (name == null) {
                    return ToolResult.error("info needs a name or pattern.");
                }
                BuildTarget union = store.union(name);
                if (union == null) {
                    return ToolResult.error(unknown(store, name));
                }
                JsonObject json = new JsonObject();
                json.addProperty("target", name);
                JsonArray layers = new JsonArray();
                for (TargetStore.Entry entry : store.resolve(name)) {
                    layers.add(entry.name);
                }
                json.add("layers", layers);
                json.addProperty("dimension", union.dimension());
                json.addProperty("cells", union.cells());
                json.addProperty("states", union.palette().size());
                if (union.hasNbt()) {
                    json.addProperty("nbtCells", union.nbtCells());
                }
                int[] bounds = union.bounds();
                if (bounds != null) {
                    JsonObject box = Json.obj("from", ints(bounds[0], bounds[1], bounds[2]));
                    box.add("to", ints(bounds[3], bounds[4], bounds[5]));
                    json.add("bounds", box);
                }
                return ToolResult.structured(json);
            }
            case "delete": {
                if (name == null) {
                    return ToolResult.error("delete needs a name or pattern.");
                }
                List<String> deleted = store.delete(name);
                if (deleted.isEmpty()) {
                    return ToolResult.error(unknown(store, name));
                }
                return ToolResult.structured(Json.obj("deleted", Json.arrayOfStrings(deleted)));
            }
            case "defaults": {
                JsonObject rules = Json.getObject(context.getArguments(), "rules");
                if (rules != null) {
                    store.writeDefaults(rules);
                }
                return ToolResult.structured(Json.obj("defaults", store.readDefaults()));
            }
            case "capture":
            case "protect":
                return capture(context, name, "protect".equals(op));
            case "accept":
                return accept(context, name, store);
            default:
                return ToolResult.error("op is one of list, info, capture, protect, accept, delete, defaults.");
        }
    }

    private static ToolResult capture(final ToolContext context, final String name, final boolean protect)
        throws Exception {
        String bad = name == null ? "capture and protect need a name." : TargetStore.checkName(name);
        if (bad != null) {
            return ToolResult.error(bad);
        }
        final int x1 = context.requireInt("x");
        final int y1 = context.requireInt("y");
        final int z1 = context.requireInt("z");
        final int minX = Math.min(x1, context.getInt("toX", x1));
        final int maxX = Math.max(x1, context.getInt("toX", x1));
        final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(context.getInt("dimension", 0));
        final int minY = Math.max(height.min, Math.min(y1, context.getInt("toY", y1)));
        final int maxY = Math.min(height.max, Math.max(y1, context.getInt("toY", y1)));
        final int minZ = Math.min(z1, context.getInt("toZ", z1));
        final int maxZ = Math.max(z1, context.getInt("toZ", z1));
        long cells = (long) (maxX - minX + 1) * Math.max(0, maxY - minY + 1) * (maxZ - minZ + 1);
        if (cells > MAX_CAPTURE_CELLS) {
            return ToolResult.error("That box is " + cells + " cells; a capture takes at most " + MAX_CAPTURE_CELLS
                + ". Capture it in parts under the same name: they merge.");
        }
        final int dimension = context.getInt("dimension", 0);
        final boolean skipAir = context.getBoolean("skipAir", false);
        final boolean replace = context.getBoolean("replace", false);
        final TargetNbt.Selector keepNbt;
        try {
            keepNbt = TargetNbt.parseSelector(context.getArguments().get("nbt"), "nbt", false);
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage() + " Nothing was saved.");
        }
        final long[] nbtCounts = new long[3];
        final Set<Long> chunks = ChunkKeys.box(minX, minZ, maxX, maxZ);
        // In a cubic world, load: true loads the captured box's cubes (#252).
        return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
            ServerChunkTools.cubesOfBox(context, minY, maxY), outcome -> {
            final BuildTarget target = new BuildTarget(dimension);
            final long[] unloaded = {0L};
            final int[] cursor = {minY, minX};  // y, x: a column row at a time
            while (cursor[0] <= maxY) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    long started = System.nanoTime();
                    while (cursor[0] <= maxY && System.nanoTime() - started < SLICE_NANOS) {
                        for (int z = minZ; z <= maxZ; z++) {
                            pos.setPos(cursor[1], cursor[0], z);
                            if (!world.isBlockLoaded(pos)) {
                                unloaded[0]++;
                                continue;
                            }
                            String state = canonical(world.getBlockState(pos));
                            if (skipAir && "minecraft:air".equals(state)) {
                                continue;
                            }
                            target.put(cursor[1], cursor[0], z, state, protect,
                                capturedNbt(world, pos, state, keepNbt, nbtCounts));
                        }
                        if (++cursor[1] > maxX) {
                            cursor[1] = minX;
                            cursor[0]++;
                        }
                    }
                    return null;
                });
            }
            TargetStore.Entry entry;
            try {
                entry = store().save(name, target, replace, System.currentTimeMillis());
            }
            catch (IOException | RuntimeException e) {
                return saveFailed(name, e);
            }
            JsonObject json = entry.toJson();
            json.addProperty("targetSaved", true);
            json.addProperty("captured", target.cells());
            json.addProperty("protected", protect);
            reportCapturedNbt(json, keepNbt, nbtCounts);
            if (unloaded[0] > 0) {
                json.addProperty("unloaded", unloaded[0]);
                json.addProperty("note", unloaded[0] + " cells were in unloaded chunks and were left out. Pass "
                    + "load: true to read them.");
            }
            return ToolResult.structured(json);
        });
    }

    /** The error for a layer that could not be saved: what failed, by class and cause, and that nothing else did. */
    private static ToolResult saveFailed(String name, Exception failure) {
        return ToolResult.error("The target '" + name + "' was not saved: " + TargetStore.describeFailure(failure)
            + ". Nothing in the world changed; the call can be repeated.")
            .withStructured(Json.obj("targetSaved", new com.google.gson.JsonPrimitive(false)));
    }

    /**
     * {@code accept}: captures many live cells into a layer in one call, the cells named and/or those a
     * verify against {@code source} would report as differing (#237). Never writes a block.
     */
    private static ToolResult accept(final ToolContext context, final String name, final TargetStore store)
        throws Exception {
        String bad = name == null ? "accept needs a name." : TargetStore.checkName(name);
        if (bad != null) {
            return ToolResult.error(bad);
        }
        final List<int[]> cells = new ArrayList<>();
        JsonElement raw = context.getArguments().get("cells");
        if (raw != null && !raw.isJsonNull()) {
            if (!raw.isJsonArray()) {
                return ToolResult.error("'cells' is a list of [x, y, z] cells.");
            }
            if (raw.getAsJsonArray().size() > MAX_ACCEPT_CELLS) {
                return ToolResult.error("'cells' takes at most " + MAX_ACCEPT_CELLS + " cells; it had "
                    + raw.getAsJsonArray().size() + ". Accept them in parts: they merge.");
            }
            for (JsonElement item : raw.getAsJsonArray()) {
                if (!item.isJsonArray() || item.getAsJsonArray().size() != 3) {
                    return ToolResult.error("'cells' is a list of [x, y, z] cells; got " + Json.write(item) + ".");
                }
                JsonArray c = item.getAsJsonArray();
                try {
                    int y = c.get(1).getAsInt();
                    com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(context.getInt("dimension", 0));
                    if (!height.contains(y)) {
                        return ToolResult.error("y must be " + height.describe() + "; got " + y + ".");
                    }
                    cells.add(new int[] {c.get(0).getAsInt(), y, c.get(2).getAsInt()});
                }
                catch (RuntimeException e) {
                    return ToolResult.error("'cells' is a list of [x, y, z] whole numbers; got " + Json.write(item) + ".");
                }
            }
        }
        final boolean fromVerify = context.getBoolean("fromVerify", false);
        if (cells.isEmpty() && !fromVerify) {
            return ToolResult.error("accept needs 'cells' ([[x,y,z],...]), 'fromVerify': true, or both.");
        }
        final TargetNbt.Selector keepNbt;
        try {
            keepNbt = TargetNbt.parseSelector(context.getArguments().get("nbt"), "nbt", false);
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage() + " Nothing was saved.");
        }
        final long[] nbtCounts = new long[3];
        JsonObject filterArgs = Json.getObject(context.getArguments(), "filter");
        final StateFilter filter = filterArgs == null ? new StateFilter(null, null)
            : new StateFilter(Json.getString(filterArgs, "want", null), Json.getString(filterArgs, "is", null));
        BuildTarget compared = null;
        if (fromVerify) {
            String sourceName = TargetStore.normalise(context.getString("source", name));
            compared = store.union(sourceName);
            if (compared == null) {
                return ToolResult.error(unknown(store, sourceName));
            }
        }
        final BuildTarget source = compared;
        final int dimension = source != null ? source.dimension() : context.getInt("dimension", 0);
        if (source != null && context.has("dimension") && context.getInt("dimension", 0) != dimension) {
            return ToolResult.error("'" + context.getString("source", name) + "' is in dimension " + dimension
                + "; 'dimension' says " + context.getInt("dimension", 0) + ".");
        }
        final Set<Long> chunks = new LinkedHashSet<>();
        // In a cubic world, load: true loads the cubes of the cells and of the source's sections (#252).
        final com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.Builder targetCubes =
            ServerChunkTools.cubeBuilder(context);
        for (int[] c : cells) {
            chunks.add(ChunkKeys.of(c[0] >> 4, c[2] >> 4));
            if (targetCubes != null) {
                targetCubes.cell(c[0], c[1], c[2]);
            }
        }
        final List<SectionKey> keys = source == null ? new ArrayList<SectionKey>() : source.sectionKeys();
        for (SectionKey key : keys) {
            int[] chunk = BuildTarget.chunkOf(key);
            chunks.add(ChunkKeys.of(chunk[0], chunk[1]));
        }
        if (targetCubes != null) {
            targetCubes.sections(keys);
        }
        final TargetDiff diff = source == null ? null : new TargetDiff(normaliser(context, store), 0,
            new ArrayList<int[]>()).ignoringBlocks(ignoredBlocks(store.readDefaults(), context.getArguments()));
        return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
            ServerChunkTools.built(targetCubes), outcome -> {
            final BuildTarget accepted = new BuildTarget(dimension);
            final long[] unloaded = {0L};
            final long[] overCap = {0L};
            final int[] cellCursor = {0};
            while (cellCursor[0] < cells.size()) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    long started = System.nanoTime();
                    while (cellCursor[0] < cells.size() && System.nanoTime() - started < SLICE_NANOS) {
                        int[] c = cells.get(cellCursor[0]++);
                        pos.setPos(c[0], c[1], c[2]);
                        if (!world.isBlockLoaded(pos)) {
                            unloaded[0]++;
                            continue;
                        }
                        String state = canonical(world.getBlockState(pos));
                        accepted.put(c[0], c[1], c[2], state, false, capturedNbt(world, pos, state, keepNbt, nbtCounts));
                    }
                    return null;
                });
            }
            final Map<String, String> wanted = new HashMap<>();
            final int[] sectionCursor = {0};
            while (source != null && sectionCursor[0] < keys.size()) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    long started = System.nanoTime();
                    while (sectionCursor[0] < keys.size() && System.nanoTime() - started < SLICE_NANOS) {
                        source.forEachCellIn(keys.get(sectionCursor[0]++), (x, y, z, rawWant, protect) -> {
                            pos.setPos(x, y, z);
                            String want = canonical(rawWant, wanted);
                            String live = liveText(world, pos, want, source);
                            TargetDiff.Kind kind = diff.add(x, y, z, want, protect, live);
                            if (kind == null || kind == TargetDiff.Kind.MATCH || kind == TargetDiff.Kind.UNLOADED
                                || kind == TargetDiff.Kind.PROTECTED_CHANGED || !filter.accepts(want, live)) {
                                return;
                            }
                            if (accepted.cells() >= MAX_ACCEPT_CELLS) {
                                overCap[0]++;
                                return;
                            }
                            accepted.put(x, y, z, live, false, capturedNbt(world, pos, live, keepNbt, nbtCounts));
                        });
                    }
                    return null;
                });
                if (keys.size() > 8) {
                    context.reportProgress(sectionCursor[0], keys.size(), "Checked " + sectionCursor[0] + " of "
                        + keys.size() + " sections");
                }
            }
            JsonObject json;
            if (accepted.cells() == 0) {
                json = new JsonObject();
                json.addProperty("name", name);
                json.addProperty("targetSaved", false);
                json.addProperty("note", "No cell was accepted, so the layer was left as it is.");
            }
            else {
                TargetStore.Entry entry;
                try {
                    entry = store.save(name, accepted, false, System.currentTimeMillis());
                }
                catch (IOException | RuntimeException e) {
                    return saveFailed(name, e);
                }
                json = entry.toJson();
                json.addProperty("targetSaved", true);
            }
            json.addProperty("accepted", accepted.cells());
            reportCapturedNbt(json, keepNbt, nbtCounts);
            if (unloaded[0] > 0) {
                json.addProperty("unloaded", unloaded[0]);
                json.addProperty("note", unloaded[0] + " cells were in unloaded chunks and were left out. Pass "
                    + "load: true to read them.");
            }
            if (overCap[0] > 0) {
                json.addProperty("truncated", true);
                json.addProperty("notAccepted", overCap[0]);
                json.addProperty("note", "One call accepts at most " + MAX_ACCEPT_CELLS + " cells from a verify; "
                    + "call again for the rest: accepted cells no longer differ.");
            }
            return ToolResult.structured(json);
        });
    }

    // ------------------------------------------------------------------
    // server_verify and server_repair
    // ------------------------------------------------------------------

    private static JsonSchema checkArguments(JsonSchema schema) {
        return ServerChunkTools.loadArgument(schema
            .string("target", "A target name, or a pattern ending '/*' to check the union of its layers.")
            .property("skipBoxes", described("array", "Boxes not checked at all, each "
                + "[x1, y1, z1, x2, y2, z2]: a lift shaft whose cab moves, a room left for later."))
            .array("ignore", "More block-state properties to ignore everywhere, on top of the defaults (open, "
                + "powered, lit, power, triggered, enabled, leaf decay, snowy, fluid level). Properties a block "
                + "does not store (fence connections, stair shape) are never compared. An entry with ':' is a "
                + "block id or pattern instead ('csm:firealarm*'): a cell wanting or holding it is not compared.",
                Json.obj("type", "string"))
            .array("compare", "Default-ignored properties to compare after all, e.g. ['open'].",
                Json.obj("type", "string"))
            .property("ignoreFor", described("object", "Properties to ignore for some blocks only, {pattern: "
                + "[props]}, '*' matching any run: {'csm:*': ['state']}. Added to this world's defaults "
                + "(server_target op 'defaults')."))
            .property("sameAs", described("object", "More block ids to treat as equal, "
                + "{id: id}. Defaults already equate csm:lightupair and snow_layer with air, and lit/powered block "
                + "swaps (lit_redstone_lamp...) with their unlit forms; grass counts as dirt under a block that "
                + "stops light."))
            .property("compareNbt", patternList("Also compare tile-entity data, for cells whose wanted block matches "
                + "one of these id patterns (['*'] for all) and that the target keeps data for: what ops with "
                + "{nbt} saved, or a capture with 'nbt'. Each key kept must hold the same value in the tile entity "
                + "(x, y, z and id are never compared; keys the target does not keep are not either). Reported "
                + "apart in 'nbt', not in differ; repair rewrites such cells' data too.")));
    }

    private static void registerVerify() {
        McpRegistry.registerTool(McpTool.named("server_verify")
            .title("Check a build against its target")
            .description("Compare the world with a build target (see server_target) and answer with counts: "
                + "matching, differ, and per kind (wrongBlock, wrongState, missing = air where a block is wanted, "
                + "extra = a block where air is wanted, protectedChanged, unloaded) a few samples each. Runtime "
                + "changes are not differences: doors opened, lamps lit, fences joined, leaves decaying (see "
                + "'ignore'). The upper half of a two-part block whose lower half the target wants is not "
                + "extra. detail: 'inline' lists every difference (paged), 'file' writes them to a file on the "
                + "server. compareNbt also checks tile-entity data the target keeps (Chisels & Bits voxels, sign "
                + "text), reported apart in 'nbt'. Fix what differs with server_repair, without re-sending ops.")
            .schema(checkArguments(JsonSchema.object())
                .integer("samples", "Samples per kind. Default 5.", 0, 2000)
                .enumeration("detail", "'file' writes every difference to a file on the server; 'inline' "
                    + "returns them in the reply as 'x y z kind want is' lines, " + MAX_INLINE_LINES
                    + " a call, paged with detailOffset.", "summary", "file", "inline")
                .integer("detailOffset", "detail 'inline': differing cells to pass over first, from the "
                    + "previous reply's nextDetailOffset.", 0, Integer.MAX_VALUE)
                .enumeration("groupBy", "'ids': add byIds, [want id, is id, count] per pair, most first: "
                    + "usually enough to tell additions from damage.", "ids")
                .required("target")
                .build())
            .serverOnly()
            .readOnly()
            .handler(context -> check(context, false))
            .build());
    }

    private static void registerRepair() {
        McpRegistry.registerTool(McpTool.named("server_repair")
            .title("Repair a build from its target")
            .description("Rewrite the cells that differ from a build target (see server_target) to what the "
                + "target wants, through server_apply_ops: undo points, the write budget and two-part pairing as "
                + "for any write. Protected cells are never written; neither are cells matching after the "
                + "ignore rules (an open door stays open). A cell the target keeps tile-entity data for is written "
                + "with it; with compareNbt, a cell whose block is right and whose data is not is rewritten too. "
                + "dryRun counts what it would write. At most "
                + MAX_REPAIR_FIXES + " cells a call: when repair.truncated is set, call again. Needs "
                + "permissions.allowWorldEdits.")
            .schema(checkArguments(JsonSchema.object())
                .bool("dryRun", "Count what would be written; write nothing.")
                .required("target")
                .build())
            .serverOnly()
            .destructive()
            .idempotent()
            .handler(context -> check(context, true))
            .build());
    }

    /** The built-in rules, then this world's defaults file, then the call's own arguments. */
    static TargetDiff.Normaliser normaliser(ToolContext context, TargetStore store) {
        return apply(apply(TargetDiff.Normaliser.defaults(), store.readDefaults()), context.getArguments());
    }

    private static TargetDiff.Normaliser apply(TargetDiff.Normaliser base, JsonObject rules) {
        Set<String> ignore = new HashSet<>(Json.getStringList(rules, "ignore"));
        Set<String> compare = new HashSet<>(Json.getStringList(rules, "compare"));
        Map<String, String> same = new HashMap<>();
        JsonObject sameAs = Json.getObject(rules, "sameAs");
        if (sameAs != null) {
            for (Map.Entry<String, JsonElement> entry : sameAs.entrySet()) {
                if (entry.getValue().isJsonPrimitive()) {
                    same.put(entry.getKey(), entry.getValue().getAsString());
                }
            }
        }
        Map<String, Set<String>> ignoreFor = new HashMap<>();
        JsonObject forBlocks = Json.getObject(rules, "ignoreFor");
        if (forBlocks != null) {
            for (Map.Entry<String, JsonElement> entry : forBlocks.entrySet()) {
                ignoreFor.put(entry.getKey(), new HashSet<>(Json.getStringList(forBlocks, entry.getKey())));
            }
        }
        return base.with(ignore, same, ignoreFor).without(compare);
    }

    /**
     * A state as its block stores it: through the metadata round trip, which drops what the block does
     * not store (fence connections, stair shape, a railing's slope) and keeps all it does. Game thread.
     */
    static String canonical(IBlockState state) {
        try {
            Block block = state.getBlock();
            return block.getStateFromMeta(block.getMetaFromState(state)).toString();
        }
        catch (RuntimeException e) {
            return state.toString();
        }
    }

    /** A target's wanted state text, canonical as {@link #canonical(IBlockState)}. Game thread; cached. */
    static String canonical(String want, Map<String, String> cache) {
        String known = cache.get(want);
        if (known != null) {
            return known;
        }
        String result = want;
        try {
            int open = want.indexOf('[');
            Block block = BlockIds.resolve(open < 0 ? want : want.substring(0, open));
            if (block != null) {
                IBlockState state = open < 0 || !want.endsWith("]") ? block.getDefaultState()
                    : CommandBase.convertArgToBlockState(block, want.substring(open + 1, want.length() - 1));
                result = canonical(state);
            }
        }
        catch (Exception e) {
            // Not a state this game knows: compared as written.
        }
        cache.put(want, result);
        return result;
    }

    /** The block patterns in the defaults' and the call's 'ignore': the entries with ':' in them. */
    static List<String> ignoredBlocks(JsonObject defaults, JsonObject arguments) {
        List<String> patterns = new ArrayList<>();
        for (JsonObject rules : new JsonObject[] {defaults, arguments}) {
            for (String entry : Json.getStringList(rules, "ignore")) {
                if (entry.indexOf(':') > 0) {
                    patterns.add(entry);
                }
            }
        }
        return patterns;
    }

    /**
     * Whether a cell the target wants as air holds the second half of a two-part block whose first half
     * the target does want: furniture whose top the block placed itself, so it was never in the ops a
     * target was saved from (#150). Repair would otherwise break it in half. Game thread.
     *
     * @return null when the first half's chunk is not loaded, so it cannot be told
     */
    @Nullable
    private static Boolean upperHalfOfWanted(WorldServer world, BlockPos pos, IBlockState live, String want,
                                             BuildTarget target) {
        if (!want.startsWith("minecraft:air") || !TwoPartBlocks.isTwoPart(live) || !TwoPartBlocks.isSecondHalf(live)) {
            return false;
        }
        BlockPos base = TwoPartBlocks.partnerPos(live, pos);
        String baseWant = target.get(base.getX(), base.getY(), base.getZ());
        if (baseWant == null) {
            return false;
        }
        // A bed's other half can be over a chunk border, in a chunk that is not loaded, and reading it
        // there loads or generates the chunk (#219). Not known, then, rather than "no": as "no" a
        // repair would write air over half a bed whose foot it could not see.
        if (!world.isBlockLoaded(base)) {
            return null;
        }
        if (world.getBlockState(base).getBlock() != live.getBlock()) {
            return false;
        }
        int open = baseWant.indexOf('[');
        String baseId = open < 0 ? baseWant : baseWant.substring(0, open);
        return String.valueOf(live.getBlock().getRegistryName()).equals(baseId);
    }

    /**
     * Whether a dirt cell where grass is wanted is grass that vanilla turned to dirt: under a block that
     * stops light. Anywhere else it is a missing sod, and a real difference. Game thread.
     */
    private static boolean grassTurnedToDirt(WorldServer world, BlockPos pos, String want, String live) {
        if (!want.startsWith("minecraft:grass") || !live.startsWith("minecraft:dirt") || !live.contains("variant=dirt")) {
            return false;
        }
        BlockPos up = pos.up();
        return world.getBlockState(up).getLightOpacity(world, up) > 2;
    }

    /**
     * What a cell holds, as a check compares it to {@code want}: canonical, with vanilla's own changes
     * (grass gone to dirt, the top of a wanted two-part block) taken as the wanted state. Null when the
     * cell is in an unloaded chunk, or its other half is. Game thread.
     */
    @Nullable
    private static String liveText(WorldServer world, BlockPos pos, String want, BuildTarget target) {
        IBlockState liveState = world.isBlockLoaded(pos) ? world.getBlockState(pos) : null;
        String live = liveState == null ? null : canonical(liveState);
        if (live != null && grassTurnedToDirt(world, pos, want, live)) {
            live = want;
        }
        if (live != null) {
            Boolean upper = upperHalfOfWanted(world, pos, liveState, want, target);
            if (upper == null) {
                // Counted as unloaded, which a repair leaves alone.
                live = null;
            }
            else if (upper) {
                live = want;
            }
        }
        return live;
    }

    @Nullable
    private static List<int[]> skipBoxes(ToolContext context) {
        List<int[]> boxes = new ArrayList<>();
        JsonElement raw = context.getArguments().get("skipBoxes");
        if (raw == null || raw.isJsonNull()) {
            return boxes;
        }
        if (!raw.isJsonArray()) {
            return null;
        }
        for (JsonElement item : raw.getAsJsonArray()) {
            if (!item.isJsonArray() || item.getAsJsonArray().size() != 6) {
                return null;
            }
            int[] v = new int[6];
            for (int i = 0; i < 6; i++) {
                v[i] = item.getAsJsonArray().get(i).getAsInt();
            }
            boxes.add(new int[] {Math.min(v[0], v[3]), Math.min(v[1], v[4]), Math.min(v[2], v[5]),
                Math.max(v[0], v[3]), Math.max(v[1], v[4]), Math.max(v[2], v[5])});
        }
        return boxes;
    }

    private static ToolResult check(final ToolContext context, final boolean repair) throws Exception {
        final String name = TargetStore.normalise(context.getString("target", ""));
        final TargetStore store = store();
        final BuildTarget target = store.union(name);
        if (target == null) {
            return ToolResult.error(unknown(store, name));
        }
        final List<int[]> skip = skipBoxes(context);
        if (skip == null) {
            return ToolResult.error("'skipBoxes' is a list of [x1, y1, z1, x2, y2, z2] boxes.");
        }
        final int samples = repair ? 3 : context.getBoundedInt("samples", 5, 0, 2000);
        final String detailMode = repair ? "summary" : context.getString("detail", "summary");
        final boolean toFile = "file".equals(detailMode);
        final boolean inline = "inline".equals(detailMode);
        final int detailOffset = Math.max(0, context.getInt("detailOffset", 0));
        final long[] differing = {0L};
        final TargetDiff diff = new TargetDiff(normaliser(context, store), samples, skip)
            .ignoringBlocks(ignoredBlocks(store.readDefaults(), context.getArguments()));
        if (!repair && "ids".equals(context.getString("groupBy", null))) {
            diff.groupingByIds();
        }
        final TargetNbt.Selector compareNbt;
        try {
            compareNbt = TargetNbt.parseSelector(context.getArguments().get("compareNbt"), "compareNbt", true);
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        final NbtCheck nbtCheck = new NbtCheck(samples);
        final Map<String, String> wanted = new HashMap<>();
        final int dimension = target.dimension();
        final List<String> fixes = new ArrayList<>();
        // Every cell a repair would write, of which 'fixes' keeps the first MAX_REPAIR_FIXES.
        final long[] fixable = {0L};
        // Characters of tile-entity data the fixes carry: they are held as text until written.
        final long[] fixChars = {0L};
        // Of the fixes, those that rewrite only a cell's tile-entity data (blockdata).
        final long[] dataFixes = {0L};
        final List<String> detail = new ArrayList<>();

        Set<Long> chunks = new LinkedHashSet<>();
        for (SectionKey key : target.sectionKeys()) {
            int[] chunk = BuildTarget.chunkOf(key);
            chunks.add(ChunkKeys.of(chunk[0], chunk[1]));
        }
        // In a cubic world, load: true loads the target's own sections, one cube each (#252).
        final com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.Builder sectionCubes =
            ServerChunkTools.cubeBuilder(context);
        if (sectionCubes != null) {
            sectionCubes.sections(target.sectionKeys());
        }
        return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
            ServerChunkTools.built(sectionCubes), outcome -> {
            final List<SectionKey> keys = target.sectionKeys();
            final int[] cursor = {0};
            while (cursor[0] < keys.size()) {
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    long started = System.nanoTime();
                    while (cursor[0] < keys.size() && System.nanoTime() - started < SLICE_NANOS) {
                        target.forEachCellIn(keys.get(cursor[0]++), (x, y, z, rawWant, protect) -> {
                            pos.setPos(x, y, z);
                            String want = canonical(rawWant, wanted);
                            String live = liveText(world, pos, want, target);
                            TargetDiff.Kind kind = diff.add(x, y, z, want, protect, live);
                            if (kind == null || kind == TargetDiff.Kind.UNLOADED) {
                                return;
                            }
                            byte[] keptNbt = target.hasNbt() ? target.nbt(x, y, z) : null;
                            if (kind == TargetDiff.Kind.MATCH) {
                                // The block is right; with compareNbt, so must its data be (#238).
                                if (compareNbt != null && keptNbt != null && !protect && compareNbt.accepts(want)
                                    && nbtCheck.differs(world, pos, want, keptNbt) && repair) {
                                    fixable[0]++;
                                    if (addDataFix(fixes, fixChars, x, y, z, keptNbt)) {
                                        dataFixes[0]++;
                                    }
                                }
                                return;
                            }
                            if (repair && kind != TargetDiff.Kind.PROTECTED_CHANGED) {
                                fixable[0]++;
                                // A block rewritten without the data the target keeps for it would be a
                                // blank one: a Chisels & Bits block with no voxels.
                                addFix(fixes, fixChars, x, y, z, rawWant, keptNbt);
                            }
                            long index = differing[0]++;
                            if (toFile && detail.size() < MAX_DETAIL_LINES) {
                                detail.add(x + " " + y + " " + z + " " + kind.key + " want " + want + " is " + live);
                            }
                            if (inline && index >= detailOffset && detail.size() < MAX_INLINE_LINES) {
                                detail.add(x + " " + y + " " + z + " " + kind.key + " " + want + " " + live);
                            }
                        });
                    }
                    return null;
                });
                if (keys.size() > 8) {
                    context.reportProgress(cursor[0], keys.size(), "Checked " + cursor[0] + " of " + keys.size()
                        + " sections");
                }
            }

            JsonObject json = new JsonObject();
            json.addProperty("target", name);
            json.addProperty("cells", target.cells());
            for (Map.Entry<String, JsonElement> entry : diff.toJson().entrySet()) {
                json.add(entry.getKey(), entry.getValue());
            }
            if (toFile && !detail.isEmpty()) {
                json.addProperty("detailFile", writeDetail(name, detail));
            }
            if (inline) {
                json.add("detail", Json.arrayOfStrings(detail));
                long next = (long) detailOffset + detail.size();
                if (next < differing[0]) {
                    json.addProperty("nextDetailOffset", next);
                }
            }
            if (compareNbt != null) {
                json.add("nbt", nbtCheck.toJson(target));
            }
            if (repair) {
                JsonObject repaired = repairCells(context, dimension, fixes, fixable[0]);
                if (dataFixes[0] > 0) {
                    // Cells whose block was right and whose data only is rewritten, by blockdata: not in
                    // written, which counts blocks; in nbtApplied once merged.
                    repaired.addProperty("nbtOnly", dataFixes[0]);
                }
                json.add("repair", repaired);
            }
            return ToolResult.structured(json);
        });
    }

    /** Most characters of tile-entity data one repair's fixes carry, held as text until written. */
    static final long MAX_REPAIR_NBT_CHARS = 16L * 1024 * 1024;

    /**
     * Adds a repair's fix for one cell, with the tile-entity data the target keeps for it, while the
     * call's share of fixes and of their data lasts. A cell left out is still counted in {@code fixable},
     * so the reply says to call again.
     */
    private static void addFix(List<String> fixes, long[] fixChars, int x, int y, int z, String rawWant,
                               @Nullable byte[] keptNbt) {
        if (fixes.size() >= MAX_REPAIR_FIXES || fixChars[0] > MAX_REPAIR_NBT_CHARS) {
            return;
        }
        String line = setblock(x, y, z, rawWant);
        String snbt = snbtOf(keptNbt);
        if (snbt != null) {
            fixChars[0] += snbt.length();
            line = line + " " + snbt;
        }
        fixes.add(line);
    }

    /**
     * Adds a repair's fix for a cell whose block is right and whose tile-entity data is not: a
     * {@code blockdata}, which merges the data and leaves the block alone. A {@code setblock} would put
     * back the target's exact state too, undoing what the ignore rules let stand (a lit furnace).
     *
     * @return whether it was added
     */
    private static boolean addDataFix(List<String> fixes, long[] fixChars, int x, int y, int z, byte[] keptNbt) {
        if (fixes.size() >= MAX_REPAIR_FIXES || fixChars[0] > MAX_REPAIR_NBT_CHARS) {
            return false;
        }
        String snbt = snbtOf(keptNbt);
        if (snbt == null) {
            return false;
        }
        fixChars[0] += snbt.length();
        fixes.add("blockdata " + x + " " + y + " " + z + " " + snbt);
        return true;
    }

    /** Kept tile-entity data as an op's SNBT, or null when there is none or it cannot be read. */
    @Nullable
    private static String snbtOf(@Nullable byte[] keptNbt) {
        if (keptNbt == null) {
            return null;
        }
        try {
            return TileEntityNbt.fromStored(keptNbt).toString();
        }
        catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code compareNbt}'s side of a check: the tile-entity data a target keeps, against the tile entity
     * in the world. Counts and a few samples, positions and key names only, never values: a Chisels &amp;
     * Bits tag is kilobytes. Game thread.
     */
    private static final class NbtCheck {
        private final int samplesWanted;
        private long compared;
        private long differing;
        private final JsonArray samples = new JsonArray();
        /** Stored data parsed once: the target shares one array between cells with the same data. */
        private final Map<byte[], Map<String, Object>> parsed = new java.util.IdentityHashMap<>();

        NbtCheck(int samplesWanted) {
            this.samplesWanted = samplesWanted;
        }

        /** Whether the cell's tile entity lacks what the target keeps for it. The chunk is loaded. */
        boolean differs(WorldServer world, BlockPos pos, String want, byte[] kept) {
            compared++;
            List<String> keys;
            try {
                Map<String, Object> stored = parsed.get(kept);
                if (stored == null) {
                    stored = TargetNbt.read(kept);
                    parsed.put(kept, stored);
                }
                byte[] live = TileEntityNbt.liveBytes(world, pos.toImmutable());
                keys = TargetNbt.differences(stored, live == null ? null : TargetNbt.read(live),
                    TargetNbt.MAX_KEYS_LISTED);
            }
            catch (IOException | RuntimeException e) {
                keys = Collections.singletonList("~unreadable");
            }
            if (keys.isEmpty()) {
                return false;
            }
            differing++;
            if (samples.size() < samplesWanted) {
                JsonObject sample = new JsonObject();
                sample.add("at", ints(pos.getX(), pos.getY(), pos.getZ()));
                int open = want.indexOf('[');
                sample.addProperty("block", open < 0 ? want : want.substring(0, open));
                sample.add("keys", Json.arrayOfStrings(keys));
                samples.add(sample);
            }
            return true;
        }

        JsonObject toJson(BuildTarget target) {
            JsonObject json = new JsonObject();
            json.addProperty("compared", compared);
            json.addProperty("differ", differing);
            if (samples.size() > 0) {
                json.add("samples", samples);
            }
            if (!target.hasNbt()) {
                json.addProperty("note", "This target keeps no tile-entity data, so none was compared. Save it with "
                    + "server_apply_ops saveTarget from ops carrying {nbt}, or capture it with server_target's 'nbt'.");
            }
            return json;
        }
    }

    /** {@code setblock x y z id [state]}: the exact state the target wants. */
    static String setblock(int x, int y, int z, String state) {
        int open = state.indexOf('[');
        if (open < 0 || !state.endsWith("]")) {
            return "setblock " + x + " " + y + " " + z + " " + state;
        }
        return "setblock " + x + " " + y + " " + z + " " + state.substring(0, open) + " "
            + state.substring(open + 1, state.length() - 1);
    }

    /**
     * Writes the fixes through server_apply_ops, in calls it accepts.
     *
     * @param fixable every cell that differs and may be written, which is more than {@code fixes} when
     *                the call's share of them ({@link #MAX_REPAIR_FIXES}) was reached
     */
    private static JsonObject repairCells(ToolContext context, int dimension, List<String> fixes, long fixable)
        throws Exception {
        JsonObject totals = new JsonObject();
        boolean dryRun = context.getBoolean("dryRun", false);
        totals.addProperty("cells", fixable);
        if (fixable > fixes.size()) {
            totals.addProperty("truncated", true);
            totals.addProperty("notAttempted", fixable - fixes.size());
            totals.addProperty("note", "One call repairs at most " + MAX_REPAIR_FIXES + " cells, carrying at most "
                + MAX_REPAIR_NBT_CHARS / (1024 * 1024) + "M characters of tile-entity data: this one took "
                + fixes.size() + " of " + fixable + ". Call again for the rest; cells already right are not "
                + "written twice.");
        }
        if (fixes.isEmpty()) {
            return totals;
        }
        McpTool apply = McpRegistry.tool("server_apply_ops", McmcpSide.SERVER);
        if (apply == null) {
            totals.addProperty("error", "server_apply_ops is not available.");
            return totals;
        }
        int batch = Math.max(1, Math.min(50_000, com.micatechnologies.minecraft.mcmcp.McmcpConfig.getMaxWriteCells()));
        long written = 0L;
        long unchanged = 0L;
        long refused = 0L;
        long nbtDiffered = 0L;
        long nbtApplied = 0L;
        List<String> errors = new ArrayList<>();
        JsonArray undoPoints = new JsonArray();
        for (int from = 0; from < fixes.size(); from += batch) {
            List<String> slice = fixes.subList(from, Math.min(fixes.size(), from + batch));
            JsonObject args = new JsonObject();
            args.add("ops", Json.arrayOfStrings(slice));
            args.addProperty("dimension", dimension);
            args.addProperty("dryRun", dryRun);
            args.addProperty("load", context.getBoolean("load", false));
            ToolResult result = apply.call(context.forPart(args, from, fixes.size(), "repair"));
            if (result.isError()) {
                errors.add(String.valueOf(result.getText()));
                break;
            }
            JsonObject part = result.getStructuredContent();
            written += Json.getLong(part, dryRun ? "wouldWrite" : "written", 0L);
            unchanged += Json.getLong(part, "unchanged", 0L);
            refused += Json.getLong(part, "refused", 0L);
            nbtDiffered += Json.getLong(part, "nbtDiffered", 0L);
            nbtApplied += Json.getLong(Json.getObject(part, "nbt"), "applied", 0L);
            if (part != null && part.has("undoPoint")) {
                undoPoints.add(part.get("undoPoint"));
            }
        }
        totals.addProperty(dryRun ? "wouldWrite" : "written", written);
        totals.addProperty("unchanged", unchanged);
        if (nbtDiffered > 0) {
            // Inside written: the block was right, its tile-entity data was not.
            totals.addProperty("nbtDiffered", nbtDiffered);
        }
        if (nbtApplied > 0) {
            totals.addProperty("nbtApplied", nbtApplied);
        }
        if (refused > 0) {
            totals.addProperty("refused", refused);
        }
        if (undoPoints.size() > 0) {
            totals.add("undoPoints", undoPoints);
        }
        if (!errors.isEmpty()) {
            totals.addProperty("error", errors.get(0));
        }
        return totals;
    }

    private static String writeDetail(String name, List<String> lines) throws IOException {
        File root = DimensionManager.getCurrentSaveRootDirectory();
        if (root == null) {
            throw new IOException("No world is loaded.");
        }
        File folder = new File(root, TargetStore.FOLDER + File.separator + "reports");
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IOException("could not create " + folder);
        }
        File file = new File(folder, name.replace("/*", "").replace('/', '_') + "-" + System.currentTimeMillis()
            + ".txt");
        Files.write(file.toPath(), lines, StandardCharsets.UTF_8);
        return file.getAbsolutePath();
    }

    private static String unknown(TargetStore store, String name) {
        List<String> names = new ArrayList<>();
        for (TargetStore.Entry entry : store.list()) {
            names.add(entry.name);
        }
        Collections.sort(names);
        return "No target '" + name + "' in this world." + (names.isEmpty()
            ? " None has been saved yet: pass saveTarget to server_apply_ops, or capture one with server_target."
            : " Saved: " + String.join(", ", names.size() > 30 ? names.subList(0, 30) : names) + ".");
    }

    /** An array of block-id patterns, its bound published. */
    private static JsonObject patternList(String description) {
        JsonObject property = described("array", description);
        property.add("items", Json.obj("type", "string"));
        property.addProperty("maxItems", TargetNbt.MAX_PATTERNS);
        return property;
    }

    /**
     * The tile-entity data to keep for a captured cell, or null. Game thread; the caller has checked
     * the cell's chunk is loaded.
     *
     * @param counts cells kept with data, cells whose data was too large or over the call's budget, and
     *               bytes kept so far
     */
    @Nullable
    private static byte[] capturedNbt(WorldServer world, BlockPos pos, String state,
                                      @Nullable TargetNbt.Selector selector, long[] counts) {
        if (selector == null || !selector.accepts(state)) {
            return null;
        }
        byte[] bytes = TileEntityNbt.liveBytes(world, pos.toImmutable());
        if (bytes == null) {
            return null;
        }
        if (bytes.length > TargetNbt.MAX_CELL_BYTES || counts[2] + bytes.length > TargetNbt.MAX_CAPTURE_BYTES) {
            counts[1]++;
            return null;
        }
        counts[0]++;
        counts[2] += bytes.length;
        return bytes;
    }

    /** What a capture says about the tile-entity data it kept. */
    private static void reportCapturedNbt(JsonObject json, @Nullable TargetNbt.Selector selector, long[] counts) {
        if (selector == null) {
            return;
        }
        json.addProperty("nbtCells", counts[0]);
        if (counts[1] > 0) {
            json.addProperty("nbtNotKept", counts[1]);
            json.addProperty("nbtNote", counts[1] + " matching cells were kept without their tile-entity data: over "
                + TargetNbt.MAX_CELL_BYTES / 1024 + " KB a cell, or " + TargetNbt.MAX_CAPTURE_BYTES / (1024 * 1024)
                + " MB a call. Capture a smaller box.");
        }
    }

    private static JsonObject described(String type, String description) {
        JsonObject property = Json.obj("type", type);
        property.addProperty("description", description);
        return property;
    }

    private static JsonArray ints(int... values) {
        JsonArray array = new JsonArray();
        for (int value : values) {
            array.add(value);
        }
        return array;
    }
}
