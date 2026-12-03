package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.chunkload.CameraChunks;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.util.math.MathHelper;

/**
 * A screenshot camera beyond the chunks this client holds, without moving the player (#244).
 *
 * <p>The server streams the chunks round the camera to this client, as if a second viewer stood there
 * ({@code server_camera_chunks}); the frame is drawn from them, and they are dropped again. A client
 * keeps every chunk it is sent until it is told to unload it: {@code ChunkProviderClient} has no
 * distance check, so a streamed chunk stays for as long as the shot needs it. The renderer's grid
 * follows the render view, not the player ({@code RenderGlobal.setupTerrain}), so the camera draws
 * them like any chunk near it.
 *
 * <p>One {@link Scope} per screenshot call, opened by the outermost (a contact sheet's, when there is
 * one) and closed in its {@code finally}: closing drops every chunk the scope added, cancelled or
 * failed, and asks for the player's own sections to be rebuilt once the grid has come home. Only the
 * thread holding the screenshot lock touches it.
 */
public final class RemoteCamera {

    /** Until when the server is not asked again: it said it cannot stream. */
    private static volatile long unavailableUntil;
    @Nullable
    private static volatile String unavailableWhy;

    /** The scope of the screenshot call running now, or null. */
    @Nullable
    private static volatile Scope open;

    /** A server that ignores our first view distance guess is assumed to run vanilla's. */
    private static final int ASSUMED_VIEW_DISTANCE = 10;

    private RemoteCamera() {
    }

    /** One screenshot call's streamed chunks, dropped when it closes. */
    public static final class Scope {
        /** Chunks streamed that this client did not hold before: what closing drops. */
        final Set<Long> pending = new LinkedHashSet<>();
        /**
         * Every chunk a stream of this scope asked for that this client did not hold before, recorded
         * before the server is asked: a stream that failed, timed out or was cancelled part way may have
         * sent chunks it never listed, and closing drops those it finds here too.
         */
        final Set<Long> attempted = new LinkedHashSet<>();
        /** Every chunk a view of this scope asked for, still held: a later view needing only these reuses them. */
        final Set<Long> covered = new LinkedHashSet<>();
        int dimension = Integer.MIN_VALUE;
        int viewDistance = -1;
        int streamed;
        int views;
        long millis;
        int dropped;
        int keptWatched;
        int droppedHere;
        int leftHeld;
        boolean drewRemotely;
    }

    /**
     * Opens a scope for a screenshot call, or returns null when an outer call (a contact sheet) has one
     * open: then that one is used and closed by its owner.
     */
    @Nullable
    public static Scope enter() {
        if (open != null) {
            return null;
        }
        Scope scope = new Scope();
        open = scope;
        return scope;
    }

    /** What one view did about chunks it lacked. */
    public static final class Prepared {
        public final CameraChunks.Decision decision;
        /** What the result says ({@code remoteCamera}); null when nothing was streamed or asked. */
        @Nullable
        public final JsonObject report;

        Prepared(CameraChunks.Decision decision, @Nullable JsonObject report) {
            this.decision = decision;
            this.report = report;
        }

        /** Whether the view's chunks are fresh from the server, so the usual refresh is not needed. */
        public boolean streamed() {
            return decision == CameraChunks.Decision.STREAM && report != null && !report.has("unavailable")
                || decision == CameraChunks.Decision.REUSE;
        }
    }

