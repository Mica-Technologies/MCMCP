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
        /** Chunks a stream of this scope asked for and did not get: what a later view's error names. */
        final Set<Long> unsent = new LinkedHashSet<>();
        /** Of the chunks asked for, those the server listed as never generated (#245). */
        final Set<Long> ungenerated = new LinkedHashSet<>();
        /** Of the chunks asked for, those the server listed as loaded but never populated (#245). */
        final Set<Long> unpopulated = new LinkedHashSet<>();
        /** Of the chunks asked for, those the server left to its own view of the player (#245). */
        final Set<Long> live = new LinkedHashSet<>();
        /**
         * Whether every stream answer came from a server that says why it did not send a chunk; an older
         * one counts them all as notLoaded, and then no reason is claimed.
         */
        boolean serverSaysWhy = true;
        /** Counts that add up: see {@link CameraChunks.Tally}. */
        final CameraChunks.Tally tally = new CameraChunks.Tally();
        int dimension = Integer.MIN_VALUE;
        int viewDistance = -1;
        /** Whether the server would not load chunks for this player, so sent only those it had loaded. */
        boolean loadRefused;
        int views;
        long millis;
        boolean drewRemotely;
    }

    /**
     * Whether a view of the screenshot call running now drew remotely, so the renderer's grid went to a
     * far camera and back and the sections near the player may be left unbuilt (#244): a later view
     * near home has to have them queued before its frame is read.
     */
    public static boolean gridMayHaveMoved() {
        Scope scope = open;
        return scope != null && scope.drewRemotely;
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

        /**
         * When the server was asked for the camera's own chunk and it did not arrive: what a view refused
         * for standing outside the client's chunks says instead of blaming the render distance. Null
         * otherwise.
         */
        @Nullable
        private String cameraNotSent;

        /** Chunks this call's streams asked for and were not sent: the settle does not wait for them. */
        private Set<Long> notComing = java.util.Collections.emptySet();

        Prepared(CameraChunks.Decision decision, @Nullable JsonObject report) {
            this.decision = decision;
            this.report = report;
        }

        /** Why the camera's chunk is not here, when a stream asked for it; null when none did. */
        @Nullable
        public String cameraNotSent() {
            return cameraNotSent;
        }

        /**
         * Chunks a stream of this call asked the server for and was not sent (never generated, or not
         * populated): none will arrive, so a settle waiting for them would only run out its time.
         */
        public Set<Long> notComing() {
            return notComing;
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
        final int cameraX = MathHelper.floor(from[0]);
        final int cameraY = MathHelper.floor(from[1]);
        final int cameraZ = MathHelper.floor(from[2]);
        final long cameraKey = ChunkKeys.of(cameraX >> 4, cameraZ >> 4);
        if (decision == CameraChunks.Decision.REUSE) {
            report.addProperty("reused", planKeys.size());
            scope.views++;
            scope.drewRemotely = true;
            Prepared prepared = new Prepared(decision, report);
            prepared.notComing = new LinkedHashSet<>(scope.unsent);
            if (scope.unsent.contains(cameraKey)) {
                CameraChunks.NotSent why = CameraChunks.whyNotSent(cameraKey, scope.ungenerated, scope.unpopulated, scope.live,
                    scope.serverSaysWhy);
                report.addProperty("cameraChunkNotSent", true);
                report.addProperty("cameraChunkWhy", why.key);
                prepared.cameraNotSent = CameraChunks.notSentMessage(cameraX, cameraY, cameraZ, cameraX >> 4,
                    cameraZ >> 4, 0, 0, 0, 0, -1, -1, why, scope.loadRefused, true);
            }
            return prepared;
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
            // 'attempted' too: its keys name chunks of the old world, and closing would drop the new
            // world's chunks of the same coordinates.
            scope.tally.recordGone(scope.pending);
            scope.pending.clear();
            scope.covered.clear();
            scope.attempted.clear();
            scope.unsent.clear();
            scope.ungenerated.clear();
            scope.unpopulated.clear();
            scope.live.clear();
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
        int ungenerated = 0;
        int unpopulated = 0;
        int unlit = 0;
        boolean saysWhy = true;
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
            unlit += Json.getInt(answer, "unlit", 0);
            if (answer.has("unpopulated")) {
                // A server that says why each chunk was not sent (#245).
                unpopulated += Json.getInt(answer, "unpopulated", 0);
                ungenerated += Json.getInt(answer, "ungenerated", 0);
                scope.unpopulated.addAll(keysOf(Json.getArray(answer, "unpopulatedChunks")));
                scope.live.addAll(keysOf(Json.getArray(answer, "liveChunks")));
                scope.ungenerated.addAll(keysOf(Json.getArray(answer, "ungeneratedChunks")));
            }
            else {
                saysWhy = false;
                scope.serverSaysWhy = false;
                JsonObject loading = Json.getObject(answer, "load");
                if (loading != null) {
                    ungenerated += Json.getInt(loading, "ungenerated", 0);
                }
            }
            if (Json.getBoolean(answer, "loadRefused", false)) {
                scope.loadRefused = true;
            }
            int distance = Json.getInt(answer, "viewDistance", -1);
            if (distance > 0) {
                scope.viewDistance = distance;
            }
        }
        // Distinct: a view's two boxes overlap, and the list repeats what lies in both.
        Set<Long> distinct = new LinkedHashSet<>(sent);
        Set<Long> added = scope.tally.recordSent(distinct, heldBefore);
        scope.pending.addAll(added);
        Set<Long> missingNow = new LinkedHashSet<>(planKeys);
        missingNow.removeAll(distinct);
        missingNow.removeAll(heldBefore);
        scope.unsent.removeAll(distinct);
        scope.ungenerated.removeAll(distinct);
        scope.unpopulated.removeAll(distinct);
        scope.live.removeAll(distinct);
        if (failure == null) {
            // Asked for in full and not sent: a later view reusing these says why its camera has none.
            scope.unsent.addAll(missingNow);
            scope.covered.addAll(planKeys);
        }
        int arrived = awaitArrival(context, added);
        long millis = System.currentTimeMillis() - started;
        scope.millis += millis;
        scope.views++;
        report.addProperty("chunksStreamed", distinct.size());
        int alreadyHeld = distinct.size() - added.size();
        if (alreadyHeld > 0) {
            report.addProperty("alreadyHeld", alreadyHeld);
        }
        report.addProperty("ms", millis);
        if (live > 0) {
            report.addProperty("live", live);
        }
        if (notLoaded > 0) {
            report.addProperty("notSent", notLoaded);
        }
        if (ungenerated > 0) {
            report.addProperty("ungenerated", ungenerated);
        }
        if (unpopulated > 0) {
            report.addProperty("unpopulated", unpopulated);
        }
        if (unlit > 0) {
            report.addProperty("unlit", unlit);
        }
        if (scope.loadRefused) {
            report.addProperty("loadRefused", true);
        }
        if (arrived < added.size()) {
            report.addProperty("notArrived", added.size() - arrived);
        }
        // The camera's own chunk asked for and not sent: the view will be refused, and must say why.
        // Only for a stream that ran to the end: one that failed part way may never have reached it.
        boolean cameraNotSent = failure == null && !heldBefore.contains(cameraKey) && !distinct.contains(cameraKey);
        CameraChunks.NotSent why = CameraChunks.whyNotSent(cameraKey, scope.ungenerated, scope.unpopulated, scope.live,
            saysWhy);
        if (cameraNotSent) {
            report.addProperty("cameraChunkNotSent", true);
            report.addProperty("cameraChunkWhy", why.key);
        }
        if (failure != null) {
            report.addProperty(sent.isEmpty() ? "unavailable" : "incomplete", failure);
            if (sent.isEmpty()) {
                return new Prepared(CameraChunks.Decision.UNAVAILABLE, report);
            }
        }
        scope.drewRemotely = true;
        Prepared prepared = new Prepared(CameraChunks.Decision.STREAM, report);
        prepared.notComing = new LinkedHashSet<>(scope.unsent);
        if (cameraNotSent) {
            prepared.cameraNotSent = CameraChunks.notSentMessage(cameraX, cameraY, cameraZ, cameraX >> 4, cameraZ >> 4,
                planKeys.size(), distinct.size(), live, notLoaded, ungenerated, saysWhy ? unpopulated : -1, why,
                scope.loadRefused, false);
        }
        return prepared;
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
            int unlisted = 0;
            for (long key : toDrop) {
                if (!scope.pending.contains(key)) {
                    unlisted++;
                }
            }
            scope.tally.recordUnlisted(unlisted);
            boolean attemptedAny = !scope.attempted.isEmpty();
            if (!toDrop.isEmpty()) {
                drop(context, scope, toDrop);
            }
            if (!scope.drewRemotely && !attemptedAny) {
                return null;
            }
            // The grid went to the camera and back, or may have: the player's own sections are queued.
            long ticket = ChunkRenderHealth.requestRemeshAtHome();
            JsonObject summary = summaryOf(scope);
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

    /**
     * A scope's counts for the result. They add up:
     * {@code chunksStreamed + unlisted == dropped + keptWatched + leftHeld + alreadyHeld + goneWithWorld},
     * each of the last five named only when it is not 0.
     */
    private static JsonObject summaryOf(Scope scope) {
        CameraChunks.Tally tally = scope.tally;
        JsonObject summary = new JsonObject();
        summary.addProperty("views", scope.views);
        summary.addProperty("chunksStreamed", tally.streamed);
        summary.addProperty("ms", scope.millis);
        summary.addProperty("dropped", tally.dropped);
        if (tally.keptWatched > 0) {
            summary.addProperty("keptWatched", tally.keptWatched);
        }
        if (tally.leftHeld > 0) {
            summary.addProperty("leftHeld", tally.leftHeld);
        }
        if (tally.alreadyHeld > 0) {
            summary.addProperty("alreadyHeld", tally.alreadyHeld);
        }
        if (tally.unlisted > 0) {
            summary.addProperty("unlisted", tally.unlisted);
        }
        if (tally.goneWithWorld > 0) {
            summary.addProperty("goneWithWorld", tally.goneWithWorld);
        }
        if (!tally.balanced()) {
            // Never expected; said rather than hidden, so a wrong count is reported, not trusted.
            summary.addProperty("countsUnbalanced", true);
        }
        return summary;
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
                scope.tally.recordServerDrop(piece, Json.getInt(structured, "dropped", 0),
                    Json.getInt(structured, "keptWatched", 0));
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
                // The client let go of that world, and these chunks with it.
                scope.tally.recordGone(keys);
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
            scope.tally.recordLocalDrop(keys, safe.size());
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
        boolean loadRefused = false;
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
                loadRefused = true;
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
        if (loadRefused) {
            // Ours, not the server's: what the error for a camera chunk that never came says.
            structured.addProperty("loadRefused", true);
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
