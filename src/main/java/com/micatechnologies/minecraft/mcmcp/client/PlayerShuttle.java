package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion;
import com.micatechnologies.minecraft.mcmcp.game.ServerTaskPump;
import com.micatechnologies.minecraft.mcmcp.game.TaskCaller;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.integrated.IntegratedServer;
import org.lwjgl.opengl.Display;

/**
 * Takes the player to a far camera and back, for {@code client_screenshot bringPlayer} (#78).
 *
 * <p>A detached camera draws only the chunks this client holds, within its render distance of the
 * player, so a photo of a build far away used to need a teleport, a wait for chunks, the photo and a
 * teleport back: four calls, dozens of times a build. This does the moves around one capture.
 *
 * <p>The move is the server's own teleport: the integrated server's in singleplayer, and
 * {@code server_teleport_player} over the companion on a remote server, which needs the player's
 * companion write access there. The player hovers at the camera, so this needs a game mode that can
 * fly; a survival player put in the air is kicked for flying. It is refused while the game window has
 * focus and the agent has not locked input, since then a person may be the one playing.
 */
public final class PlayerShuttle {

    /**
     * Where the player was, to put them back exactly. The home is taken once, before the first move,
     * and nothing on the trip changes it (#235).
     */
    public static final class Trip {
        /** Home, the moves made from it, and how the trip ended. */
        public final TripHome home;
        final double x;
        final double y;
        final double z;
        final float yaw;
        final float pitch;
        final boolean flying;

        /** This trip's turn with the player's lease, to give back after the return. */
        public volatile Turn turn = Turn.NONE;

        /** When the player was taken: a person's input after it means they took the player back. */
        final long startedMillis = System.currentTimeMillis();

        /**
         * What a result says about the trip: where home was ({@code startedAt}), how many moves it made
         * ({@code hops}, the one to the first camera included), and whether the player is home again
         * ({@code returnedHome}, with {@code playerReturnedTo} or {@code playerNotReturned}).
         */
        public void report(JsonObject json) {
            home.report(json);
        }

        Trip(TripHome home) {
            this.home = home;
            this.x = home.x;
            this.y = home.y;
            this.z = home.z;
            this.yaw = home.yaw;
            this.pitch = home.pitch;
            this.flying = home.flying;
        }

        public JsonObject toJson() {
            return home.position();
        }
    }

    /**
     * A trip's turn with the shared player's lease (#143): taken before the move, so another agent's
     * linking or photo is never moved out from under them, and given back after the return.
     */
    public static final class Turn {
        static final Turn NONE = new Turn(false, 0L, null);

        /** Whether this trip took the lease, and so gives it back; false when the agent already held it. */
        final boolean taken;
        public final long waitedMillis;
        /** Who held the player while this trip waited, or null. */
        public final String waitedFor;

        Turn(boolean taken, long waitedMillis, String waitedFor) {
            this.taken = taken;
            this.waitedMillis = waitedMillis;
            this.waitedFor = waitedFor;
        }
    }

    private static final String LEASE_PURPOSE = "bringPlayer: a photo far away";
    private static final long LEASE_MILLIS = 300_000L;

    /** Attempts at the return teleport before the player is reported stranded (#129). */
    private static final int RETURN_ATTEMPTS = 5;

    /**
     * How long each attempt at the return waits for a free companion call slot on the server (#194).
     * Long, and not the caller's to shorten: the trip out can be given up, the trip home cannot.
     */
    private static final long RETURN_SLOT_WAIT_MILLIS = 60_000L;

    /** How long a hop between a sheet's cameras waits for a slot. */
    private static final long HOP_SLOT_WAIT_MILLIS = 30_000L;

    /**
     * A return that failed: where the player should have gone, and where they were left. A later
     * {@link #bring} that finds the player still where they were left goes back from here, not from the
     * camera, so one failed return cannot become every later shot's "home" (#129).
     */
    private static volatile Trip stranded;
    private static volatile double[] strandedAt;

    private PlayerShuttle() {
    }