    /**
     * Gets this client the chunks a 'from' view needs that it lacks, and waits for them to arrive.
     * Not on the client thread.
     *
     * @param allowed false when the call said remoteCamera: false
     */
    public static Prepared prepare(ToolContext context, double[] from, @Nullable double[] lookAt, boolean bringPlayer,
                                   boolean allowed) throws Exception {
        if (bringPlayer || !allowed) {
            return new Prepared(CameraChunks.decide(bringPlayer, allowed, 0, false, false), null);
        }
        final Scope scope = open;
        final int[] state = context.onGameThread(() -> {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.world == null || mc.player == null) {
                return null;
            }
            Set<Long> needed = CameraChunks.needed(from, lookAt, mc.gameSettings.renderDistanceChunks);
            int missing = 0;
            for (long key : needed) {
                if (mc.world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key)) == null) {
                    missing++;
                }
            }
            return new int[] {missing, mc.gameSettings.renderDistanceChunks, mc.player.dimension};
        });
        if (state == null) {
            return new Prepared(CameraChunks.Decision.HELD, null);
        }
        List<int[]> plan = CameraChunks.plan(from, lookAt, state[1]);
        final Set<Long> planKeys = CameraChunks.chunksOf(plan);
        boolean reusable = scope != null && scope.dimension == state[2] && scope.covered.containsAll(planKeys);
        String unavailable = unavailableReason();
        CameraChunks.Decision decision = CameraChunks.decide(false, true, state[0], reusable, unavailable != null);
        if (decision == CameraChunks.Decision.HELD) {
            return new Prepared(decision, null);
        }
        JsonObject report = new JsonObject();
        if (decision == CameraChunks.Decision.REUSE) {
            report.addProperty("reused", planKeys.size());
            scope.views++;
            scope.drewRemotely = true;
            return new Prepared(decision, report);
        }
        if (decision == CameraChunks.Decision.UNAVAILABLE) {
            report.addProperty("unavailable", unavailable);
            return new Prepared(decision, report);
        }
        if (scope == null) {
            // Every screenshot call opens one; this is a caller that forgot.
            throw new IllegalStateException("A remote camera needs a scope to drop its chunks from.");
        }
        if (scope.dimension != Integer.MIN_VALUE && scope.dimension != state[2]) {
            // The player changed dimension between views: what the scope added went with the old world.
            scope.pending.clear();
            scope.covered.clear();
        }
        scope.dimension = state[2];
        long started = System.currentTimeMillis();
        Set<Long> evict = CameraChunks.evictBefore(scope.pending, planKeys);
        if (!evict.isEmpty()) {
            drop(context, scope, evict);
        }
        final Set<Long> heldBefore = context.onGameThread(() -> {
            Set<Long> held = new LinkedHashSet<>();
            Minecraft mc = Minecraft.getMinecraft();
            for (long key : planKeys) {
                if (mc.world != null && mc.world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key)) != null) {
                    held.add(key);
                }
            }
            return held;
        });
        scope.attempted.addAll(CameraChunks.added(planKeys, heldBefore));
        List<Long> sent = new ArrayList<>();
        int live = 0;
        int notLoaded = 0;
        String failure = null;
        for (int i = 0; i < plan.size(); i++) {
            context.reportProgress(i, plan.size(), "streaming the camera's chunks from the server");
            int[] box = CameraChunks.blockBox(plan.get(i));
            JsonObject answer;
            try {
                answer = stream(context, box);
            }
            catch (Unsupported e) {
                markUnavailable(e.getMessage());
                failure = e.getMessage();
                break;
            }
            catch (RuntimeException e) {
                // Whatever the server sent before it failed is in 'attempted', and closing drops it.
                failure = String.valueOf(e.getMessage());
                break;
            }
            sent.addAll(keysOf(Json.getArray(answer, "sentChunks")));
            live += Json.getInt(answer, "live", 0);
            notLoaded += Json.getInt(answer, "notLoaded", 0);
            int distance = Json.getInt(answer, "viewDistance", -1);
            if (distance > 0) {
                scope.viewDistance = distance;
            }
        }
        Set<Long> added = CameraChunks.added(sent, heldBefore);
        scope.pending.addAll(added);
        if (failure == null) {
            scope.covered.addAll(planKeys);
        }
        int arrived = awaitArrival(context, added);
        long millis = System.currentTimeMillis() - started;
        scope.streamed += sent.size();
        scope.millis += millis;
        scope.views++;
        report.addProperty("chunksStreamed", sent.size());
        report.addProperty("ms", millis);
        if (live > 0) {
            report.addProperty("live", live);
        }
        if (notLoaded > 0) {
            report.addProperty("notSent", notLoaded);
        }
        if (arrived < added.size()) {
            report.addProperty("notArrived", added.size() - arrived);
        }
        if (failure != null) {
            report.addProperty(sent.isEmpty() ? "unavailable" : "incomplete", failure);
            if (sent.isEmpty()) {
                return new Prepared(CameraChunks.Decision.UNAVAILABLE, report);
            }
        }
        scope.drewRemotely = true;
        return new Prepared(CameraChunks.Decision.STREAM, report);
    }

    /**
     * Closes a scope: drops every chunk it added, and asks for the player's own sections to be rebuilt
     * once the grid is home. Safe in a {@code finally}: never throws, and does its work whether or not
     * the call was cancelled.
     *
     * @return the scope's summary for the result, or null when it streamed nothing
     */
    @Nullable
    public static JsonObject exit(ToolContext context, @Nullable Scope scope) {
        if (scope == null) {
            return null;
        }
        try {
            Set<Long> held = scope.attempted.isEmpty() ? new LinkedHashSet<>()
                : context.onGameThreadFollowUp(() -> heldOf(scope.attempted));
            Set<Long> toDrop = CameraChunks.toDrop(scope.pending, scope.attempted, held);
            if (!toDrop.isEmpty()) {
                drop(context, scope, toDrop);
            }
            if (!scope.drewRemotely && scope.attempted.isEmpty()) {
                return null;
            }
            // The grid went to the camera and back, or may have: the player's own sections are queued.
            long ticket = ChunkRenderHealth.requestRemeshAtHome();
            JsonObject summary = new JsonObject();
            summary.addProperty("views", scope.views);
            summary.addProperty("chunksStreamed", scope.streamed);
            summary.addProperty("ms", scope.millis);
            summary.addProperty("dropped", scope.dropped + scope.droppedHere);
            if (scope.keptWatched > 0) {
                summary.addProperty("keptWatched", scope.keptWatched);
            }
            if (scope.leftHeld > 0) {
                summary.addProperty("leftHeld", scope.leftHeld);
            }
            try {
                int remeshed = ChunkRenderHealth.awaitRemeshAtHome(ticket, 3000L);
                if (remeshed >= 0) {
                    summary.addProperty("sectionsRemeshedAtHome", remeshed);
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // The server's entity tracker sends entities by distance from the player, never to a camera.
            summary.addProperty("entitiesShown", false);
            return summary;
        }
        catch (RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP could not close a remote camera's chunks", e);
            ChunkRenderHealth.requestRemeshAtHome();
            return null;
        }
        finally {
            if (open == scope) {
                open = null;
            }
        }
    }

    /** Drops {@code keys} from this client: through the server where it can, here where it cannot. */
    private static void drop(ToolContext context, Scope scope, Set<Long> keys) {
        List<Long> all = new ArrayList<>(keys);
        Set<Long> undone = new LinkedHashSet<>();
        for (int from = 0; from < all.size(); from += CameraChunks.MAX_DROP_CHUNKS) {
            List<Long> piece = all.subList(from, Math.min(all.size(), from + CameraChunks.MAX_DROP_CHUNKS));
            JsonObject args = new JsonObject();
            args.addProperty("op", "drop");
            args.addProperty("player", Minecraft.getMinecraft().getSession().getUsername());
            if (scope.dimension != Integer.MIN_VALUE) {
                args.addProperty("dimension", scope.dimension);
            }
            JsonArray list = new JsonArray();
            for (int value : CameraChunks.flatten(piece)) {
                list.add(value);
            }
            args.add("chunkList", list);
            try {
                JsonObject result = call(context, args, 30_000L);
                JsonObject structured = Json.getObject(result, "structuredContent");
                if (Json.getBoolean(result, "isError", false) || structured == null) {
                    undone.addAll(piece);
                    continue;
                }
                scope.dropped += Json.getInt(structured, "dropped", 0);
                scope.keptWatched += Json.getInt(structured, "keptWatched", 0);
            }
            catch (RuntimeException e) {
                undone.addAll(piece);
            }
        }
        if (!undone.isEmpty()) {
            dropHere(context, scope, undone);
        }
        scope.pending.removeAll(keys);
        scope.covered.removeAll(keys);
        scope.attempted.removeAll(keys);
    }

    /**
     * Drops chunks on this client alone, when the server could not be asked: only those far enough from
     * the player that the server cannot be sending them ({@link CameraChunks#safeToDropLocally}). The
     * rest stay, as a 'from' view's refresh leaves chunks today; the next unload or resend replaces them.
     */
    private static void dropHere(ToolContext context, final Scope scope, final Set<Long> keys) {
        // A follow-up: this runs from a finally, and a cancelled call's ordinary game-thread steps are
        // refused, while this must still happen.
        context.onGameThreadFollowUp(() -> {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.world == null || mc.player == null || mc.player.dimension != scope.dimension) {
                return null;
            }
            int distance = scope.viewDistance > 0 ? scope.viewDistance
                : mc.getIntegratedServer() != null && mc.getIntegratedServer().getPlayerList() != null
                    ? mc.getIntegratedServer().getPlayerList().getViewDistance() : ASSUMED_VIEW_DISTANCE;
            Set<Long> safe = CameraChunks.safeToDropLocally(keys, MathHelper.floor(mc.player.posX) >> 4,
                MathHelper.floor(mc.player.posZ) >> 4, distance);
            for (long key : safe) {
                // Vanilla's own unload: the chunk's tile entities and entities leave the world with it.
                mc.world.doPreChunk(ChunkKeys.x(key), ChunkKeys.z(key), false);
            }
            scope.droppedHere += safe.size();
            scope.leftHeld += keys.size() - safe.size();
            return null;
        });
    }

    /** Which of {@code keys} this client holds. Client thread. */
    private static Set<Long> heldOf(Set<Long> keys) {
        Set<Long> held = new LinkedHashSet<>();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null) {
            return held;
        }
        for (long key : keys) {
            if (mc.world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key)) != null) {
                held.add(key);
            }
        }
        return held;
    }

    /** Raised when the server has no way to stream: an older MCMCP, or no companion access to it. */
    private static final class Unsupported extends Exception {
        Unsupported(String message) {
            super(message);
        }
    }

    private static JsonObject stream(ToolContext context, int[] box) throws Unsupported {
        JsonObject args = new JsonObject();
        args.addProperty("op", "stream");
        args.addProperty("player", Minecraft.getMinecraft().getSession().getUsername());
        args.addProperty("x", box[0]);
        args.addProperty("z", box[1]);
        args.addProperty("toX", box[2]);
        args.addProperty("toZ", box[3]);
        args.addProperty("load", true);
        JsonObject result;
        try {
            result = call(context, args, 90_000L);
        }
        catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).contains("No tool named") || !ClientCompanion.isConnectedForCalls()
                && !LocalServerCalls.available()) {
                throw new Unsupported(describe(e.getMessage()));
            }
            throw e;
        }
        if (Json.getBoolean(result, "isError", false)) {
            String why = ClientCompanion.textOf(result);
            if (why.contains("Unknown tool") || why.contains("not available through the MCMCP companion")
                || why.contains("does not include")) {
                throw new Unsupported(describe(why));
            }
            if (why.contains("load: true needs")) {
                // No 'load' access: the chunks the server has loaded can still be sent.
                args.remove("load");
                result = call(context, args, 60_000L);
                if (Json.getBoolean(result, "isError", false)) {
                    throw new IllegalStateException(ClientCompanion.textOf(result));
                }
            }
            else {
                throw new IllegalStateException(why);
            }
        }
        JsonObject structured = Json.getObject(result, "structuredContent");
        if (structured == null || !structured.has("sentChunks")) {
            throw new IllegalStateException("The server's answer had no sentChunks.");
        }
        return structured;
    }

    /** One call to the server's tools: the companion's on a remote server, the integrated one's in singleplayer. */
    private static JsonObject call(ToolContext context, JsonObject args, long timeoutMillis) {
        JsonObject stamp = context.getCaller().stamp();
        if (LocalServerCalls.available()) {
            return LocalServerCalls.call("server_camera_chunks", args, stamp);
        }
        return ClientCompanion.callServerTool("server_camera_chunks", args, timeoutMillis, stamp);
    }

    private static String describe(String why) {
        return "the server cannot stream chunks for a camera (" + why.trim() + "): an older MCMCP, a server "
            + "without MCMCP, or no companion access";
    }

    @Nullable
    private static String unavailableReason() {
        if (System.currentTimeMillis() < unavailableUntil) {
            return unavailableWhy;
        }
        if (!LocalServerCalls.available() && !ClientCompanion.isConnectedForCalls()) {
            return "this client has no companion access on this server, so it cannot ask it to stream chunks";
        }
        return null;
    }

    private static void markUnavailable(String why) {
        unavailableWhy = why;
        // Neither an older server nor a player's access changes from one screenshot to the next.
        unavailableUntil = System.currentTimeMillis() + 300_000L;
    }

    /** Waits until the chunks a stream added are here, so the camera can stand among them. */
    private static int awaitArrival(ToolContext context, final Set<Long> added) throws Exception {
        if (added.isEmpty()) {
            return 0;
        }
        long deadline = System.currentTimeMillis() + Math.min(30_000L, 10_000L + 30L * added.size());
        while (true) {
            int here = context.onGameThread(() -> {
                Minecraft mc = Minecraft.getMinecraft();
                int count = 0;
                for (long key : added) {
                    if (mc.world != null && mc.world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key)) != null) {
                        count++;
                    }
                }
                return count;
            });
            if (here >= added.size() || System.currentTimeMillis() >= deadline) {
                return here;
            }
            context.getCancellation().throwIfCancelled();
            ClientFrameClock.await(2, 0, 500L);
        }
    }

    private static List<Long> keysOf(@Nullable JsonArray flat) {
        List<Long> keys = new ArrayList<>();
        if (flat == null) {
            return keys;
        }
        for (int i = 0; i + 1 < flat.size(); i += 2) {
            JsonElement x = flat.get(i);
            JsonElement z = flat.get(i + 1);
            keys.add(ChunkKeys.of(x.getAsInt(), z.getAsInt()));
        }
        return keys;
    }
}
