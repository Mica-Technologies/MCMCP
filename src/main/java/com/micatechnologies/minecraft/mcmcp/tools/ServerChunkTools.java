package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor;
import com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest;
import com.micatechnologies.minecraft.mcmcp.chunkload.HoldLedger;
import com.micatechnologies.minecraft.mcmcp.chunkload.ReadTiles;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpContent;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.world.WorldServer;

/**
 * Keeping a region loaded without a player in it (#54), and the shared {@code load: true} path for
 * reads and writes. Every load goes through {@link ChunkLoadGovernor}.
 */
public final class ServerChunkTools {

    private ServerChunkTools() {
    }

    public static void register() {
        registerKeepLoaded();
        registerReleaseLoaded();
    }

    /** A lease for one call's chunks, released when the call is done with them. */
    public interface WithChunks<T> {

        T run(@Nullable ChunkLoadGovernor.Outcome outcome) throws Exception;
    }

    /**
     * Runs {@code body} with {@code chunks} held loaded when the call asked for {@code load: true}, and
     * releases them afterwards; otherwise runs it as it is, loading nothing.
     *
     * @return the body's result, or the governor's {@code busy} tool error
     */
    public static ToolResult withChunks(ToolContext context, int dimension, Set<Long> chunks,
                                        WithChunks<ToolResult> body) throws Exception {
        return withChunks(context, dimension, chunks, context.getBoolean("load", false), body);
    }

    /** As above, with whether to load decided by the caller rather than the 'load' argument. */
    public static ToolResult withChunks(ToolContext context, int dimension, Set<Long> chunks, boolean load,
                                        WithChunks<ToolResult> body) throws Exception {
        return withChunks(context, dimension, chunks, load, false, body);
    }

    /**
     * As above. With {@code linger}, the chunks this call loads stay in memory for a while after it gives
     * them back ({@link com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLinger}): for a call that sends
     * chunks to a client for a view, which the next view of a contact sheet often asks for again.
     */
    public static ToolResult withChunks(ToolContext context, int dimension, Set<Long> chunks, boolean load,
                                        boolean linger, WithChunks<ToolResult> body) throws Exception {
        return withChunks(context, dimension, chunks, load, linger, null, body);
    }

    /**
     * As above, and in a Cubic Chunks world the saved cubes {@code cubes} names in those chunks too, held
     * with them and given back with them (#252). Ignored in any other world. A call that passes null loads
     * no cube, and its reply's {@code chunks.cubes} says so in a cubic world.
     */
    public static ToolResult withChunks(ToolContext context, int dimension, Set<Long> chunks, boolean load,
                                        boolean linger, @Nullable CubeRequest cubes, WithChunks<ToolResult> body)
        throws Exception {
        if (!load) {
            return body.run(null);
        }
        ChunkLoadGovernor.Outcome outcome;
        try {
            outcome = ChunkLoadGovernor.acquire(context, dimension, chunks, true,
                McmcpConfig.getChunkHoldIdleSeconds() * 1000L, McmcpConfig.getChunkHoldMaxSeconds() * 1000L, cubes);
        }
        catch (ChunkLoadGovernor.Busy busy) {
            return busy.toResult();
        }
        if (linger) {
            outcome.lingerOnRelease();
        }
        try {
            return body.run(outcome);
        }
        finally {
            ChunkLoadGovernor.release(outcome, "its call ended");
        }
    }

    /** One piece of a tiled read. */
    public interface TileReader {

        /** Reads the box's cells in {@code tile}, its chunks held. Returns false to stop early (a full page). */
        boolean read(ReadTiles.Tile tile) throws Exception;

        /** Whether the read still needs {@code tile}: false skips it without loading it (a page's cursor). */
        default boolean needs(ReadTiles.Tile tile) {
            return true;
        }
    }

    /** Builds the result once every piece is read, given the call's {@code chunks} block. */
    public interface TileFinish {

        ToolResult finish(JsonObject chunks) throws Exception;
    }