    /**
     * Moves the player to {@code to}, hovering, and waits until this client has them there and holds
     * the chunk under them.
     *
     * @throws IllegalStateException with why it could not, for the caller to report
     */
    public static Trip bring(ToolContext context, double[] to, long waitMillis) throws Exception {
        String player = Minecraft.getMinecraft().getSession().getUsername();
        // The turn first, then where the player is: another agent's trip may still be bringing them back.
        long began = System.currentTimeMillis();
        Turn turn = takeTurn(context, player, waitMillis);
        Trip trip;
        try {
            // What is left of the wait is spent on a free call slot, should the server be out of them.
            trip = start(context, to, Math.max(5_000L, waitMillis - (System.currentTimeMillis() - began)));
        }
        catch (Exception e) {
            giveTurnBack(context, player, turn);
            throw e;
        }
        trip.turn = turn;
        return trip;
    }

    private static Trip start(ToolContext context, double[] to, long slotWaitMillis) throws Exception {
        // Decided on the game thread, thrown here: an exception from inside onGameThread comes back as
        // a protocol failure, not as the sentence the agent needs.
        Object checked = context.onGameThread(() -> {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.player == null || mc.world == null) {
                return "No player is in a world.";
            }
            if (!mc.player.capabilities.allowFlying) {
                return "bringPlayer needs creative or spectator mode, so the player can hover at the camera: a "
                    + "survival player put in the air is kicked for flying.";
            }
            if (Display.isActive() && !ClientInputLock.isLocked()) {
                return "The game window has focus, so a person may be playing: bringPlayer moves the player only "
                    + "while the agent holds client_input_lock, or the window is in the background.";
            }
            Trip owed = stranded;
            double[] leftAt = strandedAt;
            if (owed != null && leftAt != null
                && mc.player.getDistanceSq(leftAt[0], leftAt[1], leftAt[2]) < 4.0D) {
                return owed;
            }
            // Moved since: whoever moved them chose the new spot, so it is the one to come back to.
            stranded = null;
            strandedAt = null;
            return new Trip(new TripHome(mc.player.posX, mc.player.posY, mc.player.posZ, mc.player.rotationYaw,
                mc.player.rotationPitch, mc.player.capabilities.isFlying));
        });
        if (checked instanceof String) {
            throw new IllegalStateException((String) checked);
        }
        Trip trip = (Trip) checked;
        try {
            teleport(context, to[0], to[1], to[2], trip.yaw, trip.pitch, true, slotWaitMillis);
        }
        catch (TeleportUncertain e) {
            // The move may still be made after this answer (#235): queued behind other work on the server,
            // it used to land later with nobody to bring the player back, and the next call took the
            // camera for home. The return goes in behind it, so it is the move that counts.
            trip.home.moved();
            back(context, trip, to);
            throw new IllegalStateException(e.getMessage() + " " + (trip.home.isHome()
                ? "The player was sent home behind it, and is there."
                : "The return home after it did not complete: " + trip.home.why()));
        }
        trip.home.moved();
        try {
            waitUntilAt(context, to[0], to[1], to[2]);
        }
        catch (RuntimeException e) {
            // The teleport was accepted, so the player may be anywhere between: put them back first.
            // Whatever ended the wait, a cancellation included, which is not an IllegalStateException
            // and used to leave them at the camera with nothing said.
            back(context, trip, to);
            throw e;
        }
        return trip;
    }

    /**
     * Moves an already-brought player on to another camera, within the same trip and lease (#168), and
     * waits until this client has them there and holds the chunk under them. The trip's home is not
     * touched, so one {@link #back} at the end still returns them to where {@link #bring} found them.
     *
     * @throws IllegalStateException when they did not arrive; they may be anywhere between, and the
     *         trip's {@link #back} still applies
     */
    public static void hop(ToolContext context, Trip trip, double[] to) throws Exception {
        try {
            teleport(context, to[0], to[1], to[2], trip.yaw, trip.pitch, true, HOP_SLOT_WAIT_MILLIS);
        }
        catch (TeleportUncertain e) {
            // Counted: it may yet be made. The trip's return goes in behind it either way.
            trip.home.moved();
            throw e;
        }
        trip.home.moved();
        waitUntilAt(context, to[0], to[1], to[2]);
    }

    /**
     * Puts the player back where {@link #bring} found them, facing and flying as they were.
     *
     * <p>Retried with backoff: the return is the move that matters most, and on a remote server it can
     * be refused for a reason that passes in seconds, such as another session's calls filling
     * {@code companion.maxConcurrentCalls} (#129).
     *
     * @param from where the player is being brought back from, to recognise them there next call
     * @throws IllegalStateException when every attempt failed; the player is left at {@code from}
     */
    public static void back(ToolContext context, Trip trip, double[] from) throws Exception {
        try {
            returnPlayer(context, trip, from);
            trip.home.returned();
        }
        catch (PersonTookOver e) {
            // Not a failure: the player is the person's now.
            trip.home.personTookOver(e.getMessage());
        }
        catch (IllegalStateException e) {
            trip.home.stranded(e.getMessage());
            throw e;
        }
        finally {
            giveTurnBack(context, Minecraft.getMinecraft().getSession().getUsername(), trip.turn);
        }
        if (trip.home.isHome()) {
            trip.home.sectionsRemeshed(remeshAtHome(context, trip.x, trip.z));
        }
    }

    /**
     * Has the renderer build the sections round home that the move back left without a mesh (#242),
     * once its chunk grid has followed the player there. See {@link ChunkRenderHealth#remeshStranded}.
     * Never throws: the player is home whatever this finds.
     *
     * @return how many sections were queued, or -1 when the grid did not come home in time to look
     */
    private static int remeshAtHome(ToolContext context, double x, double z) {
        try {
            long deadline = System.currentTimeMillis() + REMESH_WAIT_MILLIS;
            while (true) {
                // A frame first: the grid follows the render view entity in setupTerrain, once a frame.
                ClientFrameClock.await(1, 0, 500L);
                int queued = context.onGameThread(() -> ChunkRenderHealth.remeshStranded(Minecraft.getMinecraft(), x, z));
                if (queued >= 0 || System.currentTimeMillis() >= deadline) {
                    return queued;
                }
            }
        }
        catch (Exception e) {
            return -1;
        }
    }

    /** How long the return waits for the renderer's grid to follow the player home before it looks. */
    private static final long REMESH_WAIT_MILLIS = 3_000L;

    private static void returnPlayer(ToolContext context, Trip trip, double[] from) throws Exception {
        String player = Minecraft.getMinecraft().getSession().getUsername();
        if (com.micatechnologies.minecraft.mcmcp.mcp.HumanPresence.get().touchedSince(player, trip.startedMillis)) {
            // A person took the player over while they were away: where they are now is the person's.
            stranded = null;
            strandedAt = null;
            throw new PersonTookOver("A person took over " + player + " during the trip, so they were not put "
                + "back; they are where the person has them, not at " + Math.round(trip.x) + " "
                + Math.round(trip.y) + " " + Math.round(trip.z) + ".");
        }
        Exception last = null;
        long pause = 500L;
        for (int attempt = 0; attempt < RETURN_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                Thread.sleep(pause);
                pause *= 2L;
            }
            try {
                teleport(context, trip.x, trip.y, trip.z, trip.yaw, trip.pitch, trip.flying, RETURN_SLOT_WAIT_MILLIS);
                try {
                    waitUntilAt(context, trip.x, trip.y, trip.z);
                }
                catch (RuntimeException e) {
                    // A cancelled call cannot look at the client any more, so every wait throws at
                    // once. The teleport above was accepted all the same: counted as a failure, the
                    // move was sent five times over and a player who was home was recorded as
                    // stranded at the camera, for the next trip to "return" from the wrong place.
                    if (!context.getCancellation().isCancelled()) {
                        throw e;
                    }
                }
                stranded = null;
                strandedAt = null;
                return;
            }
            catch (InterruptedException e) {
                throw e;
            }
            catch (Exception e) {
                last = e;
            }
        }
        stranded = trip;
        strandedAt = from.clone();
        throw new IllegalStateException("The player was NOT returned and is still at the camera, " + Math.round(from[0])
            + " " + Math.round(from[1]) + " " + Math.round(from[2]) + ": " + last.getMessage() + " They belong at "
            + Math.round(trip.x) + " " + Math.round(trip.y) + " " + Math.round(trip.z) + "; the next bringPlayer "
            + "call returns them there if they have not been moved meanwhile.");
    }

    /**
     * Takes the player's lease for a trip, waiting in line up to {@code waitMillis} while another agent
     * holds it. In singleplayer the ledger is in this JVM; on a remote server it is asked over the
     * companion, once a second, so no companion call is held open through the wait. A server that
     * cannot lease (an older MCMCP, or no 'use' access) is not waited on: its teleport still refuses
     * a player another agent leases.
     *
     * @throws IllegalStateException when the wait ran out
     */
    private static Turn takeTurn(ToolContext context, String player, long waitMillis) throws Exception {
        long start = System.currentTimeMillis();
        String key = context.callerKey();
        boolean local = Minecraft.getMinecraft().getIntegratedServer() != null;
        String token = leaseToken(context);
        if (token != null) {
            // The caller's lease, taken elsewhere (a pipeline's player block): the trip acts under it and
            // gives nothing back. On a server its teleports carry the token, and the server checks it.
            if (local && !com.micatechnologies.minecraft.mcmcp.mcp.PlayerLeases.get().holds(player, key, token, start)) {
                throw new IllegalStateException("The leaseToken given does not name a lease of " + player
                    + " this caller may act under (it ended, or it is another player's agent's).");
            }
            awaitQuiet(context, player, waitMillis);
            return Turn.NONE;
        }
        if (local ? com.micatechnologies.minecraft.mcmcp.mcp.PlayerLeases.get().holds(player, key, start)
            : holdsRemotely(context, player)) {
            awaitQuiet(context, player, waitMillis);
            return Turn.NONE;
        }
        String waitedFor = null;
        while (true) {
            long now = System.currentTimeMillis();
            String holder;
            if (local) {
                com.micatechnologies.minecraft.mcmcp.mcp.PlayerLeases.Ask ask = com.micatechnologies.minecraft.mcmcp.mcp
                    .PlayerLeases.get().acquire(player, key, context.callerLabel(), LEASE_PURPOSE,
                        java.util.Collections.emptyMap(), LEASE_MILLIS, now);
                if (ask.granted != null) {
                    Turn turn = new Turn(true, now - start, waitedFor);
                    quietOrGiveBack(context, player, turn, waitMillis - (now - start));
                    return turn;
                }
                holder = ask.heldBy == null ? "an agent ahead in line" : ask.heldBy.holderLabel;
            }
            else {
                JsonObject args = new JsonObject();
                args.addProperty("player", player);
                args.addProperty("purpose", LEASE_PURPOSE);
                args.addProperty("leaseSeconds", (int) (LEASE_MILLIS / 1000L));
                JsonObject result = ClientCompanion.callServerTool("server_player_lease", args, 15_000L,
                    context.getCaller().stamp());
                if (!isError(result)) {
                    Turn turn = new Turn(true, now - start, waitedFor);
                    quietOrGiveBack(context, player, turn, waitMillis - (now - start));
                    return turn;
                }
                JsonObject structured = com.micatechnologies.minecraft.mcmcp.json.Json.getObject(result, "structuredContent");
                JsonObject busy = structured == null ? null : com.micatechnologies.minecraft.mcmcp.json.Json.getObject(structured, "busy");
                if (outOfCallSlots(result)) {
                    // Not "this server cannot lease": it is full for a moment, and waited for like a holder.
                    holder = "a free companion call slot on the server";
                }
                else if (busy == null) {
                    return Turn.NONE;
                }
                else {
                    holder = com.micatechnologies.minecraft.mcmcp.json.Json.getString(busy, "holder", "an agent ahead in line");
                }
            }
            waitedFor = holder;
            if (now - start >= waitMillis) {
                if (local) {
                    com.micatechnologies.minecraft.mcmcp.mcp.PlayerLeases.get().stopWaiting(player, key);
                }
                throw new IllegalStateException((holder.startsWith("a free companion call slot")
                    ? "The server had no free companion call slot for this player (companion.maxConcurrentCalls: "
                        + "their other calls fill it)"
                    : "The player is leased by " + holder) + ", and was not free after "
                    + (waitMillis / 1000L) + " s of waiting (bringWaitSeconds). Try again, or wait longer.");
            }
            context.awaitBudget(1000L, "waiting for " + holder + " to finish with " + player);
        }
    }

    /**
     * Waits while a person is at this game's keyboard or mouse: a player is never taken out of a
     * person's hands. Up to {@code waitMillis}, then refused.
     */
    private static void awaitQuiet(ToolContext context, String player, long waitMillis) throws Exception {
        long end = System.currentTimeMillis() + Math.max(0L, waitMillis);
        while (true) {
            long now = System.currentTimeMillis();
            String playing = com.micatechnologies.minecraft.mcmcp.mcp.HumanPresence.get().refusal(player, now);
            if (playing == null) {
                return;
            }
            if (now >= end) {
                throw new IllegalStateException(playing);
            }
            context.awaitBudget(1000L, "waiting for the person playing " + player + " to stop");
        }
    }

    private static void quietOrGiveBack(ToolContext context, String player, Turn turn, long waitMillis)
        throws Exception {
        try {
            awaitQuiet(context, player, waitMillis);
        }
        catch (Exception e) {
            giveTurnBack(context, player, turn);
            throw e;
        }
    }

    @javax.annotation.Nullable
    private static String leaseToken(ToolContext context) {
        String token = context.getString(com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools.LEASE_TOKEN,
            null);
        return token == null || token.trim().isEmpty() ? null : token.trim();
    }

    private static boolean holdsRemotely(ToolContext context, String player) {
        JsonObject args = new JsonObject();
        args.addProperty("op", "status");
        args.addProperty("player", player);
        try {
            JsonObject result = ClientCompanion.callServerTool("server_player_lease", args, 15_000L,
                context.getCaller().stamp());
            JsonObject structured = com.micatechnologies.minecraft.mcmcp.json.Json.getObject(result, "structuredContent");
            return !isError(result) && structured != null
                && com.micatechnologies.minecraft.mcmcp.json.Json.getBoolean(structured, "yours", false);
        }
        catch (RuntimeException e) {
            return false;
        }
    }

    /** Gives a trip's turn back. Never throws: a turn not given back runs out on its own. */
    private static void giveTurnBack(ToolContext context, String player, Turn turn) {
        if (!turn.taken) {
            return;
        }
        try {
            if (Minecraft.getMinecraft().getIntegratedServer() != null) {
                com.micatechnologies.minecraft.mcmcp.mcp.PlayerLeases.get().release(player, context.callerKey(), false);
                return;
            }
            JsonObject args = new JsonObject();
            args.addProperty("op", "release");
            args.addProperty("player", player);
            ClientCompanion.callServerTool("server_player_lease", args, 15_000L, context.getCaller().stamp());
        }
        catch (RuntimeException e) {
            // Left to run out.
        }
    }

    private static boolean isError(JsonObject result) {
        return result.has("isError") && result.get("isError").getAsBoolean();
    }

    /**
     * Whether the server refused a call only because this player's other calls fill
     * {@code companion.maxConcurrentCalls}: it passes when one of them ends. Told by the refusal's
     * {@code busy.limit}, or by its text from a server older than that.
     */
    static boolean outOfCallSlots(JsonObject result) {
        if (!isError(result)) {
            return false;
        }
        JsonObject structured = com.micatechnologies.minecraft.mcmcp.json.Json.getObject(result, "structuredContent");
        JsonObject busy = structured == null ? null : com.micatechnologies.minecraft.mcmcp.json.Json.getObject(structured, "busy");
        String limit = "companion.maxConcurrentCalls";
        return busy != null && limit.equals(com.micatechnologies.minecraft.mcmcp.json.Json.getString(busy, "limit", null))
            || ClientCompanion.textOf(result).contains(limit);
    }

    /**
     * @param slotWaitMillis how long to keep asking while the server answers that this player's other
     *                       calls fill its call slots (#194)
     */
    private static void teleport(ToolContext context, double x, double y, double z, float yaw, float pitch,
                                 boolean fly, long slotWaitMillis) throws Exception {
        Minecraft mc = Minecraft.getMinecraft();
        IntegratedServer server = mc.getIntegratedServer();
        if (server != null) {
            final java.util.UUID id = mc.player.getUniqueID();
            final CompletableFuture<Void> done = new CompletableFuture<>();
            // Taken by whichever comes first: the server thread starting the move, or this caller
            // giving up on it. A move the caller gave up on must not happen later, with the lease
            // given back and nobody left to return the player.
            final AtomicBoolean claimed = new AtomicBoolean();
            // Through MCMCP's pump like every other server-thread step, not the server's own
            // addScheduledTask (#220): that waits, with no timeout, on a lock the server thread holds
            // for as long as a scheduled task runs.
            ServerTaskPump.runLater(TaskCaller.MCMCP, () -> {
                if (!claimed.compareAndSet(false, true)) {
                    return;
                }
                try {
                    EntityPlayerMP player = server.getPlayerList().getPlayerByUUID(id);
                    if (player == null) {
                        throw new IllegalStateException("The player is not on the integrated server.");
                    }
                    player.capabilities.isFlying = fly && player.capabilities.allowFlying;
                    player.sendPlayerAbilities();
                    player.connection.setPlayerLocation(x, y, z, yaw, pitch);
                    done.complete(null);
                }
                catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            awaitLocalTeleport(mc, done, claimed);
            return;
        }
        JsonObject args = new JsonObject();
        args.addProperty("player", mc.getSession().getUsername());
        args.addProperty("x", x);
        args.addProperty("y", y);
        args.addProperty("z", z);
        args.addProperty("yaw", yaw);
        args.addProperty("pitch", pitch);
        args.addProperty("fly", fly);
        String token = leaseToken(context);
        if (token != null) {
            args.addProperty(com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools.LEASE_TOKEN, token);
        }
        long deadline = System.currentTimeMillis() + slotWaitMillis;
        long pause = 250L;
        JsonObject result;
        while (true) {
            try {
                result = ClientCompanion.callServerTool("server_teleport_player", args, 15_000L,
                    context.getCaller().stamp());
            }
            catch (IllegalStateException e) {
                if (!ClientCompanion.isConnectedForCalls()) {
                    // Nothing was sent: there is no companion to send it on.
                    throw e;
                }
                // Sent, and no answer came back (a timeout, or the connection dropped): the server
                // may still make the move.
                throw new TeleportUncertain("The server did not answer the teleport (" + e.getMessage()
                    + "), so it may still be made.");
            }
            if (!outOfCallSlots(result) || System.currentTimeMillis() + pause > deadline) {
                break;
            }
            try {
                // Alive while it waits: the orchestrator gives up on a call that is silent for 120 s.
                context.reportProgress(0, 1, "waiting for a free companion call slot on the server to move "
                    + mc.getSession().getUsername());
            }
            catch (RuntimeException e) {
                // Progress is a courtesy; the move is not.
            }
            Thread.sleep(pause);
            pause = Math.min(2_000L, pause * 2L);
        }
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            JsonObject structured = com.micatechnologies.minecraft.mcmcp.json.Json.getObject(result, "structuredContent");
            JsonObject busy = structured == null ? null : com.micatechnologies.minecraft.mcmcp.json.Json.getObject(structured, "busy");
            if (busy != null && com.micatechnologies.minecraft.mcmcp.json.Json.getBoolean(busy, "effectUnknown", false)) {
                // Started on the server and not finished when it answered: it may finish after this.
                throw new TeleportUncertain("The server started the teleport and had not finished it when it "
                    + "answered: " + ClientCompanion.textOf(result));
            }
            throw new IllegalStateException("The server refused the teleport: " + ClientCompanion.textOf(result));
        }
    }

    /**
     * A move that may still be made after this caller was told it failed: one the server started and had
     * not finished, or one it never answered. A trip sends the player home behind it rather than leave
     * them to arrive at the camera later with nobody to bring them back (#235).
     */
    static final class TeleportUncertain extends IllegalStateException {
        TeleportUncertain(String message) {
            super(message);
        }
    }

    /** The return was not made because a person took the player over: not a failure to report as one. */
    public static final class PersonTookOver extends IllegalStateException {
        PersonTookOver(String message) {
            super(message);
        }
    }

    private static final long LOCAL_TELEPORT_WAIT_MILLIS = 5_000L;

    /**
     * Waits for the integrated server to make a queued move, and takes the move back if it has not
     * started in five seconds. The pump tells nobody when it drops a plain task, as it does when the
     * server stops, so that case ends here too, as a sentence and not a wait with no end.
     *
     * @throws IllegalStateException when the move was not made; {@code claimed} is then set, so it
     *         never will be
     */
    private static void awaitLocalTeleport(Minecraft mc, CompletableFuture<Void> done, AtomicBoolean claimed)
        throws InterruptedException {
        long deadline = System.currentTimeMillis() + LOCAL_TELEPORT_WAIT_MILLIS;
        try {
            while (true) {
                try {
                    done.get(100L, TimeUnit.MILLISECONDS);
                    return;
                }
                catch (TimeoutException e) {
                    if (System.currentTimeMillis() >= deadline) {
                        break;
                    }
                    // A paused game's server does not tick, and the pump has it drain only on an
                    // offer made a second or more after its last tick. A move queued inside that
                    // second would sit until the game resumed, so offer again while it is paused.
                    if (mc.isGamePaused()) {
                        ServerTaskPump.kickIfPaused();
                    }
                }
            }
            if (claimed.compareAndSet(false, true)) {
                throw new IllegalStateException("The integrated server did not start the teleport within "
                    + (LOCAL_TELEPORT_WAIT_MILLIS / 1000L) + " seconds (it is stopping, or far behind); the "
                    + "player was not moved by it.");
            }
            // Started on the server thread, so it will end: one more wait for how.
            try {
                done.get(LOCAL_TELEPORT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            }
            catch (TimeoutException e) {
                throw new TeleportUncertain("The integrated server started the teleport and had not "
                    + "finished it " + (2L * LOCAL_TELEPORT_WAIT_MILLIS / 1000L) + " seconds on; where the "
                    + "player is now is not known.");
            }
        }
        catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof IllegalStateException) {
                throw (IllegalStateException) cause;
            }
            throw new IllegalStateException("The teleport failed on the integrated server: " + cause, cause);
        }
        catch (InterruptedException e) {
            claimed.compareAndSet(false, true);
            throw e;
        }
    }

    /** Waits up to ten seconds for this client to have the player at a spot and its chunk loaded. */
    private static void waitUntilAt(ToolContext context, double x, double y, double z) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            boolean there = context.<Boolean>onGameThread(() -> {
                Minecraft mc = Minecraft.getMinecraft();
                return mc.player != null && mc.world != null
                    && mc.player.getDistanceSq(x, y, z) < 4.0D
                    && !mc.world.getChunk((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4).isEmpty();
            });
            if (there) {
                return;
            }
            Thread.sleep(100L);
        }
        throw new IllegalStateException("The player did not arrive at " + Math.round(x) + " " + Math.round(y) + " "
            + Math.round(z) + " within ten seconds.");
    }
}
