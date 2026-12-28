package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;

/**
 * {@code server_undo}, and the bookkeeping the write tools share to leave undo points behind. See
 * {@link UndoPoints} for what an undo point is and why.
 */
public final class ServerUndoTools {

    /** The most changed blocks a restore's refusal names; the count beyond this stays exact. */
    private static final int MAX_LISTED_CONFLICTS = 5;

    private ServerUndoTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_undo")
            .title("Undo a block write")
            .description("List the undo points block writes left, or put one back.\n\n"
                + "Each server_set_blocks call records what every block it changed was before "
                + "(server_set_block too, when undo.recordSingleBlockWrites is on). op 'list' "
                + "shows them newest first, with the tool, time, block count and area. op 'restore' "
                + "puts the old blocks and their tile-entity data back. It refuses when any of those "
                + "blocks has changed since the write, naming where, unless 'force' is true. A "
                + "restore leaves an undo point of its own, so it can be undone too. server_set_biomes "
                + "leaves points of kind 'biomes', restored the same way. server_import_regions and "
                + "server_regen_chunks leave backups of kind 'regions' (ids 'r...'): a restore imports the "
                + "chunks back whole, leaving a backup of its own; chunks the import created are left.\n\n"
                + "Each writer (a companion player, or an agent connection) keeps its own newest "
                + "undo.maxUndoPoints, so other agents' writes do not push yours out; op 'list' filters "
                + "with by ('me', or part of a writer's name), since (epoch ms) and a box (x, z, toX, toZ).")
            .schema(JsonSchema.object()
                .enumeration("op", "What to do. Defaults to 'list'.", "list", "restore")
                .string("id", "restore: the undo point's id, as op 'list' gives it, e.g. 'u1791392863587'.")
                .bool("force", "restore: put the blocks back even where they have changed since.")
                .integer("limit", "list: most points returned. Default 20.", 1, 200)
                .string("by", "list: only points by this writer: 'me', or part of the 'by' name.")
                .number("since", "list: only points made at or after this time, epoch milliseconds.")
                .integer("x", "list: with z, toX, toZ, only points whose area meets this box.")
                .integer("z", "list: see x.")
                .integer("toX", "list: see x.")
                .integer("toZ", "list: see x.")
                .bool("load", "restore: load the point's chunks that are not loaded, and release them "
                    + "afterwards. Without it, a point whose area is not loaded is refused.")
                .enumeration("nearPlayers", "restore of a region backup ('r...' id): 'wait' (default) leaves a "
                    + "chunk with a player near as pending; 'replace' restores it under them.", "wait", "replace")
                .integer("waitSeconds", "restore of a region backup: how long to wait for players to leave "
                    + "before reporting chunks as pending. Default 60.", 0, 600)
                .build())
            .serverOnly()
            .destructive()
            .handler(ServerUndoTools::handle)
            .build());
    }

    private static ToolResult handle(ToolContext context) throws Exception {
        String op = context.getString("op", "list");
        File folder = context.onGameThread(() -> UndoPoints.folder(ServerWorldTools.requireWorld(0)));
        if ("list".equals(op)) {
            int limit = context.getBoundedInt("limit", 20, 1, 200);
            String owner = ownerOf(context);
            String by = context.getString("by", null);
            long since = (long) context.getDouble("since", 0.0D);
            int[] box = null;
            if (context.has("x") || context.has("z") || context.has("toX") || context.has("toZ")) {
                if (!context.has("x") || !context.has("z")) {
                    return ToolResult.error("An area filter needs x and z (and toX, toZ for a box).");
                }
                int x = context.requireInt("x");
                int z = context.requireInt("z");
                int toX = context.getInt("toX", x);
                int toZ = context.getInt("toZ", z);
                box = new int[] {Math.min(x, toX), Math.min(z, toZ), Math.max(x, toX), Math.max(z, toZ)};
            }
            List<JsonObject> points = new java.util.ArrayList<>(UndoPoints.list(folder));
            // Whole-chunk region imports' backups (#260): kind 'regions', in a folder of their own.
            List<JsonObject> regionBackups = ServerRegionImportTools.listBackups(folder.getParentFile());
            if (!regionBackups.isEmpty()) {
                points.addAll(regionBackups);
                points.sort((a, b) -> Long.compare(Json.getLong(b, "at", 0L), Json.getLong(a, "at", 0L)));
            }
            JsonArray array = new JsonArray();
            int matched = 0;
            for (JsonObject point : points) {
                if (!listed(point, owner, by, since, box)) {
                    continue;
                }
                matched++;
                if (array.size() < limit) {
                    point.addProperty("yours", owner.equals(Json.getString(point, UndoPoints.OWNER, "")));
                    array.add(point);
                }
            }
            JsonObject json = new JsonObject();
            json.addProperty("enabled", McmcpConfig.isUndoPointsEnabled());
            json.addProperty("total", points.size());
            if (by != null || since > 0L || box != null) {
                json.addProperty("matched", matched);
            }
            json.addProperty("keptPerWriter", McmcpConfig.getMaxUndoPoints());
            if (McmcpConfig.getMaxUndoPointsPerClient() > 0) {
                json.addProperty("keptPerClient", McmcpConfig.getMaxUndoPointsPerClient());
            }
            if (McmcpConfig.getMaxUndoPointsTotal() > 0) {
                json.addProperty("keptInWorld", McmcpConfig.getMaxUndoPointsTotal());
            }
            json.add("points", array);
            return ToolResult.structured(json);
        }
        if (!"restore".equals(op)) {
            return ToolResult.error("Unknown op '" + op + "'; use list or restore.");
        }
        String regionId = context.getString("id", null);
        if (ServerRegionImportTools.isRegionBackup(folder.getParentFile(), regionId)) {
            // A region import's backup (#260): restored by importing it back, under the import's own access
            // rules (the 'regions' class through the companion), not the block writes'.
            return ServerRegionImportTools.restoreBackup(context, regionId);
        }
        String denied = context.refusal(Capability.WORLD_EDITS, McmcpConfig.isAllowWorldEdits(),
            "Restoring writes to the world, which is disabled by "
                + "permissions.allowWorldEdits in the MCMCP config.");
        if (denied != null) {
            return ToolResult.error(denied);
        }
        String id = context.getString("id", null);
        JsonObject point = id == null ? null : UndoPoints.find(folder, id);
        if (point == null) {
            return ToolResult.error("There is no undo point '" + id + "' in this world. op 'list' "
                + "shows the ones there are.");
        }
        if (com.micatechnologies.minecraft.mcmcp.regions.BiomeWrite.UNDO_KIND.equals(Json.getString(point, "kind", null))) {
            // A biome write's point (#258): its own record, and its own chunks held, not its bounding box's.
            return ServerBiomeWriteTools.restorePoint(context, folder, point, context.getBoolean("force", false));
        }
        final File pointFolder = folder;
        final JsonObject found = point;
        JsonObject from = Json.getObject(point, "from");
        JsonObject to = Json.getObject(point, "to");
        if (from == null || to == null) {
            return restore(context, folder, point, context.getBoolean("force", false));
        }
        java.util.Set<Long> chunks = com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys.box(
            Json.getInt(from, "x", 0), Json.getInt(from, "z", 0), Json.getInt(to, "x", 0), Json.getInt(to, "z", 0));
        // In a cubic world, load: true loads the cubes of the point's box (#252).
        com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest pointCubes = from.has("y") && to.has("y")
            ? ServerChunkTools.cubesOfBox(context, Json.getInt(from, "y", 0), Json.getInt(to, "y", 0)) : null;
        return ServerChunkTools.withChunks(context, Json.getInt(point, "dimension", 0), chunks,
            context.getBoolean("load", false), false, pointCubes,
            outcome -> restore(context, pointFolder, found, context.getBoolean("force", false)));
    }

    private static ToolResult restore(ToolContext context, File folder, JsonObject point, boolean force)
        throws Exception {
        if (com.micatechnologies.minecraft.mcmcp.regions.BiomeWrite.UNDO_KIND.equals(Json.getString(point, "kind", null))) {
            return ServerBiomeWriteTools.restorePoint(context, folder, point, force);
        }
        final String id = Json.getString(point, "id", "");
        final int dimension = Json.getInt(point, "dimension", 0);
        final NBTTagCompound record = UndoPoints.read(folder, id);
        final int[] positions = record.getIntArray("positions");
        final int[] before = record.getIntArray("before");
        final int[] after = record.getIntArray("after");
        final int total = before.length;
        final int batch = McmcpConfig.getMaxBlockVolume();

        // What has changed since the write, read before anything is written.
        final JsonArray changedAt = new JsonArray();
        final int[] changed = {0};
        final int[] unloaded = {0};
        for (int from = 0; from < total; from += batch) {
            final int start = from;
            final int end = Math.min(total, from + batch);
            context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                IBlockState[] states = UndoPoints.resolveStates(record);
                for (int i = start; i < end; i++) {
                    BlockPos pos = new BlockPos(positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2]);
                    if (!world.isBlockLoaded(pos)) {
                        unloaded[0]++;
                        continue;
                    }
                    if (world.getBlockState(pos) != states[after[i]]) {
                        changed[0]++;
                        if (changedAt.size() < MAX_LISTED_CONFLICTS) {
                            changedAt.add(GameJson.blockPos(pos));
                        }
                    }
                }
                return null;
            });
        }
        if (unloaded[0] > 0) {
            // Restoring would load those chunks, or generate them. Hold the area first.
            return ToolResult.error(unloaded[0] + " of the " + total + " blocks this would put back are in "
                + "chunks that are not loaded, so nothing was restored. Hold the area with server_keep_loaded "
                + "(op 'list' gives this point's bounds) and restore again.");
        }
        if (changed[0] > 0 && !force) {
            return ToolResult.error(changed[0] + " of the " + total + " blocks this would put back "
                + "have changed since the write, for example at " + Json.write(changedAt) + ". "
                + "Restoring would overwrite that. Pass force: true to restore anyway.");
        }

        final int[] area = areaOf(point);
        final BufferedImage beforeImage = drawImage(context, dimension, area);
        final UndoPoints.Recorder recorder = start(context, false);
        final Map<Integer, NBTTagCompound> tileEntities = UndoPoints.tileEntities(record);
        final int[] failed = {0};
        final JsonArray failedAt = new JsonArray();
        final IBlockState[] states = context.onGameThread(() -> UndoPoints.resolveStates(record));
        boolean restored = false;
        try {
            WriteSlices.run(context, dimension, total, batch, (world, start, end, clock) -> {
                for (int i = start; i < end; i++) {
                    if (i > start && clock.up()) {
                        return i;
                    }
                    BlockPos pos = new BlockPos(positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2]);
                    // Asked again here, not only in the check above (#219): the server has ticked since,
                    // and a chunk that unloaded in between would be loaded, or generated, by the read
                    // and the write below.
                    if (!world.isBlockLoaded(pos)) {
                        unloaded[0]++;
                        continue;
                    }
                    UndoPoints.Before was = recorder == null ? null : recorder.capture(world, pos);
                    boolean wrote;
                    try {
                        wrote = BlockWriteFaults.set(world, pos, states[before[i]], 3, recorder, was);
                    }
                    catch (RuntimeException e) {
                        // A mod hook threw (#81): leave this cell, restore the rest.
                        failed[0]++;
                        if (failedAt.size() < 20) {
                            JsonObject item = GameJson.blockPos(pos);
                            item.addProperty("reason", BlockWriteFaults.reason(e, pos,
                                ServerRegionTools.describe(Block.getStateId(states[before[i]]))));
                            failedAt.add(item);
                        }
                        continue;
                    }
                    NBTTagCompound tileEntity = tileEntities.get(i);
                    // A cell the write left the block of and changed only the data of (an {nbt} or
                    // blockdata merge, a repair's data-only fix): its old tag is set back whole, so a
                    // field the write added is gone again. Elsewhere the old block is new again, and
                    // the merge fills its fresh tile entity as before.
                    TileEntityNbt.Outcome put = tileEntity == null ? TileEntityNbt.Outcome.UNCHANGED
                        : before[i] == after[i] ? TileEntityNbt.replace(world, pos, tileEntity)
                        : TileEntityNbt.merge(world, pos, tileEntity);
                    if (put == TileEntityNbt.Outcome.APPLIED) {
                        wrote = true;
                    }
                    if (recorder != null && wrote) {
                        recorder.record(pos, was, world.getBlockState(pos));
                    }
                }
                return end;
            }, null, null, null, done -> {
                if (done < total) {
                    context.reportProgress(done, total, "Restored " + done + " of " + total + " blocks");
                }
            });
            restored = true;
        }
        finally {
            // Stopped part way: what it did put back can itself be undone.
            if (!restored) {
                finishInterrupted(context, recorder, "server_undo", dimension, area, beforeImage);
            }
        }

        JsonObject json = new JsonObject();
        json.addProperty("restored", id);
        json.addProperty("blocks", total);
        json.addProperty("changedSince", changed[0]);
        json.addProperty("forced", force && changed[0] > 0);
        if (unloaded[0] > 0) {
            json.addProperty("unloaded", unloaded[0]);
            json.addProperty("unloadedNote", unloaded[0] + " of the blocks were not put back: their chunks "
                + "unloaded while the restore ran. Hold the area with server_keep_loaded and restore again "
                + "with force: true, since the blocks that were put back now count as changed.");
        }
        if (failed[0] > 0) {
            json.addProperty("failed", failed[0]);
            json.add("failedAt", failedAt);
        }
        if (recorder != null) {
            String undoneBy = finish(context, recorder, "server_undo", dimension, area, beforeImage, json, id);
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

    // ------------------------------------------------------------------
    // Shared with the write tools
    // ------------------------------------------------------------------

    /** The argument a bulk write takes to leave no undo point. */
    static final String SKIP_ARGUMENT = "undo";

    /** The schema text of {@link #SKIP_ARGUMENT}. */
    static final String SKIP_DESCRIPTION = "false leaves no undo point, for a writer that keeps its own "
        + "restore records. Default true. Ignored for a player's calls on a server, which always leave one.";

    /**
     * A recorder for a write about to happen, or null when this write leaves no undo point:
     * {@code undo.enableUndoPoints} off, or a single-block write without
     * {@code undo.recordSingleBlockWrites}.
     */
    @Nullable
    static UndoPoints.Recorder start(ToolContext context, boolean singleBlock) {
        if (context.isUndoRequired()) {
            return new UndoPoints.Recorder();
        }
        // A write a player makes through the companion always leaves a point, single block or not:
        // on a shared server it is the way back from a mistake and the record of who made it.
        if (context.getPrincipal().isCompanion()) {
            return new UndoPoints.Recorder();
        }
        if (!McmcpConfig.isUndoPointsEnabled()) {
            return null;
        }
        // A writer that keeps its own restore records can leave the point out (#254). Not a companion
        // player's, above: on a shared server the point is also the record of who wrote.
        if (context.has(SKIP_ARGUMENT) && !context.getBoolean(SKIP_ARGUMENT, true)) {
            return null;
        }
        if (singleBlock && !McmcpConfig.isUndoSingleBlockWrites()) {
            return null;
        }
        return new UndoPoints.Recorder();
    }

    /** A map of {@code area} as it is now, before a write, or null when there is no area to draw. */
    @Nullable
    static BufferedImage drawImage(ToolContext context, int dimension, @Nullable int[] area) {
        return drawImage(context, dimension, area, false);
    }

    /**
     * @param afterWrite whether the write has happened, so the picture is a follow-up
     *                   ({@link ToolContext#onGameThreadFollowUp}) and not dropped behind other callers
     */
    @Nullable
    private static BufferedImage drawImage(ToolContext context, int dimension, @Nullable int[] area,
                                           boolean afterWrite) {
        if (area == null) {
            return null;
        }
        java.util.concurrent.Callable<BufferedImage> draw =
            () -> UndoPoints.drawArea(ServerWorldTools.requireWorld(dimension), area);
        try {
            return afterWrite ? context.onGameThreadFollowUp(draw) : context.onGameThread(draw);
        }
        catch (RuntimeException e) {
            // A picture is a nicety; it must never cost the write.
            Mcmcp.LOGGER.debug("MCMCP could not draw an undo map", e);
            return null;
        }
    }

    /**
     * Saves what {@code recorder} holds as an undo point and names it in {@code result}. A failure is
     * reported in the result and logged, never thrown: the write it records has already happened.
     *
     * <p>Its game-thread steps are follow-ups ({@link ToolContext#onGameThreadFollowUp}): first in the
     * server's queue, and not dropped after the usual timeout, for a cancellation or for an emergency
     * stop. Behind three agents' looping 32-cubed fills, the capture waited out the timeout and was
     * dropped, and fills that had run were left with no undo point (#133).
     *
     * @return the new point's id, or null when nothing was recorded or it could not be saved
     */
    @Nullable
    static String finish(ToolContext context, UndoPoints.Recorder recorder, String tool, int dimension,
                         @Nullable int[] area, @Nullable BufferedImage beforeImage, JsonObject result,
                         @Nullable String undoes) {
        if (recorder.count() == 0) {
            return null;
        }
        return saveRecord(context, tool, dimension, recorder.count(), null, () -> {
            WorldServer world = ServerWorldTools.requireWorld(dimension);
            return new Object[] {UndoPoints.folder(world), recorder.toNbt(), recorder.bounds()};
        }, area, beforeImage, result, undoes);
    }

    /**
     * The tail every undo point shares, whatever it records: its id, its listing (who made it, which
     * the per-writer and per-client counts go by, #95 and #256), the save and the prune, and the note
     * in the write's result. A biome write's point ({@code server_set_biomes}) comes through here too.
     *
     * @param blocks the listing's block count
     * @param extra  more listing fields, such as a {@code kind}; null for none
     * @param take   on the game thread, as a follow-up: {folder, record NBT, bounds JSON or null}
     */
    @Nullable
    static String saveRecord(ToolContext context, String tool, int dimension, int blocks, @Nullable JsonObject extra,
                             java.util.concurrent.Callable<Object[]> take, @Nullable int[] area,
                             @Nullable BufferedImage beforeImage, JsonObject result, @Nullable String undoes) {
        final String id = UndoPoints.newId();
        try {
            Object[] taken = context.onGameThreadFollowUp(take);
            File folder = (File) taken[0];
            JsonObject meta = UndoPoints.meta(id, tool, dimension, blocks, (JsonObject) taken[2]);
            if (extra != null) {
                for (Map.Entry<String, com.google.gson.JsonElement> entry : extra.entrySet()) {
                    meta.add(entry.getKey(), entry.getValue());
                }
            }
            if (undoes != null) {
                meta.addProperty("undoes", undoes);
            }
            // Who made the write, on a server where several players' agents may be building. Each
            // owner keeps its own undo.maxUndoPoints, so one busy agent cannot evict another (#95).
            meta.addProperty(UndoPoints.OWNER, ownerOf(context));
            // The client program, which a script keeps from one run's connection to the next: the
            // per-client ceiling counts by it, so short-lived connections do not each keep a ring (#256).
            meta.addProperty(UndoPoints.OWNER_NAME, context.getPrincipal().isCompanion()
                ? "player:" + context.getPrincipal().getPlayerId() : context.getCaller().name());
            meta.addProperty("by", context.getPrincipal().isCompanion() ? context.getPrincipal().getPlayerName()
                : context.getCaller().label());
            BufferedImage afterImage = beforeImage == null ? null : drawImage(context, dimension, area, true);
            UndoPoints.Pruned pruned = UndoPoints.save(folder, meta, (NBTTagCompound) taken[1], beforeImage, afterImage);
            result.addProperty("undoPoint", id);
            // Undo is bounded, and past its bounds history goes without a word unless said here (#131).
            String note = pruned.note(McmcpConfig.getMaxUndoMegabytes(), McmcpConfig.getMaxUndoPoints(), context.isJob());
            if (note != null) {
                if (pruned.dropped() > 0) {
                    result.addProperty("undoDropped", pruned.dropped());
                }
                result.addProperty("undoWarning", note);
            }
            return id;
        }
        catch (IOException | RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP could not save an undo point for " + tool, e);
            result.addProperty("undoPointError", String.valueOf(e.getMessage()));
            return null;
        }
    }

    /**
     * Saves what {@code recorder} holds when a write stopped part way: a cancel, a timeout or a throw
     * between two of its batches, or in a step after the last (#219). The batches before it are in the
     * world, and without this they had no undo point. Never throws: the caller is already on its way
     * out with the failure that stopped the write, and that is the one to report.
     *
     * <p>The count is read on the game thread, as a follow-up. After a timeout the batch that timed out
     * may still be running and recording; the follow-up queues behind it, so the point holds all of it.
     *
     * @param recorder the write's recorder, or null when it leaves no undo point
     */
    static void finishInterrupted(ToolContext context, @Nullable UndoPoints.Recorder recorder, String tool,
                                  int dimension, @Nullable int[] area, @Nullable BufferedImage beforeImage) {
        if (recorder == null) {
            return;
        }
        // A write stopped by an interrupt leaves the thread's flag set, and a wait on the game thread
        // with it set ends at once: cleared for the save, and put back for whoever looks next.
        boolean interrupted = Thread.interrupted();
        try {
            int recorded = context.onGameThreadFollowUp(recorder::count);
            if (recorded == 0) {
                return;
            }
            JsonObject result = new JsonObject();
            String id = finish(context, recorder, tool, dimension, area, beforeImage, result, null);
            if (id != null) {
                Mcmcp.LOGGER.warn("MCMCP: " + tool + " stopped part way; the " + recorded
                    + " block(s) it had changed are in undo point " + id);
                // In the reply too (#220): the log is the server's, and the caller is who has to decide
                // whether to undo. The same name a finished write gives its undo point.
                context.noteFailureDetail("undoPoint", new com.google.gson.JsonPrimitive(id));
            }
            JsonObject partial = new JsonObject();
            partial.addProperty("written", recorded);
            // How far through what was asked: the batches finished, of the cells, uses or ops there
            // were. lastIndex is the last one certainly done; the batch after it may be done in part.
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

    /** The owner key a write's undo point is kept under. */
    static String ownerOf(ToolContext context) {
        return context.getPrincipal().isCompanion() ? "player:" + context.getPrincipal().getPlayerId()
            : context.getCaller().id();
    }

    /** Whether a point passes op list's filters. */
    private static boolean listed(JsonObject point, String owner, @Nullable String by, long since,
                                  @Nullable int[] box) {
        if (by != null) {
            boolean matches = "me".equalsIgnoreCase(by)
                ? owner.equals(Json.getString(point, UndoPoints.OWNER, ""))
                : Json.getString(point, "by", "").toLowerCase(java.util.Locale.ROOT)
                    .contains(by.toLowerCase(java.util.Locale.ROOT));
            if (!matches) {
                return false;
            }
        }
        if (since > 0L && Json.getLong(point, "at", 0L) < since) {
            return false;
        }
        if (box != null) {
            JsonObject from = Json.getObject(point, "from");
            JsonObject to = Json.getObject(point, "to");
            if (from == null || to == null) {
                return false;
            }
            int minX = Math.min(Json.getInt(from, "x", 0), Json.getInt(to, "x", 0));
            int maxX = Math.max(Json.getInt(from, "x", 0), Json.getInt(to, "x", 0));
            int minZ = Math.min(Json.getInt(from, "z", 0), Json.getInt(to, "z", 0));
            int maxZ = Math.max(Json.getInt(from, "z", 0), Json.getInt(to, "z", 0));
            if (maxX < box[0] || minX > box[2] || maxZ < box[1] || minZ > box[3]) {
                return false;
            }
        }
        return true;
    }

    /** The map area of an undo point, from its listing's bounds. */
    @Nullable
    private static int[] areaOf(JsonObject point) {
        JsonObject from = Json.getObject(point, "from");
        JsonObject to = Json.getObject(point, "to");
        if (from == null || to == null) {
            return null;
        }
        return UndoPoints.imageArea(Json.getInt(from, "x", 0), Json.getInt(from, "z", 0),
            Json.getInt(to, "x", 0), Json.getInt(to, "z", 0));
    }
}