    /**
     * A read-only walk over a block box, with {@code load: true} cut into pieces of at most
     * chunks.readTileChunks (#167, #214): each piece is loaded, read and given back before the next, so
     * a large read never holds more than one piece, and the hold caps pace it instead of refusing it.
     * Pieces are sized to that setting, never to the room left: sized to the room, one agent's
     * back-to-back reads each took all of it and kept it. Each piece waits its turn in the governor's
     * line like any call. Each piece's reading still goes through the game thread in slices, so the
     * server ticks between them. Without {@code load}, or when the whole box fits in one piece, it is
     * one piece, as before.
     *
     * <p>For reads only. A write must hold all it touches until its undo point is taken.
     *
     * @param margin blocks round the box that must be loaded too ({@code near}'s radius); 0 for none
     */
    public static ToolResult walk(ToolContext context, final int dimension, int minX, int minZ, int maxX, int maxZ,
                                  int margin, TileReader reader, TileFinish finish) throws Exception {
        return walk(context, dimension, minX, minZ, maxX, maxZ, margin, false, reader, finish);
    }

    /**
     * As above. With {@code linger}, the chunks it loads stay in memory for a while after each piece is
     * given back ({@link com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLinger}).
     */
    public static ToolResult walk(ToolContext context, final int dimension, int minX, int minZ, int maxX, int maxZ,
                                  int margin, boolean linger, TileReader reader, TileFinish finish) throws Exception {
        return walk(context, dimension, minX, minZ, maxX, maxZ, margin, linger, null, reader, finish);
    }

    /**
     * As above, and in a Cubic Chunks world each piece loads the saved cubes {@code cubes} names in its
     * chunks too, and gives them back with the piece (#252). A tall box is cut into pieces of fewer chunks,
     * so that a piece's cubes stay within chunks.maxCubesPerCall; a box whose every column alone is over
     * it is refused before anything loads. Null loads no cube. Ignored in any other world.
     */
    public static ToolResult walk(ToolContext context, final int dimension, int minX, int minZ, int maxX, int maxZ,
                                  int margin, boolean linger, @Nullable CubeRequest cubes, TileReader reader,
                                  TileFinish finish) throws Exception {
        final ReadTiles.Tile whole = ReadTiles.whole(minX, minZ, maxX, maxZ, margin);
        final Set<Long> allChunks = whole.holdChunks();
        if (!context.getBoolean("load", false)) {
            if (reader.needs(whole)) {
                reader.read(whole);
            }
            return finish.finish(describeChunks(context, dimension, allChunks, null, false));
        }
        final String caller = ChunkLoadGovernor.holdCallerOf(context);
        int room = ChunkLoadGovernor.readTileChunks(caller);
        // Asked of the server only where Cubic Chunks is installed: elsewhere no cube is ever loaded, and
        // the pieces are what they always were.
        if (cubes != null && WorldHeight.cubicChunksInstalled()
            && Boolean.TRUE.equals(context.onGameThread(() -> ChunkLoadGovernor.isCubic(dimension)))) {
            int limit = McmcpConfig.getChunkMaxCubesPerCall();
            int fit = CubeRequest.tileChunks(room, cubes.mostPerColumn(), limit);
            if (fit == 0) {
                String refusal = cubes.refusal(Collections.singleton(allChunks.iterator().next()), limit);
                return ToolResult.error(refusal != null ? refusal : "One column of this box has more cubes than "
                    + "chunks.maxCubesPerCall (" + limit + "). Nothing was loaded. Give a narrower y range.");
            }
            room = fit;
        }
        List<ReadTiles.Tile> tiles = ReadTiles.plan(minX, minZ, maxX, maxZ, margin, room);
        if (tiles == null || tiles.size() == 1) {
            // It fits in one piece, or a piece is too small for even one chunk and its margin: one hold,
            // and a refusal names the cap.
            return withChunks(context, dimension, allChunks, true, linger, cubes, outcome -> {
                if (reader.needs(whole)) {
                    reader.read(whole);
                }
                touch(context, dimension, allChunks);
                return finish.finish(outcome.toJson());
            });
        }
        ChunkLoadGovernor.Tally tally = new ChunkLoadGovernor.Tally(allChunks.size(), tiles.size(), room);
        for (ReadTiles.Tile tile : tiles) {
            if (!reader.needs(tile)) {
                continue;
            }
            ChunkLoadGovernor.Outcome outcome;
            // Each piece's loading on one scale for the whole read, piece i of n: counted per piece, it
            // started again from 1 every time and read as going backwards (#173).
            ToolContext piece = context.forPart(context.getArguments(), tile.index, tiles.size(),
                "piece " + (tile.index + 1) + " of " + tiles.size());
            try {
                outcome = ChunkLoadGovernor.acquire(piece, dimension, tile.holdChunks(), true,
                    McmcpConfig.getChunkHoldIdleSeconds() * 1000L, McmcpConfig.getChunkHoldMaxSeconds() * 1000L, cubes);
            }
            catch (ChunkLoadGovernor.Busy busy) {
                ToolResult refused = busy.toResult();
                refused.withContent(McpContent.text("This read was "
                    + "cut into " + tiles.size() + " pieces of up to " + room + " chunks (chunks.readTileChunks), "
                    + "and piece " + (tile.index + 1) + " could not be loaded; nothing of the read is returned."));
                return refused;
            }
            if (linger) {
                outcome.lingerOnRelease();
            }
            boolean more;
            try {
                more = reader.read(tile);
                tally.add(outcome);
            }
            finally {
                ChunkLoadGovernor.releaseAndWait(context, outcome, "its piece of a tiled read was read");
            }
            context.reportProgress(tile.index + 1, tiles.size(), "Read piece " + (tile.index + 1) + " of "
                + tiles.size());
            if (!more) {
                break;
            }
        }
        touch(context, dimension, allChunks);
        return finish.finish(tally.toJson());
    }

    /** Renews the idle timer of any lasting hold the read used: reading in a hold keeps it. */
    private static void touch(ToolContext context, int dimension, Set<Long> chunks) {
        context.onGameThread(() -> {
            ChunkLoadGovernor.touch(dimension, chunks);
            return null;
        });
    }

    /** Chunks one server-thread task of {@link #describeChunks} looks at. */
    private static final int DESCRIBE_SLICE_CHUNKS = 4096;

    /**
     * A call's {@code chunks} block, with the idle timer of any lasting hold over them renewed: the
     * outcome's own when the call loaded, otherwise what {@link ChunkLoadGovernor#describeUnloaded}
     * says, counted in tasks of at most {@link #DESCRIBE_SLICE_CHUNKS} chunks (#219). A fill a million
     * blocks long and one block wide is within every cell limit and covers 65,536 chunks, and whether
     * each was ever generated can be a read of a region file's header; in one task that was the server
     * thread held for the whole walk.
     *
     * <p>Called from the worker thread, never from inside a game-thread task: there every task of this
     * would run in place, and it would be one walk again.
     *
     * @param followUp true after a write this call has made, so a cancel or a busy queue does not lose
     *                 the result of a write that happened ({@link ToolContext#onGameThreadFollowUp})
     */
    public static JsonObject describeChunks(ToolContext context, final int dimension, final Set<Long> chunks,
                                            @Nullable ChunkLoadGovernor.Outcome outcome, boolean followUp) {
        if (outcome != null) {
            hop(context, followUp, () -> {
                ChunkLoadGovernor.touch(dimension, chunks);
                return null;
            });
            return outcome.toJson();
        }
        // In the set's own order: the chunks a result lists are the first few met.
        final long[] keys = new long[chunks.size()];
        int count = 0;
        for (long chunk : chunks) {
            keys[count++] = chunk;
        }
        final ChunkLoadGovernor.Unloaded counted = new ChunkLoadGovernor.Unloaded();
        int from = 0;
        while (true) {
            final int start = from;
            final int end = Math.min(keys.length, start + DESCRIBE_SLICE_CHUNKS);
            JsonObject json = hop(context, followUp, () -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                if (start == 0) {
                    ChunkLoadGovernor.touch(dimension, chunks);
                }
                counted.add(world, keys, start, end);
                return end < keys.length ? null : counted.toJson(world, chunks);
            });
            if (json != null) {
                return json;
            }
            from = end;
        }
    }

    private static <T> T hop(ToolContext context, boolean followUp, java.util.concurrent.Callable<T> task) {
        return followUp ? context.onGameThreadFollowUp(task) : context.onGameThread(task);
    }

    /**
     * Says so, in the reply's own words, when a write left cells unwritten because their chunks were
     * never generated (#257). The counts were always there, {@code unloaded} and
     * {@code chunks.ungenerated}, but the call is a success, and a builder that did not read them set
     * a row of poles that was never set and then clicked on nothing. Call it once the reply has its
     * {@code chunks} block.
     */
    static void noteUngenerated(JsonObject json) {
        JsonObject chunks = Json.getObject(json, "chunks");
        int ungenerated = chunks == null ? 0 : Json.getInt(chunks, "ungenerated", 0);
        if (Json.getInt(json, "unloaded", 0) == 0) {
            return;
        }
        // Pregenerating makes a cubic world's columns, which hold no blocks: only a player's coming near
        // makes its cubes (#261).
        if (WorldHeight.cubicChunksInstalled() && !WorldHeight.server(Json.getInt(json, "dimension", 0)).isVanilla()) {
            JsonObject cubes = chunks == null ? null : Json.getObject(chunks, "cubes");
            int notSaved = cubes == null ? 0 : Json.getInt(cubes, "notSaved", 0);
            if (ungenerated > 0 || notSaved > 0) {
                json.addProperty("ungeneratedNote", Json.getInt(json, "unloaded", 0) + " cell(s) were NOT written: "
                    + "cubes this call reaches have never been generated, and load: true and holds never generate. "
                    + "Cubic Chunks generates them when a player comes near (server_pregen_chunks makes columns, "
                    + "not cubes); then write those cells again.");
            }
            return;
        }
        if (ungenerated == 0) {
            return;
        }
        json.addProperty("ungeneratedNote", Json.getInt(json, "unloaded", 0) + " cell(s) were NOT written: "
            + ungenerated + " chunk(s) this call reaches have never been generated (chunks.ungeneratedChunks), and "
            + "load: true and holds never generate. Generate them with server_pregen_chunks, or bring a player "
            + "within view distance, then write those cells again.");
    }

    /** The argument every read and write that can load takes. */
    public static JsonSchema loadArgument(JsonSchema schema) {
        return schema.bool("load", "Load the chunks this call needs that are not loaded, and release them "
            + "afterwards. Default false: cells in unloaded chunks are reported, not read or written. Loads "
            + "are paced; when the server is busy the call returns a tool error whose structured 'busy' "
            + "block has a retryAfterMs. Chunks never generated are never loaded.");
    }

    /**
     * In a Cubic Chunks world, the cubes of a box's y range for {@code load: true} to load (#252), or null
     * when the call gave no {@code y}: a box's default bottom is the world's, and in a cubic world that is
     * millions of cubes a column down, so it loads none and says so ({@code chunks.cubes.note}). A
     * {@code toY} alone leaves the bottom at the world's, so it does not count.
     */
    @Nullable
    public static CubeRequest cubesOfY(ToolContext context, String yName, int minY, int maxY) {
        return context.has(yName) ? CubeRequest.blocks(minY, maxY) : null;
    }

    /**
     * Where a call will load and Cubic Chunks is installed, a builder to gather the exact cubes its cells,
     * sections or boxes reach (#252); null otherwise, so a call that loads nothing, or a server without
     * Cubic Chunks, lists nothing. Pass the result through {@link #built}.
     */
    @Nullable
    public static CubeRequest.Builder cubeBuilder(boolean load) {
        return load && WorldHeight.cubicChunksInstalled() ? new CubeRequest.Builder() : null;
    }

    /** As above, for a call whose 'load' argument defaults to false. */
    @Nullable
    public static CubeRequest.Builder cubeBuilder(ToolContext context) {
        return cubeBuilder(context.getBoolean("load", false));
    }

    /**
     * The request a {@link #cubeBuilder} gathered, or null for none: a builder given nothing is a call
     * with no y, so its reply says so rather than showing a block of zeros.
     */
    @Nullable
    public static CubeRequest built(@Nullable CubeRequest.Builder builder) {
        return builder == null || builder.isEmpty() ? null : builder.build();
    }

    /** A box's cubes where a call will load and Cubic Chunks is installed (#252); null otherwise. */
    @Nullable
    public static CubeRequest cubesOfBox(ToolContext context, int y1, int y2) {
        return context.getBoolean("load", false) && WorldHeight.cubicChunksInstalled() ? CubeRequest.blocks(y1, y2)
            : null;
    }

    private static void registerKeepLoaded() {
        McpRegistry.registerTool(McpTool.named("server_keep_loaded")
            .title("Keep a region loaded")
            .description("Keep the chunks under a block box loaded with no player nearby, so reads and "
                + "writes there need no teleport. op 'hold' (default) loads what is not loaded, at a "
                + "rationed pace, and returns once it is all in memory, with a hold id. Chunks never "
                + "generated are listed and left alone. A hold ends when nothing has used it for its "
                + "idleSeconds, at the end of its lease (maxSeconds, up to chunks.holdLongestLeaseSeconds, 4 "
                + "hours by default), on server_release_loaded, when you leave the server, or at an emergency "
                + "stop. Reading or "
                + "writing in it renews the idle timer but not the lease; op 'renew' renews both. A read "
                + "inside a hold whose lease ends within two minutes says so (holdLeaseEndsInSeconds). For a "
                + "long test nothing reads during, pass a long idleSeconds. op 'list' shows the holds, who "
                + "holds what and when each ends, the holds of calls still running (temporary, with their "
                + "tool; they end with their call) and why holds that ended lately did (recentlyEnded).\n\n"
                + "Limited per caller (chunks.maxHeldChunksPerCaller, 512 by default, about 360 x 360 "
                + "blocks; each agent and each job is its own caller, so other agents' holds never count "
                + "toward yours), per player for every agent of a companion player together "
                + "(chunks.maxHeldChunksPerPlayer, the server's cap unless set) and for the server "
                + "(chunks.maxHeldChunks). op 'list' shows yourRoom, what you may take now. A load that "
                + "other calls in progress make room for waits its turn, up to 30 s; a refusal names the "
                + "cap, what it counts and yours, with busy.retryAfterMs: wait that long and retry.\n\n"
                + "In a Cubic Chunks world a chunk holds no blocks by itself: they are in 16-block-tall cubes. "
                + "Pass y and toY to load and keep the saved cubes between them too (never generated; at most "
                + "chunks.maxCubesPerCall); without them only the columns are held. Cubes count toward no cap.")
            .schema(JsonSchema.object()
                .enumeration("op", "hold (default), renew or list.", "hold", "renew", "list")
                .integer("x", "hold: X of one corner of the block box.")
                .integer("z", "hold: Z of one corner.")
                .integer("toX", "hold: X of the opposite corner. Defaults to x.")
                .integer("toZ", "hold: Z of the opposite corner. Defaults to z.")
                .integer("y", "hold, Cubic Chunks worlds only: Y of the box's bottom or top. Loads the saved cubes "
                    + "from y to toY as well as the columns. Ignored in other worlds.")
                .integer("toY", "hold, Cubic Chunks worlds only: Y of the opposite side. Defaults to y.")
                .integer("dimension", "Dimension id. Defaults to 0.")
                .string("id", "renew: the hold to extend.")
                .integer("maxSeconds", "hold, renew: the lease, from now, in seconds. Defaults to "
                    + "chunks.holdMaxSeconds (900); at most chunks.holdLongestLeaseSeconds.", 60, 86400)
                .integer("idleSeconds", "hold, renew: release the hold after this long with no read or "
                    + "write in it. Defaults to chunks.holdIdleSeconds (120); at most the lease.", 10, 86400)
                .string("agent", com.micatechnologies.minecraft.mcmcp.mcp.CallerId.AGENT_ARGUMENT)
                .build())
            .serverOnly()
            .handler(context -> {
                String op = context.getString("op", "hold");
                String caller = ChunkLoadGovernor.holdCallerOf(context);
                boolean everyone = !context.getPrincipal().isCompanion();
                if ("list".equals(op)) {
                    // A player sees every agent of theirs: the cap is shared between them, so a listing
                    // of one agent's own holds showed 0 beside a refusal for 510 (#192).
                    JsonObject status = context.onGameThread(() -> ChunkLoadGovernor.status(
                        everyone ? null : HoldLedger.groupOf(caller), caller));
                    return ToolResult.structured(status);
                }
                int longest = McmcpConfig.getChunkHoldLongestLeaseSeconds();
                int requested = context.getInt("maxSeconds", McmcpConfig.getChunkHoldMaxSeconds());
                long maxMillis = Math.max(60, Math.min(longest, requested)) * 1000L;
                long idleMillis = Math.max(10L, Math.min(maxMillis / 1000L,
                    context.getInt("idleSeconds", McmcpConfig.getChunkHoldIdleSeconds()))) * 1000L;
                if ("renew".equals(op)) {
                    final String id = context.getString("id", null);
                    if (id == null) {
                        return ToolResult.error("op 'renew' needs 'id': a hold id from op 'hold' or 'list'.");
                    }
                    String refusal = context.onGameThread(() -> ChunkLoadGovernor.renew(id, caller, !everyone, maxMillis,
                        context.has("idleSeconds") ? idleMillis : -1L));
                    if (refusal != null) {
                        return ToolResult.error(refusal);
                    }
                    JsonObject json = new JsonObject();
                    json.addProperty("id", id);
                    json.addProperty("renewedForSeconds", maxMillis / 1000L);
                    if (requested > longest) {
                        json.addProperty("maxSecondsRequested", requested);
                    }
                    return ToolResult.structured(json);
                }
                if (!context.has("x") || !context.has("z")) {
                    return ToolResult.error("op 'hold' needs x and z (and toX, toZ for a box).");
                }
                int x1 = context.requireInt("x");
                int z1 = context.requireInt("z");
                int x2 = context.getInt("toX", x1);
                int z2 = context.getInt("toZ", z1);
                long count = ChunkKeys.boxCount(x1, z1, x2, z2);
                int most = ChunkLoadGovernor.caps().largestHold(caller);
                if (count > most) {
                    return ToolResult.error("That box covers " + count + " chunks; you may hold at most " + most
                        + " at once (the least of chunks.maxHeldChunksPerCaller, chunks.maxHeldChunksPerPlayer and "
                        + "chunks.maxHeldChunks). Hold it in pieces, releasing each when you are done with it.");
                }
                int dimension = context.getInt("dimension", 0);
                // A column alone names no y, and a cubic world's height is millions of cubes: only a y range
                // given loads any (#252).
                CubeRequest cubes = null;
                if (context.has("y") || context.has("toY")) {
                    int y1 = context.has("y") ? context.requireInt("y") : context.requireInt("toY");
                    cubes = CubeRequest.blocks(y1, context.getInt("toY", y1));
                }
                ChunkLoadGovernor.Outcome outcome;
                try {
                    outcome = ChunkLoadGovernor.acquire(context, dimension, ChunkKeys.box(x1, z1, x2, z2), false,
                        idleMillis, maxMillis, cubes);
                }
                catch (ChunkLoadGovernor.Busy busy) {
                    return busy.toResult();
                }
                JsonObject json = new JsonObject();
                json.addProperty("id", outcome.holdId);
                json.addProperty("dimension", dimension);
                json.add("chunks", outcome.toJson());
                json.addProperty("idleSeconds", idleMillis / 1000L);
                json.addProperty("leaseSeconds", maxMillis / 1000L);
                if (requested > longest) {
                    json.addProperty("maxSecondsRequested", requested);
                }
                return ToolResult.structured(json);
            })
            .build());
    }

    private static void registerReleaseLoaded() {
        McpRegistry.registerTool(McpTool.named("server_release_loaded")
            .title("Release a held region")
            .description("End a hold from server_keep_loaded, or all of yours. Chunks no other hold needs are "
                + "handed back to the server, and the ones MCMCP loaded are unloaded straight away unless a "
                + "player can see them. Returns the ids released and how many chunks you still hold.")
            .schema(JsonSchema.object()
                .string("id", "The hold to release.")
                .bool("all", "Release every server_keep_loaded hold of yours. Loads still running for your other calls are left alone.")
                .string("agent", "The name you gave server_keep_loaded, if any: 'all' is then that agent's holds.")
                .build())
            .serverOnly()
            .idempotent()
            .handler(context -> {
                String caller = ChunkLoadGovernor.holdCallerOf(context);
                if (context.getBoolean("all", false)) {
                    return ToolResult.structured(context.onGameThread(() -> released(caller,
                        ChunkLoadGovernor.releaseCallerNow(caller, "server_release_loaded all, by "
                            + context.callerLabel()))));
                }
                final String id = context.getString("id", null);
                if (id == null) {
                    return ToolResult.error("Pass 'id', or all: true.");
                }
                String owner = context.onGameThread(() -> ChunkLoadGovernor.ownerOf(id));
                if (owner == null) {
                    String ended = context.onGameThread(() -> ChunkLoadGovernor.endedNote(id));
                    return ToolResult.error(ended != null ? ended : "There is no hold '" + id + "'.");
                }
                // A player's agents may release each other's: the access is the player's.
                if (!HoldLedger.mayManage(context.getPrincipal().isCompanion(), caller, owner)) {
                    return ToolResult.error("Hold '" + id + "' is not yours.");
                }
                if (context.getPrincipal().isCompanion() && context.onGameThread(() -> ChunkLoadGovernor.isRunningCall(id))) {
                    return ToolResult.error("Hold '" + id + "' belongs to a call that is still running, and ends when "
                        + "it does: releasing it would unload the chunks under that call. server_keep_loaded op "
                        + "'list' shows its tool and how long it has run.");
                }
                return ToolResult.structured(context.onGameThread(() -> {
                    ChunkLoadGovernor.releaseNow(id, "server_release_loaded, by " + context.callerLabel());
                    return released(caller, Collections.singletonList(id));
                }));
            })
            .build());
    }

    /** What server_release_loaded did. Server thread. */
    private static JsonObject released(String caller, List<String> ids) {
        JsonObject json = new JsonObject();
        json.add("released", Json.arrayOfStrings(ids));
        json.addProperty("heldChunks", ChunkLoadGovernor.heldChunks(caller));
        return json;
    }
}
