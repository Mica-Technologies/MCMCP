package com.micatechnologies.minecraft.mcmcp.chunkload;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.game.ServerLoad;
import com.micatechnologies.minecraft.mcmcp.game.ServerTaskPump;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.game.TaskCaller;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.perf.IdlePause;
import com.micatechnologies.minecraft.mcmcp.perf.TickClock;
import com.micatechnologies.minecraft.mcmcp.tools.WorldHeight;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.ForgeChunkManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * The one way MCMCP loads a chunk that is not already in memory.
 *
 * <h2>Why one gatekeeper</h2>
 *
 * A chunk load on a server is not free: from disk it costs about half a millisecond of the tick
 * for a vanilla chunk, more for a modded one; a chunk that was never generated costs twenty, and
 * Forge's force-loading generates without asking — 25 at once froze one tick for 519 ms in testing.
 * And a loaded chunk stays in memory until the next autosave unless someone gives it back. An agent
 * surveying a district, unrationed, would raise the server's memory and lower its tick rate for as
 * long as it worked. So every load MCMCP causes goes through here, and here:
 *
 * <ul>
 *   <li>only the chunks a call needs are loaded, and never one that was not generated;</li>
 *   <li>loads are paced per tick, and budgeted per minute for the server and for each caller;</li>
 *   <li>the server's tick time and memory are watched, and loading slows, pauses, and — if the server
 *       stays in trouble — gives back what it holds;</li>
 *   <li>a chunk MCMCP loaded is handed back to the server to unload as soon as nothing of MCMCP's
 *       needs it, instead of waiting for the autosave; a chunk a player can see is never touched. The
 *       exception is a chunk sent to a client for a screenshot's view, which lingers a minute at most
 *       ({@link ChunkLinger}): a contact sheet goes back to the places it drew.</li>
 * </ul>
 *
 * <p>In a Cubic Chunks world a column holds no blocks: they are in 16-cubed cubes, which loading a column
 * does not load. A call that names a y range ({@link CubeRequest}) has the saved cubes in that range
 * loaded too, after its columns and in the same budget, with {@link CubeLoader}, which never generates
 * (#252). The hold carries them: forcing the column is what keeps them (Cubic Chunks never unloads a cube
 * of a force-loaded column), and once the last hold of the column ends Cubic Chunks' own collector
 * unloads them. They count toward no hold cap; {@code chunks.maxCubesPerCall} bounds them per call.
 *
 * <p>The one exception is {@link ChunkPregen}, which generates on purpose for
 * {@code server_pregen_chunks} and is paced by its caller in chunks per tick.
 *
 * <h2>Threads</h2>
 *
 * The ledger, the tickets and the queue are the server thread's alone. A tool asks from its worker
 * through {@link #acquire}, which schedules the admission onto the server thread and then waits for
 * the server ticks to load the chunks.
 */
public final class ChunkLoadGovernor {

    /** At most this many requests may wait for loads at once; more are refused as saturated. */
    private static final int MAX_QUEUED_REQUESTS = 64;

    /** At most this many ungenerated or unloaded chunk coordinates are listed in a result. */
    private static final int MAX_LISTED = 16;

    /** A read inside a hold whose lease ends within this says so. */
    private static final long LEASE_WARNING_MILLIS = 120_000L;

    private static final HoldLedger LEDGER = new HoldLedger();
    private static final LoadBudget BUDGET = new LoadBudget();
    /** Chunks loaded for a camera, left in memory a while after they are given back. */
    private static final ChunkLinger LINGER = new ChunkLinger();
    private static final ServerHealth HEALTH = new ServerHealth();
    /**
     * The same readings against health.holdJobsMspt and health.refuseWritesMspt: what jobs, calls that
     * change the world and the ops' alerts go by ({@link ServerLoad}). Looser than chunk loading's,
     * since refusing an agent's write costs far more than loading a chunk a little later.
     */
    private static final ServerHealth CALLS = new ServerHealth();
    private static final Deque<Request> QUEUE = new ArrayDeque<>();
    private static final Map<Integer, List<ForgeChunkManager.Ticket>> TICKETS = new HashMap<>();
    private static final Map<HoldLedger.Place, ForgeChunkManager.Ticket> FORCED = new HashMap<>();
    private static final List<String> SHED_LOG = new ArrayList<>();

    private static int ticks;

    /** Server thread: when the health was last measured. */
    private static long lastMeasuredMillis;

    /** Server thread: when this server's first tick was seen, by nanoTime; 0 before it. */
    private static long firstTickNanos;

    /** Server thread: when ticks were last seen resuming after a pause the watchdog called idle; 0 before. */
    private static long resumedNanos;

    private ChunkLoadGovernor() {
    }

    /**
     * The real TPS over a window that never reaches back into a deliberate pause. A pause mod stops the
     * ticks this counts, so the first measurement after the last player's return read near 0 TPS: the
     * server was called overloaded in red to the op who had just joined, and back to OK a few seconds
     * later. The window starts at the latest of the first tick, the end of a declared pause, and a
     * measurement taken while the watchdog still said idle (its poll lags the first tick back).
     */
    private static double realTpsSincePause(long nowNanos) {
        if (ServerLoad.idleReason() != null) {
            resumedNanos = nowNanos;
        }
        long since = firstTickNanos;
        long declaredEnd = IdlePause.resumedAtNanos(since);
        if (declaredEnd - since > 0L) {
            since = declaredEnd;
        }
        if (resumedNanos != 0L && resumedNanos - since > 0L) {
            since = resumedNanos;
        }
        return ServerLoad.realTps(TickClock.SERVER, nowNanos, since);
    }

    /** Registers the ticket callback (required before any ticket) and the event handlers. Init. */
    public static void init() {
        ForgeChunkManager.setForcedChunkLoadingCallback(Mcmcp.instance, (tickets, world) -> {
            // MCMCP keeps nothing loaded across a restart: whatever was held is released, and an
            // agent that still needs it asks again.
            for (ForgeChunkManager.Ticket ticket : tickets) {
                ForgeChunkManager.releaseTicket(ticket);
            }
            if (!tickets.isEmpty()) {
                Mcmcp.LOGGER.info("MCMCP released " + tickets.size() + " chunk ticket(s) left from before the "
                    + "restart in dimension " + world.provider.getDimension() + ".");
            }
        });
        MinecraftForge.EVENT_BUS.register(new Events());
        // An emergency stop gives back every hold an agent asked for (#219): whatever went wrong, the
        // server should not go on keeping regions in memory for it. Holds of calls still running end
        // with their calls, which the stop refuses at their next step.
        com.micatechnologies.minecraft.mcmcp.game.Estop.addListener((now, before) -> {
            if (now != null && before == null && now.source == com.micatechnologies.minecraft.mcmcp.game.Estop.Source.LOCAL
                && ServerThreadBridge.server() != null) {
                ServerTaskPump.runLater(TaskCaller.MCMCP, () -> {
                    int released = 0;
                    for (HoldLedger.Hold hold : new java.util.ArrayList<>(LEDGER.holds())) {
                        if (!hold.temporary) {
                            releaseNow(hold.id, "the emergency stop was set");
                            released++;
                        }
                    }
                    if (released > 0) {
                        Mcmcp.LOGGER.warn("MCMCP released " + released + " chunk hold(s) for the emergency stop.");
                    }
                });
            }
        });
    }

    /**
     * Who submitted a job, for its owner and its slots: one key per player, one for the endpoint. Not
     * what holds are keyed by; that is {@link #holdCallerOf}.
     */
    public static String callerOf(Principal principal) {
        return principal.isCompanion() ? "player:" + principal.getPlayerId() : "endpoint";
    }

    /**
     * Who a call's chunk holds belong to, for the caps and ownership (#121, #142, #214): one agent, on
     * the endpoint or of a companion player, or one background job. See {@link HoldLedger}'s scopes
     * for what each counts toward.
     */
    public static String holdCallerOf(ToolContext context) {
        return context.callerKey();
    }

    /**
     * How long a call refused by a hold cap that calls in progress fill waits in {@link #LINE} for them to
     * give chunks back. Bounded well inside the orchestrator's per-call limit, since a tiled read may
     * wait this long for each of its pieces.
     */
    static final long CAP_WAIT_MILLIS = 30_000L;

    /** The calls waiting for room under a hold cap, in the order they asked (#214). Server thread. */
    private static final AdmissionLine<Waiting> LINE = new AdmissionLine<>();

    /** Server thread: the ledger version and time the line was last walked at. */
    private static long lineWalkedAtVersion = -1L;
    private static long lineWalkedAtMillis;

    /** The caps as configured now: read live, per admission. */
    public static HoldLedger.Caps caps() {
        return new HoldLedger.Caps(McmcpConfig.getChunkMaxHeld(), McmcpConfig.getChunkMaxHeldPerPlayer(),
            McmcpConfig.getChunkMaxHeldPerCaller());
    }

    /** A call waiting in {@link #LINE}; its future gets the {@link Request} once admitted, or a {@link Busy}. */
    private static final class Waiting {

        final String caller;
        @Nullable
        final String label;
        @Nullable
        final String tool;
        final int dimension;
        final Set<Long> chunks;
        final boolean temporary;
        final long idleMillis;
        final long maxMillis;
        final AtomicLong callEnded;
        @Nullable
        final CubeRequest cubes;
        final CompletableFuture<Object> admitted = new CompletableFuture<>();
        volatile AdmissionLine.Entry<Waiting> entry;

        Waiting(String caller, @Nullable String label, @Nullable String tool, int dimension, Set<Long> chunks,
                boolean temporary, long idleMillis, long maxMillis, AtomicLong callEnded, @Nullable CubeRequest cubes) {
            this.caller = caller;
            this.label = label;
            this.tool = tool;
            this.dimension = dimension;
            this.chunks = chunks;
            this.temporary = temporary;
            this.idleMillis = idleMillis;
            this.maxMillis = maxMillis;
            this.callEnded = callEnded;
            this.cubes = cubes;
        }

        /**
         * The call stops waiting: the next walk drops it, and if it was admitted meanwhile, its hold is
         * given straight back. From any thread.
         */
        void abandon(String why) {
            AdmissionLine.Entry<Waiting> mine = entry;
            if (mine != null) {
                mine.abandon();
            }
            admitted.thenAccept(result -> {
                if (result instanceof Request) {
                    release(((Request) result).hold.id, why);
                }
            });
        }
    }

    /** How long a call that gave up waiting for loads waits for the server thread to hear of it. */
    private static final long GIVE_UP_MILLIS = 15_000L;

    // ------------------------------------------------------------------
    // Asking for chunks
    // ------------------------------------------------------------------

    /** Why loading was refused or given up on, as the structured {@code busy} block. */
    public static final class Busy extends Exception {

        private static final long serialVersionUID = 1L;

        private final transient JsonObject busy;

        Busy(String message, JsonObject busy) {
            super(message);
            this.busy = busy;
        }

        /** The tool error a caller returns: the message, with {@code {"busy": {...}}} beside it. */
        public ToolResult toResult() {
            JsonObject structured = new JsonObject();
            structured.add("busy", busy);
            return ToolResult.error(getMessage()).withStructured(structured);
        }
    }

    /** What getting the chunks cost; becomes a result's {@code chunks} block. */
    public static final class Outcome {

        public final String holdId;
        public final int inBox;
        int loaded;
        int alreadyLoaded;
        int held;
        int ungenerated;
        long waitedMillis;
        final List<Long> ungeneratedChunks = new ArrayList<>();
        /** When the call was done with the hold, or 0 while it is not; see {@link HoldLedger.Hold#callEndedAt}. */
        final AtomicLong callEnded;
        /** Whether the chunks this hold loaded linger once it is given back ({@link ChunkLinger}). */
        volatile boolean linger;
        /** Whether the world is a Cubic Chunks one: only then is there a {@code cubes} block (#252). */
        boolean cubic;
        /** Whether the call named a y range to load cubes for. */
        boolean cubesAsked;
        long cubesInBox;
        int cubesLoaded;
        int cubesAlreadyLoaded;
        int cubesNotSaved;
        int cubesFailed;

        /**
         * Lets the chunks this hold loaded stay in memory for a while after it is given back, for a call
         * that sends them to a client for a view ({@link ChunkLinger}). Before the release.
         */
        public void lingerOnRelease() {
            linger = true;
        }

        Outcome(String holdId, int inBox, AtomicLong callEnded) {
            this.holdId = holdId;
            this.inBox = inBox;
            this.callEnded = callEnded;
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("inBox", inBox);
            json.addProperty("loaded", loaded);
            json.addProperty("alreadyLoaded", alreadyLoaded);
            json.addProperty("held", held);
            json.addProperty("unloaded", 0);
            json.addProperty("ungenerated", ungenerated);
            json.addProperty("waitedMs", waitedMillis);
            if (!ungeneratedChunks.isEmpty()) {
                json.add("ungeneratedChunks", chunkList(ungeneratedChunks));
            }
            if (cubic) {
                json.add("cubes", cubesJson(cubesAsked, cubesInBox, cubesLoaded, cubesAlreadyLoaded, cubesNotSaved,
                    cubesFailed));
            }
            return json;
        }
    }

    /**
     * A {@code chunks} block's {@code cubes}, in a Cubic Chunks world (#252): of the cubes the call's y
     * range covers, how many were loaded from the save, were in memory already, and are not in the save,
     * so were not loaded (never generated, or in a column never generated). A world that is not cubic has
     * no such block, so its replies are as they were.
     */
    static JsonObject cubesJson(boolean asked, long inBox, int loaded, int alreadyLoaded, int notSaved, int failed) {
        JsonObject json = new JsonObject();
        if (!asked) {
            json.addProperty("inBox", 0);
            json.addProperty("note", "This call names no y range, so its columns were loaded and none of the "
                + "cubes in them: only cubes already loaded are read or written.");
            return json;
        }
        json.addProperty("inBox", inBox);
        json.addProperty("loaded", loaded);
        json.addProperty("alreadyLoaded", alreadyLoaded);
        json.addProperty("notSaved", notSaved);
        if (failed > 0) {
            json.addProperty("unreadable", failed);
        }
        return json;
    }

    /**
     * What a tiled read's pieces cost together (#167): their outcomes summed, as one {@code chunks}
     * block with the tiling beside it. A chunk on two pieces' edges is counted on each.
     */
    public static final class Tally {

        private final int inBox;
        private final int tiles;
        private final int tileChunks;
        private int done;
        private int loaded;
        private int alreadyLoaded;
        private int held;
        private int ungenerated;
        private long waitedMillis;
        private final List<Long> ungeneratedChunks = new ArrayList<>();
        private boolean cubic;
        private boolean cubesAsked;
        private long cubesInBox;
        private int cubesLoaded;
        private int cubesAlreadyLoaded;
        private int cubesNotSaved;
        private int cubesFailed;

        public Tally(int inBox, int tiles, int tileChunks) {
            this.inBox = inBox;
            this.tiles = tiles;
            this.tileChunks = tileChunks;
        }

        public void add(Outcome outcome) {
            done++;
            loaded += outcome.loaded;
            alreadyLoaded += outcome.alreadyLoaded;
            held += outcome.held;
            ungenerated += outcome.ungenerated;
            waitedMillis += outcome.waitedMillis;
            cubic |= outcome.cubic;
            cubesAsked |= outcome.cubesAsked;
            cubesInBox += outcome.cubesInBox;
            cubesLoaded += outcome.cubesLoaded;
            cubesAlreadyLoaded += outcome.cubesAlreadyLoaded;
            cubesNotSaved += outcome.cubesNotSaved;
            cubesFailed += outcome.cubesFailed;
            for (long chunk : outcome.ungeneratedChunks) {
                if (ungeneratedChunks.size() < 256) {
                    ungeneratedChunks.add(chunk);
                }
            }
        }

        public int done() {
            return done;
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("inBox", inBox);
            json.addProperty("loaded", loaded);
            json.addProperty("alreadyLoaded", alreadyLoaded);
            json.addProperty("held", held);
            json.addProperty("unloaded", 0);
            json.addProperty("ungenerated", ungenerated);
            json.addProperty("waitedMs", waitedMillis);
            if (!ungeneratedChunks.isEmpty()) {
                json.add("ungeneratedChunks", chunkList(ungeneratedChunks));
            }
            if (cubic) {
                json.add("cubes", cubesJson(cubesAsked, cubesInBox, cubesLoaded, cubesAlreadyLoaded, cubesNotSaved,
                    cubesFailed));
            }
            json.addProperty("tiles", tiles);
            json.addProperty("tilesRead", done);
            json.addProperty("tileChunks", tileChunks);
            json.addProperty("tiledBecause", "a load: true read holds at most chunks.readTileChunks chunks at "
                + "a time, so it was read a piece at a time, each given back before the next");
            return json;
        }
    }

    private static final class Request {

        final HoldLedger.Hold hold;
        final Outcome outcome;
        final Deque<Long> pending;
        final CompletableFuture<Outcome> done = new CompletableFuture<>();
        final long startedMillis;
        /**
         * Set when the call stopped waiting on a server thread that did not answer. Its caller was never
         * given the hold's id, so whenever the thread next runs MCMCP's work the hold is given back,
         * loaded or not: a hold nobody can name is a hold nobody can release (#219).
         */
        volatile boolean abandoned;
        /**
         * In a Cubic Chunks world, the cubes the call asked for (#252); null when it asked for none or the
         * world is not cubic, and then nothing below is used. A column's cubes are queued once the column is
         * in memory and forced, and loaded after the columns, in the same budget.
         */
        @Nullable
        final CubeRequest cubes;
        /** Columns in memory whose cubes are still to be looked at. Server thread. */
        final Deque<Long> cubeColumns = new ArrayDeque<>();
        /** The column being worked through, its cube ys, and the next one. Server thread. */
        long cubeColumn;
        int[] cubeYs = new int[0];
        int cubeAt;
        /** Cube loads already paid for in the budget and not yet made ({@link CubeRequest#CUBES_PER_LOAD}). */
        int cubeCredit;
        /** Cubes still to be looked at, for the worker's progress and patience. */
        volatile long cubesLeft;

        Request(HoldLedger.Hold hold, Outcome outcome, Deque<Long> pending, long startedMillis,
                @Nullable CubeRequest cubes) {
            this.hold = hold;
            this.outcome = outcome;
            this.pending = pending;
            this.startedMillis = startedMillis;
            this.cubes = cubes;
        }

        /** Columns and cubes still to get: what the worker measures progress by. */
        int left() {
            return pending.size() + (int) Math.min(Integer.MAX_VALUE, Math.max(0L, cubesLeft));
        }

        /** Whether every column and every cube asked for has been seen to. Server thread. */
        boolean finished() {
            return pending.isEmpty() && cubeColumns.isEmpty() && cubeAt >= cubeYs.length;
        }

        /** A column of this request is in memory and forced: its cubes may be loaded now. Server thread. */
        void columnReady(long chunk) {
            if (cubes != null && cubes.count(chunk) > 0L) {
                cubeColumns.addLast(chunk);
            }
        }

        /** A column of this request was never generated: none of its cubes is saved. Server thread. */
        void columnMissing(long chunk) {
            if (cubes != null) {
                long count = cubes.count(chunk);
                outcome.cubesNotSaved += (int) Math.min(Integer.MAX_VALUE, count);
                cubesLeft -= count;
            }
        }
    }

    /**
     * Holds {@code chunks} loaded for the caller, loading what is not loaded at the governor's pace,
     * and returns once they are in memory. Blocks the calling worker; never call it on the server
     * thread.
     *
     * @param temporary true for a single call's {@code load: true}, released by {@link #release} when
     *                  the call ends; false for a hold that lasts until it idles out or is released
     * @throws Busy when a limit refuses it, the queue is full, or the server stayed too busy to load
     *              within {@code chunks.maxWaitSeconds}; the hold is released in each case
     */
    public static Outcome acquire(ToolContext context, final int dimension, final Set<Long> chunks,
                                  final boolean temporary, final long idleMillis, final long maxMillis) throws Busy {
        return acquire(context, dimension, chunks, temporary, idleMillis, maxMillis, null);
    }

    /**
     * As above, and in a Cubic Chunks world the saved cubes {@code cubes} names in those columns too (#252):
     * loaded from the save, never generated, carried by the hold and given back with it. Refused before
     * anything loads when they are more than chunks.maxCubesPerCall. In any other world {@code cubes} is
     * ignored.
     *
     * @param cubes the cubes to load, or null for none
     */
    public static Outcome acquire(ToolContext context, final int dimension, final Set<Long> chunks,
                                  final boolean temporary, final long idleMillis, final long maxMillis,
                                  @Nullable final CubeRequest cubes) throws Busy {
        // It waits for server ticks to load the chunks, and on the server thread those never come.
        MinecraftServer running = ServerThreadBridge.server();
        if (running != null && running.isCallingFromMinecraftThread()) {
            throw new IllegalStateException("ChunkLoadGovernor.acquire was called on the server thread, where "
                + "waiting for chunk loads would wait forever. Call it from the tool's worker.");
        }
        final String caller = holdCallerOf(context);
        // A player's agents are named too: their listing shows each other's holds, and "which agent" is
        // the question it answers (#192). A job's hold is named by its job key.
        final String label = context.getHoldCaller() != null ? null : context.getCaller().label();
        // With the call's id, so a hold a call is still taking can be traced to the call and cancelled
        // with server_job_cancel (#229).
        final String tool = context.getToolName() == null || context.getActivityCall() == 0L ? context.getToolName()
            : context.getToolName() + " (" + com.micatechnologies.minecraft.mcmcp.mcp.ToolActivity.CALL_PREFIX
                + context.getActivityCall() + ")";
        final long started = System.currentTimeMillis();
        // A call's own hold has no idle timer, only a lease longer than any call runs: what ends it is the
        // call, through release(Outcome), and callEnded says when that has happened.
        final long lease = temporary ? temporaryLeaseMillis() : maxMillis;
        final AtomicLong callEnded = new AtomicLong();
        try {
            return acquire(context, caller, label, tool, dimension, chunks, temporary, idleMillis, lease, started,
                callEnded, cubes);
        }
        catch (Busy | RuntimeException e) {
            endCall(callEnded);
            throw e;
        }
    }

    /** A busy block that names the hold the failed call had taken, and says it is given back. */
    private static JsonObject releasedHold(JsonObject busy, String holdId) {
        busy.addProperty("holdId", holdId);
        busy.addProperty("holdReleased", true);
        return busy;
    }

    /** Marks a call as done with its hold, the first time only. */
    private static void endCall(AtomicLong callEnded) {
        callEnded.compareAndSet(0L, System.currentTimeMillis());
    }

    /**
     * A temporary hold's lease: the longest a hold may ask for, and never under an hour, so it outlives
     * any call — a test run as a job lasts up to 30 minutes — and still ends if its release was lost.
     */
    static long temporaryLeaseMillis() {
        return Math.max(3_600L, McmcpConfig.getChunkHoldLongestLeaseSeconds()) * 1000L;
    }

    private static Outcome acquire(ToolContext context, final String caller, @Nullable final String label,
                                   @Nullable final String tool, final int dimension, final Set<Long> chunks, final boolean temporary,
                                   final long idleMillis, final long maxMillis, final long started,
                                   final AtomicLong callEnded, @Nullable final CubeRequest cubes) throws Busy {
        // If this call stops waiting while admit runs, the hold admit takes is nobody's: give it back as
        // soon as admit ends (#132). If it stops waiting before admit starts, admit never runs.
        Object admitted = context.onGameThreadWithCleanup(() -> admit(caller, label, tool, dimension, chunks,
            temporary, idleMillis, maxMillis, System.currentTimeMillis(), callEnded, cubes), orphan -> {
                endCall(callEnded);
                if (orphan instanceof Request) {
                    releaseNow(((Request) orphan).hold.id, "its call stopped waiting for the server thread");
                }
                else if (orphan instanceof Waiting) {
                    ((Waiting) orphan).abandon("its call stopped waiting for the server thread");
                }
            });
        if (admitted instanceof Waiting) {
            admitted = awaitRoom(context, (Waiting) admitted);
        }
        if (admitted instanceof Busy) {
            throw (Busy) admitted;
        }
        Request request = (Request) admitted;
        // The wait is measured from the last chunk this request got, not from when it asked: several
        // calls sharing one player's budget each move slowly, and a read that is still moving is not
        // stuck (#77).
        long patience = McmcpConfig.getChunkMaxWaitSeconds() * 1000L;
        long lastProgress = started;
        // Cubes too (#252): a request loading its cubes is moving, and must not be given up as stuck.
        int total = request.left();
        int lastLeft = total;
        boolean gaveUp = false;
        long gaveUpAt = 0L;
        boolean wasInterrupted = false;
        try {
            while (true) {
                try {
                    Outcome outcome = request.done.get(250L, TimeUnit.MILLISECONDS);
                    outcome.waitedMillis = System.currentTimeMillis() - started;
                    return outcome;
                }
                catch (TimeoutException waiting) {
                    long now = System.currentTimeMillis();
                    int leftNow = request.left();
                    if (leftNow < lastLeft) {
                        lastLeft = leftNow;
                        lastProgress = now;
                    }
                    if (context.getCancellation().isCancelled() || now - lastProgress > patience) {
                        // Once: on a server too far behind to run it soon, one more task every 250 ms for the
                        // same request only adds to the queue it is stuck behind.
                        if (!gaveUp) {
                            gaveUp = true;
                            gaveUpAt = now;
                            giveUp(request, context.getCancellation().isCancelled() ? "cancelled" : null);
                        }
                        else if (now - gaveUpAt > GIVE_UP_MILLIS) {
                            // The server thread has not even run the give-up: it is stalled. Stop waiting
                            // for it; the give-up still releases the hold when it runs, and if it never
                            // does, the hold reads as its call's gone and is expired (#132).
                            request.abandoned = true;
                            // Queued again: the first give-up does nothing if the load has finished by the
                            // time the thread comes back, and the hold would then be left for nobody.
                            release(request.hold.id, "its call stopped waiting on a server thread that did not answer");
                            throw new Busy("The server thread did not respond while this call waited for its "
                                + "chunks; it is " + ServerLoad.describe() + ". Nothing is left held for this call: "
                                + "its hold (" + request.hold.id + ") is given back as soon as the thread runs again. "
                                + "Retry after busy.retryAfterMs.",
                                releasedHold(ServerLoad.busy("server_overloaded"), request.hold.id));
                        }
                    }
                    else if (total > 0) {
                        int left = request.left();
                        context.reportProgress(Math.max(0, total - left), total, (request.cubes == null ? "Loading chunks: "
                            : "Loading chunks and cubes: ") + Math.max(0, total - left) + " of " + total);
                    }
                }
                catch (InterruptedException interrupted) {
                    // Not re-flagged until this returns: with the flag set, every get() would throw at once and
                    // this loop would spin until the server thread got round to the give-up.
                    wasInterrupted = true;
                    if (!gaveUp) {
                        gaveUp = true;
                        giveUp(request, "cancelled");
                    }
                }
                catch (ExecutionException failed) {
                    if (failed.getCause() instanceof Busy) {
                        // Whoever failed it released the hold.
                        throw (Busy) failed.getCause();
                    }
                    release(request.hold.id, "its call failed while its chunks loaded");
                    throw new IllegalStateException(failed.getCause());
                }
            }
        }
        finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Waits, on the worker, for a call in the line to be admitted: a {@link Request} once it is, or the
     * {@link Busy} it was turned away with. A cancel leaves the line at once.
     */
    private static Object awaitRoom(ToolContext context, Waiting waiting) {
        // The line's own deadline ends the wait; this one is for a server thread that never walks it.
        long giveUpAt = System.currentTimeMillis() + CAP_WAIT_MILLIS + GIVE_UP_MILLIS;
        boolean wasInterrupted = false;
        try {
            while (true) {
                if (context.getCancellation().isCancelled() || wasInterrupted) {
                    waiting.abandon("its call was cancelled while waiting for room");
                    return new Busy("The call was cancelled while waiting for room under a hold cap.",
                        busy("released", null, 0L));
                }
                if (System.currentTimeMillis() > giveUpAt) {
                    waiting.abandon("the server thread did not admit it");
                    return new Busy("The server thread did not respond while this call waited for room under a "
                        + "hold cap; it is " + ServerLoad.describe() + ". Retry after busy.retryAfterMs.",
                        ServerLoad.busy("server_overloaded"));
                }
                try {
                    return waiting.admitted.get(250L, TimeUnit.MILLISECONDS);
                }
                catch (TimeoutException stillWaiting) {
                    AdmissionLine.Entry<Waiting> entry = waiting.entry;
                    HoldLedger.CapRefusal refusal = entry == null ? null : entry.refusal();
                    context.reportProgress(0, 1, refusal != null
                        ? "Waiting for room under " + refusal.limit + " (" + refusal.scopeHeldChunks + " of "
                        + refusal.cap + " held, " + refusal.adding + " needed)"
                        : "Waiting behind another call for room under a hold cap");
                }
                catch (InterruptedException interrupted) {
                    wasInterrupted = true;
                }
                catch (ExecutionException failed) {
                    throw new IllegalStateException(failed.getCause());
                }
            }
        }
        finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Fails a request still waiting, from its worker; the server thread releases its hold. */
    private static void giveUp(final Request request, @Nullable final String why) {
        MinecraftServer server = ServerThreadBridge.server();
        if (server == null) {
            request.done.completeExceptionally(new Busy("The server stopped.", busy("stopped", null, 0L)));
            return;
        }
        ServerTaskPump.runLater(TaskCaller.MCMCP, () -> {
            if (request.done.isDone()) {
                return;
            }
            QUEUE.remove(request);
            releaseNow(request.hold.id, "it gave up waiting");
            request.done.completeExceptionally(new Busy("cancelled".equals(why)
                ? "The call was cancelled while waiting for chunks to load."
                : "No chunk of this call's " + request.left() + " still to load came in "
                    + "chunks.maxWaitSeconds (" + McmcpConfig.getChunkMaxWaitSeconds() + " s); " + QUEUE.size()
                    + " call(s) are waiting for loads. Retry after busy.retryAfterMs, or run long reads as a job, "
                    + "which waits as long as it needs.", busy(HEALTH.state() == ServerHealth.State.OK ? "throttled"
                    : HEALTH.state().name().toLowerCase(java.util.Locale.ROOT), null,
                    retryAfter(request.hold.caller))));
        });
    }

    /** Server thread: limits, the hold itself, and what is already loaded. */
    private static Object admit(String caller, @Nullable String label, @Nullable String tool, int dimension,
                                Set<Long> chunks,
                                boolean temporary, long idleMillis, long maxMillis, long nowMillis,
                                AtomicLong callEnded, @Nullable CubeRequest cubes) {
        if (callEnded.get() != 0L) {
            // The call left while this waited its turn; take nothing for it.
            return new Busy("The call ended before its chunks were admitted.", busy("released", null, 0L));
        }
        WorldServer world = DimensionManager.getWorld(dimension);
        if (world == null) {
            return new Busy("Dimension " + dimension + " is not loaded.", busy("limit", "dimension", 0L));
        }
        // Cubes count toward no hold cap (they ride on their column's hold); a tall box is bounded here
        // instead, before anything is held or loaded (#252). Only in a cubic world: anywhere else the
        // request is ignored, and a vanilla read of y 0 to 255 is never refused for it.
        if (cubes != null && WorldHeight.isCubic(world)) {
            String tooMany = cubes.refusal(chunks, McmcpConfig.getChunkMaxCubesPerCall());
            if (tooMany != null) {
                return new Busy(tooMany, busy("limit", LIMIT_CUBES_PER_CALL, 0L));
            }
        }
        HoldLedger.Caps caps = caps();
        HoldLedger.CapRefusal cap = LEDGER.checkCaps(caller, dimension, chunks, caps);
        if (cap != null && !cap.mayClear) {
            // Only lasting holds stand in its way: nothing ends soon enough to wait for.
            return capBusy(cap, nowMillis, 0L);
        }
        // Room that has come free for a waiter is theirs first, or a tiled read giving a piece back would
        // take it straight back and the waiter never get in (#214). A waiter it does not fit yet reserves
        // nothing, so a small call is never stalled behind a big one.
        if (cap != null || LINE.mustYield(LEDGER, caps, caller, dimension, chunks)) {
            if (LINE.size() >= MAX_QUEUED_REQUESTS) {
                return new Busy("MCMCP chunk loading is saturated: " + LINE.size() + " calls are waiting for room "
                    + "under a hold cap.", busy("saturated", null, retryAfter(caller)));
            }
            Waiting waiting = new Waiting(caller, label, tool, dimension, chunks, temporary, idleMillis, maxMillis,
                callEnded, cubes);
            // Only its own refusal, never the waiter's it yields to: told as its own, another caller's
            // counts read as "you hold 510" again (#192).
            waiting.entry = LINE.join(caller, dimension, chunks, nowMillis, CAP_WAIT_MILLIS, waiting, cap);
            return waiting;
        }
        return take(world, caller, label, tool, dimension, chunks, temporary, idleMillis, maxMillis, nowMillis,
            callEnded, cubes);
    }

    /** The config key of the per-call cube limit, as a refusal's {@code busy.limit} names it. */
    public static final String LIMIT_CUBES_PER_CALL = "chunks.maxCubesPerCall";

    /** Whether dimension {@code dimension} is a Cubic Chunks world. Server thread. */
    public static boolean isCubic(int dimension) {
        return WorldHeight.isCubic(DimensionManager.getWorld(dimension));
    }

    /** Server thread: ends the waits of every call {@code key} covers, for a logout or lost access. */
    private static void leaveLine(String key, String why) {
        for (AdmissionLine.Entry<Waiting> entry : LINE.removeCovered(key)) {
            entry.payload.admitted.complete(new Busy("The call stopped waiting for room: " + why + ".",
                busy("released", null, 0L)));
        }
    }

    /** Server thread: walks the line, admitting the calls that now fit, in order (#214). */
    private static void admitWaiting(final long nowMillis) {
        if (LINE.size() == 0) {
            return;
        }
        // Each walk counts every waiter's caps. Only a change to what is held can let anyone in, so walk
        // then, and twice a second besides for deadlines, cancels and a cap changed by /mcmcp reload.
        long version = LEDGER.version();
        if (version == lineWalkedAtVersion && nowMillis - lineWalkedAtMillis < 500L) {
            return;
        }
        lineWalkedAtVersion = version;
        lineWalkedAtMillis = nowMillis;
        LINE.walk(LEDGER, caps(), nowMillis, new AdmissionLine.Outcomes<Waiting>() {
            @Override
            public void admit(AdmissionLine.Entry<Waiting> entry) {
                Waiting waiting = entry.payload;
                Object result;
                if (waiting.callEnded.get() != 0L) {
                    result = new Busy("The call ended before its chunks were admitted.", busy("released", null, 0L));
                }
                else {
                    WorldServer world = DimensionManager.getWorld(waiting.dimension);
                    result = world == null
                        ? new Busy("Dimension " + waiting.dimension + " is not loaded.", busy("limit", "dimension", 0L))
                        : take(world, waiting.caller, waiting.label, waiting.tool, waiting.dimension, waiting.chunks,
                            waiting.temporary, waiting.idleMillis, waiting.maxMillis, nowMillis, waiting.callEnded,
                            waiting.cubes);
                }
                waiting.admitted.complete(result);
            }

            @Override
            public void turnAway(AdmissionLine.Entry<Waiting> entry, @Nullable HoldLedger.CapRefusal refusal,
                                 boolean timedOut) {
                long waited = nowMillis - entry.joinedMillis;
                Busy busy;
                if (refusal != null) {
                    busy = capBusy(refusal, nowMillis, timedOut ? waited : 0L);
                }
                else {
                    busy = new Busy("Waited " + waited / 1000L + " s behind other calls for room under a hold cap "
                        + "and did not get in. Retry after busy.retryAfterMs.", busy("limit", null, 2_000L));
                }
                entry.payload.admitted.complete(busy);
            }
        });
    }

    /** Server thread: takes the hold, forces what is in memory, and queues what must load. */
    private static Object take(WorldServer world, String caller, @Nullable String label, @Nullable String tool,
                               int dimension, Set<Long> chunks, boolean temporary, long idleMillis, long maxMillis,
                               long nowMillis, AtomicLong callEnded, @Nullable CubeRequest cubes) {
        if (QUEUE.size() >= MAX_QUEUED_REQUESTS) {
            return new Busy("MCMCP chunk loading is saturated: " + QUEUE.size() + " requests are waiting.",
                busy("saturated", null, retryAfter(caller)));
        }

        HoldLedger.Hold hold = LEDGER.create(caller, dimension, chunks, temporary, nowMillis, idleMillis, maxMillis);
        hold.label = label;
        hold.tool = tool;
        if (temporary) {
            hold.callEndedAt = callEnded::get;
        }
        LEDGER.add(hold);
        try {
            return takeAdded(world, hold, dimension, chunks, nowMillis, callEnded, cubes);
        }
        catch (RuntimeException | Error failed) {
            // Whoever was to be told the hold's id will hear an error instead, so the hold goes back now:
            // a task that threw runs no orphan cleanup, and the hold would last out its whole lease.
            try {
                releaseNow(hold.id, "its admission failed");
            }
            catch (RuntimeException ignored) {
                // The first failure is the one to report.
            }
            throw failed;
        }
    }

    /** Server thread: the rest of {@link #take}, once the hold is in the ledger. */
    private static Object takeAdded(WorldServer world, HoldLedger.Hold hold, int dimension, Set<Long> chunks,
                                    long nowMillis, AtomicLong callEnded, @Nullable CubeRequest cubes) {
        Outcome outcome = new Outcome(hold.id, chunks.size(), callEnded);
        Deque<Long> pending = new ArrayDeque<>();
        // Asked once a hold: false at once, with no reflection, where Cubic Chunks is not installed.
        boolean cubic = WorldHeight.isCubic(world);
        CubeRequest asked = cubic ? cubes : null;
        outcome.cubic = cubic;
        outcome.cubesAsked = asked != null;
        Request request = new Request(hold, outcome, pending, nowMillis, asked);
        if (asked != null) {
            outcome.cubesInBox = asked.count(chunks);
            request.cubesLeft = outcome.cubesInBox;
        }
        ChunkProviderServer provider = world.getChunkProvider();
        for (long chunk : chunks) {
            int cx = ChunkKeys.x(chunk);
            int cz = ChunkKeys.z(chunk);
            HoldLedger.Place place = new HoldLedger.Place(dimension, chunk);
            if (FORCED.containsKey(place)) {
                outcome.held++;
                outcome.alreadyLoaded++;
                request.columnReady(chunk);
            }
            else if (provider.chunkExists(cx, cz)) {
                outcome.alreadyLoaded++;
                takeLingering(place);
                force(world, place);
                request.columnReady(chunk);
            }
            // A cubic world is asked through CubeLoader: Cubic Chunks' own answer is "not there" for a
            // column whose region file it has not opened yet, so after a restart every saved column read
            // as never generated (seen live). Where that cannot tell, the load itself decides: it gives
            // null for a column not in the save, without generating, at the price of a load (#261).
            else if (cubic ? Boolean.FALSE.equals(CubeLoader.columnSaved(world, cx, cz))
                : !provider.isChunkGeneratedAt(cx, cz)) {
                ungenerated(outcome, chunk);
                request.columnMissing(chunk);
            }
            else {
                pending.add(chunk);
            }
        }
        if (request.finished()) {
            request.done.complete(outcome);
        }
        else {
            QUEUE.add(request);
        }
        return request;
    }

    /**
     * Ends the hold a call took, from its worker, when the call is done with it. Says so at once, so the
     * hold reads as nobody's even while the release waits its turn on a busy server thread.
     */
    public static void release(Outcome outcome, String why) {
        endCall(outcome.callEnded);
        release(outcome.holdId, why, outcome.linger);
    }

    /** Ends a hold, from any thread. Chunks no hold needs are unforced and, if MCMCP loaded them, unloaded. */
    public static void release(String holdId, String why) {
        release(holdId, why, false);
    }

    private static void release(String holdId, String why, boolean linger) {
        MinecraftServer server = ServerThreadBridge.server();
        if (server != null) {
            ServerTaskPump.runLater(TaskCaller.MCMCP, () -> releaseNow(holdId, why, linger));
        }
    }

    /**
     * Ends one caller's holds. With {@code callsToo} false only the holds the caller asked for are ended
     * — never a hold another call of theirs is still loading or using, because one account can run
     * several scripts at once and one cleaning up must not fail the others' reads. Logout and lost
     * companion access pass true: nothing of theirs should outlive them.
     */
    public static void releaseCaller(String caller, boolean callsToo, String why) {
        MinecraftServer server = ServerThreadBridge.server();
        if (server != null) {
            ServerTaskPump.runLater(TaskCaller.MCMCP, () -> {
                if (callsToo) {
                    leaveLine(caller, why);
                }
                for (String id : LEDGER.ownedBy(caller, callsToo)) {
                    releaseNow(id, why);
                }
            });
        }
    }

    /**
     * Ends one caller's own holds now, never the temporary holds of their calls still running. Server
     * thread.
     *
     * @return the ids ended
     */
    public static List<String> releaseCallerNow(String caller, String why) {
        List<String> ids = LEDGER.ownedBy(caller, false);
        for (String id : ids) {
            releaseNow(id, why);
        }
        return ids;
    }

    /** Marks a hold to be shed only after every other lasting hold. Server thread. */
    public static void pin(String holdId) {
        HoldLedger.Hold hold = LEDGER.get(holdId);
        if (hold != null) {
            hold.pinned = true;
        }
    }

    /** Who owns a hold, or null if there is no such hold. Server thread. */
    @Nullable
    public static String ownerOf(String holdId) {
        HoldLedger.Hold hold = LEDGER.get(holdId);
        return hold == null ? null : hold.caller;
    }

    /** How many more chunks nobody holds yet {@code caller} may hold now, under every cap. Server thread. */
    public static int roomFor(String caller) {
        return LEDGER.room(caller, caps());
    }

    /**
     * The size a tiled read cuts its pieces to (#167, #214): chunks.readTileChunks, or less where a cap
     * would never let this caller hold that many. Never the room left now: sized to that, one agent's
     * back-to-back reads each took the whole of what remained and kept it.
     */
    public static int readTileChunks(String caller) {
        return Math.max(1, Math.min(McmcpConfig.getChunkReadTileChunks(), caps().largestHold(caller)));
    }

    /**
     * Ends a call's hold and waits until the server thread has done it, so the next piece of a tiled
     * read finds the room this one gave back (#167). A follow-up: it finishes what the call began.
     */
    public static void releaseAndWait(ToolContext context, Outcome outcome, String why) {
        endCall(outcome.callEnded);
        try {
            context.onGameThreadFollowUp(() -> {
                releaseNow(outcome.holdId, why, outcome.linger);
                return null;
            });
        }
        catch (RuntimeException failed) {
            // The hold already reads as its call's gone; this queues the release behind whatever held it up.
            release(outcome.holdId, why, outcome.linger);
        }
    }

    /** Distinct chunks one caller holds. Server thread. */
    public static int heldChunks(String caller) {
        return LEDGER.heldChunks(caller);
    }

    /**
     * Server thread.
     *
     * @param why what released it, finishing "The hold was released before its chunks loaded: …", so a
     *            call that fails because of it says which path did
     */
    public static void releaseNow(String holdId, String why) {
        releaseNow(holdId, why, false);
    }

    /** As above; with {@code linger}, the chunks MCMCP loaded for it linger rather than unload ({@link ChunkLinger}). */
    private static void releaseNow(String holdId, String why, boolean linger) {
        HoldLedger.Hold hold = LEDGER.get(holdId);
        if (hold == null) {
            return;
        }
        for (Iterator<Request> it = QUEUE.iterator(); it.hasNext(); ) {
            Request request = it.next();
            if (request.hold.id.equals(holdId)) {
                it.remove();
                Mcmcp.LOGGER.info("MCMCP released hold " + holdId + " (" + hold.caller + ") while it was still "
                    + "loading: " + why + ".");
                request.done.completeExceptionally(new Busy("The hold was released before its chunks loaded: "
                    + why + ".", busy("released", null, 0L)));
            }
        }
        if (!hold.temporary) {
            // Kept so its owner can be told why it is gone (#192): op 'list' and server_release_loaded say.
            LEDGER.noteEnded(hold, why, System.currentTimeMillis());
        }
        WorldServer world = DimensionManager.getWorld(hold.dimension);
        for (HoldLedger.Released released : LEDGER.remove(holdId)) {
            unforce(world, released, linger);
        }
    }

    /**
     * Why hold {@code holdId} is not there, if it ended lately: for a release or renew that finds it
     * gone. Server thread.
     */
    @Nullable
    public static String endedNote(String holdId) {
        HoldLedger.Ended ended = LEDGER.endOf(holdId);
        if (ended == null) {
            return null;
        }
        return "Hold '" + holdId + "' ended " + Math.max(0L, (System.currentTimeMillis() - ended.atMillis) / 1000L)
            + " s ago: " + ended.why + ".";
    }

    /**
     * Whether {@code holdId} is the hold of a call that is still running: releasing it would unload the
     * chunks under that call. Server thread.
     */
    public static boolean isRunningCall(String holdId) {
        HoldLedger.Hold hold = LEDGER.get(holdId);
        if (hold == null || !hold.temporary) {
            return false;
        }
        java.util.function.LongSupplier ended = hold.callEndedAt;
        return ended == null || ended.getAsLong() == 0L;
    }

    /** Ends every hold and returns every ticket. Server stopping. */
    public static void releaseAll(String why) {
        for (AdmissionLine.Entry<Waiting> entry : LINE.entries()) {
            LINE.remove(entry);
            entry.payload.admitted.complete(new Busy("The server stopped.", busy("stopped", null, 0L)));
        }
        for (HoldLedger.Hold hold : LEDGER.holds()) {
            releaseNow(hold.id, why);
        }
        for (List<ForgeChunkManager.Ticket> tickets : TICKETS.values()) {
            for (ForgeChunkManager.Ticket ticket : tickets) {
                ForgeChunkManager.releaseTicket(ticket);
            }
        }
        TICKETS.clear();
        FORCED.clear();
        // Given back too: this is also an operator's /mcmcp chunks release all, not only a stop.
        for (HoldLedger.Place place : LINGER.drain()) {
            unloadIfUnused(place);
        }
        QUEUE.clear();
    }

    /**
     * Extends a hold's idle timer and lease; {@code maxMillis} counts from now. Server thread.
     *
     * @param idleMillis a new idle timeout, or a negative number to keep the hold's own
     * @return null, or why it could not
     */
    @Nullable
    public static String renew(String holdId, String caller, boolean companion, long maxMillis, long idleMillis) {
        HoldLedger.Hold hold = LEDGER.get(holdId);
        if (hold == null || hold.temporary) {
            String ended = endedNote(holdId);
            return ended != null ? ended + " Take a new one with op 'hold'." : "There is no hold '" + holdId + "'.";
        }
        if (!HoldLedger.mayManage(companion, caller, hold.caller)) {
            return "Hold '" + holdId + "' is not yours.";
        }
        long now = System.currentTimeMillis();
        hold.lastUsedMillis = now;
        hold.maxMillis = (now - hold.createdMillis) + maxMillis;
        if (idleMillis >= 0L) {
            hold.idleMillis = idleMillis;
        }
        return null;
    }

    /** Server thread: keeps the chunks a waiting job's running part holds; see {@link HoldLedger#renewCalls}. */
    public static void renewCalls(String caller) {
        LEDGER.renewCalls(caller, System.currentTimeMillis());
    }

    /** Using chunks a hold contains keeps it alive. Server thread. */
    public static void touch(int dimension, Set<Long> chunks) {
        LEDGER.touch(dimension, chunks, System.currentTimeMillis());
    }

    // ------------------------------------------------------------------
    // Forcing and unloading
    // ------------------------------------------------------------------

    private static void force(WorldServer world, HoldLedger.Place place) {
        if (FORCED.containsKey(place)) {
            return;
        }
        ForgeChunkManager.Ticket ticket = ticketWithRoom(world);
        if (ticket == null) {
            // Every Forge ticket MCMCP may have is full. The chunk stays loaded for now and is simply
            // not protected from unloading; the hold says so through the log rather than failing.
            Mcmcp.LOGGER.warn("MCMCP is out of Forge chunk tickets (forgeChunkLoading.cfg); a held chunk "
                + "is not force-loaded.");
            return;
        }
        ForgeChunkManager.forceChunk(ticket, new ChunkPos(ChunkKeys.x(place.chunk), ChunkKeys.z(place.chunk)));
        FORCED.put(place, ticket);
    }

    /** A ticket for this dimension with room for one more chunk; a new one when all are full. */
    @Nullable
    private static ForgeChunkManager.Ticket ticketWithRoom(WorldServer world) {
        int dimension = world.provider.getDimension();
        List<ForgeChunkManager.Ticket> tickets = TICKETS.computeIfAbsent(dimension, key -> new ArrayList<>());
        for (ForgeChunkManager.Ticket ticket : tickets) {
            // Forge silently evicts the oldest chunk past this depth, so never go past it.
            if (ticket.getChunkList().size() < ticket.getMaxChunkListDepth()) {
                return ticket;
            }
        }
        ForgeChunkManager.Ticket fresh = ForgeChunkManager.requestTicket(Mcmcp.instance, world,
            ForgeChunkManager.Type.NORMAL);
        if (fresh != null) {
            tickets.add(fresh);
        }
        return fresh;
    }

    /**
     * Gives a chunk back. Unforced always; unloaded only if MCMCP loaded it, no player can see it and
     * nothing else forces it. Queued for the server to unload this tick or the next, rather than at
     * the next autosave.
     */
    private static void unforce(@Nullable WorldServer world, HoldLedger.Released released) {
        unforce(world, released, false);
    }

    /** As above; with {@code linger}, a chunk MCMCP loaded is left in memory for a while ({@link ChunkLinger}). */
    private static void unforce(@Nullable WorldServer world, HoldLedger.Released released, boolean linger) {
        ForgeChunkManager.Ticket ticket = FORCED.remove(released.place);
        int cx = ChunkKeys.x(released.place.chunk);
        int cz = ChunkKeys.z(released.place.chunk);
        if (ticket != null) {
            ForgeChunkManager.unforceChunk(ticket, new ChunkPos(cx, cz));
            if (ticket.getChunkList().isEmpty()) {
                ForgeChunkManager.releaseTicket(ticket);
                List<ForgeChunkManager.Ticket> tickets = TICKETS.get(released.place.dimension);
                if (tickets != null) {
                    tickets.remove(ticket);
                }
            }
        }
        if (world == null || !released.loadedByUs) {
            return;
        }
        if (linger) {
            for (HoldLedger.Place pushedOut : LINGER.setMaxChunks(McmcpConfig.getChunkLingerMax())) {
                unloadIfUnused(pushedOut);
            }
            for (HoldLedger.Place pushedOut : LINGER.add(released.place, System.currentTimeMillis())) {
                unloadIfUnused(pushedOut);
            }
            return;
        }
        unloadIfUnused(world, cx, cz);
    }

    /** Unloads a chunk MCMCP loaded, unless a hold, a player or another mod's forcing needs it. Server thread. */
    private static void unloadIfUnused(HoldLedger.Place place) {
        if (FORCED.containsKey(place) || LEDGER.isHeld(place.dimension, place.chunk)) {
            return;
        }
        WorldServer world = DimensionManager.getWorld(place.dimension);
        if (world != null) {
            unloadIfUnused(world, ChunkKeys.x(place.chunk), ChunkKeys.z(place.chunk));
        }
    }

    private static void unloadIfUnused(WorldServer world, int cx, int cz) {
        if (world.getPlayerChunkMap().contains(cx, cz)) {
            return;
        }
        if (world.getPersistentChunks().containsKey(new ChunkPos(cx, cz))) {
            return;
        }
        Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
        if (chunk != null) {
            world.getChunkProvider().queueUnload(chunk);
        }
    }

    /**
     * A chunk a hold takes that was lingering: MCMCP loaded it, so the hold gives it back as one it
     * loaded. Server thread.
     */
    private static void takeLingering(HoldLedger.Place place) {
        if (LINGER.take(place)) {
            LEDGER.markLoadedByUs(place.dimension, place.chunk);
        }
    }

    /** Lingering chunks whose time is up, or all of them when the server is in trouble. Server thread. */
    private static void unloadLingering(long now) {
        if (LINGER.size() == 0) {
            return;
        }
        List<HoldLedger.Place> due = HEALTH.state() == ServerHealth.State.OK ? LINGER.due(now) : LINGER.drain();
        for (HoldLedger.Place place : due) {
            unloadIfUnused(place);
        }
    }

    // ------------------------------------------------------------------
    // The tick
    // ------------------------------------------------------------------

    /**
     * Every 20 ticks, or every second when ticks are slower than that: counted in ticks alone, a server at
     * 1 s a tick was measured every 20 s, and kept reading OK for that long.
     */
    private static void measureIfDue(MinecraftServer server) {
        long now = System.currentTimeMillis();
        if (++ticks % 20 == 0 || now - lastMeasuredMillis >= 1_000L) {
            lastMeasuredMillis = now;
            measure(server, now);
        }
    }

    private static void tick(MinecraftServer server) {
        long now = System.currentTimeMillis();
        if (firstTickNanos == 0L) {
            firstTickNanos = System.nanoTime();
        }
        BUDGET.newTick();
        // Before loading: a call admitted now gets its chunks in memory forced this tick.
        admitWaiting(now);
        int perTick = ServerHealth.perTick(HEALTH.state(), McmcpConfig.getChunkLoadsPerTick());
        // Round robin: each waiting call gets one load in turn until the tick's share is spent, so a
        // call that asked first cannot starve the ones behind it (#77). A chunk already in memory
        // costs nothing and does not use a turn.
        final int tickLimit = perTick;
        boolean progressed = true;
        while (perTick > 0 && progressed && !QUEUE.isEmpty()) {
            progressed = false;
            for (Iterator<Request> it = QUEUE.iterator(); it.hasNext() && perTick > 0; ) {
                Request request = it.next();
                int loads = serve(request, now, 1, tickLimit);
                if (loads < 0) {
                    it.remove();
                    continue;
                }
                perTick -= loads;
                progressed |= loads > 0;
                if (request.finished()) {
                    it.remove();
                    request.done.complete(request.outcome);
                    progressed = true;
                }
            }
        }
        // Whoever went first this tick goes last next tick.
        if (QUEUE.size() > 1) {
            QUEUE.addLast(QUEUE.pollFirst());
        }
        // Expiry every second: a call's hold that was never given back counts against its player's cap
        // until it is, and at every ten seconds a slow server kept refusing loads for it (#192).
        if (ticks % 20 == 0) {
            expire(now);
            unloadLingering(now);
        }
        if (ticks % 200 == 0) {
            reconcile();
        }
    }

    /**
     * Gives one request up to {@code share} loads, plus any of its chunks already in memory. The
     * budget still counts every load this tick against {@code tickLimit}.
     *
     * @return the loads made, or -1 if the request ended (its dimension unloaded) and left the queue
     */
    private static int serve(Request request, long now, int share, int tickLimit) {
        WorldServer world = DimensionManager.getWorld(request.hold.dimension);
        if (world == null) {
            releaseNow(request.hold.id, "its dimension unloaded");
            request.done.completeExceptionally(new Busy("Dimension " + request.hold.dimension
                + " unloaded.", busy("limit", "dimension", 0L)));
            return -1;
        }
        // A cube load costs a fraction of a load of the budget: what is still to pay for is the cubes left
        // beyond the loads already bought (#252). Nothing in a world that is not cubic.
        int wanted = request.pending.size();
        if (request.cubes != null) {
            wanted += CubeRequest.loadsFor(Math.max(0L, request.cubesLeft - request.cubeCredit));
        }
        int allowed = BUDGET.allowance(request.hold.caller, Math.min(share, wanted), now, tickLimit,
            McmcpConfig.getChunkLoadsPerMinute(), McmcpConfig.getChunkLoadsPerMinutePerCaller());
        int loads = 0;
        ChunkProviderServer provider = world.getChunkProvider();
        while (!request.pending.isEmpty() && loads < allowed) {
            long chunk = request.pending.pollFirst();
            int cx = ChunkKeys.x(chunk);
            int cz = ChunkKeys.z(chunk);
            HoldLedger.Place place = new HoldLedger.Place(request.hold.dimension, chunk);
            if (provider.chunkExists(cx, cz)) {
                request.outcome.alreadyLoaded++;
                takeLingering(place);
                force(world, place);
                request.columnReady(chunk);
                continue;
            }
            // Lingering no more: unloaded since (an autosave unloads what no player can see).
            LINGER.take(place);
            // loadChunk reads a chunk from disk and returns null for one that is not there; it
            // never generates. provideChunk would.
            Chunk loaded = provider.loadChunk(cx, cz);
            loads++;
            if (loaded == null) {
                ungenerated(request.outcome, chunk);
                request.columnMissing(chunk);
                continue;
            }
            request.outcome.loaded++;
            LEDGER.markLoadedByUs(request.hold.dimension, chunk);
            force(world, place);
            request.columnReady(chunk);
        }
        // Chunks already in memory cost no load: take them now, whatever the share.
        while (!request.pending.isEmpty() && provider.chunkExists(ChunkKeys.x(request.pending.peekFirst()),
            ChunkKeys.z(request.pending.peekFirst()))) {
            long chunk = request.pending.pollFirst();
            request.outcome.alreadyLoaded++;
            HoldLedger.Place place = new HoldLedger.Place(request.hold.dimension, chunk);
            takeLingering(place);
            force(world, place);
            request.columnReady(chunk);
        }
        if (request.cubes != null) {
            loads += serveCubes(request, world, allowed - loads);
        }
        BUDGET.record(request.hold.caller, loads, now);
        return loads;
    }

    /**
     * How many cubes already in memory one turn of a request looks at, past which it waits for its next
     * turn: each is a map lookup, but a tall hold over columns players stand in can have thousands.
     */
    private static final int CUBE_CHECKS_PER_TURN = 1024;

    /**
     * Server thread: loads the cubes of a request's columns that are in memory and forced, from the save,
     * never generating (#252). A cube already loaded costs nothing; a load costs 1/{@link
     * CubeRequest#CUBES_PER_LOAD} of a load of the budget, bought a whole load at a time from {@code units}.
     * A cube MCMCP loads is recorded on the hold, which carries it until its column is let go. Bounded by
     * {@code units} and {@link #CUBE_CHECKS_PER_TURN}, so one turn never holds the tick.
     *
     * @return the loads of the budget it spent
     */
    private static int serveCubes(Request request, WorldServer world, int units) {
        int spent = 0;
        int checks = 0;
        while (true) {
            if (request.cubeAt >= request.cubeYs.length) {
                Long next = request.cubeColumns.pollFirst();
                if (next == null) {
                    break;
                }
                request.cubeColumn = next;
                request.cubeYs = request.cubes.cubeYs(next);
                request.cubeAt = 0;
                continue;
            }
            int cx = ChunkKeys.x(request.cubeColumn);
            int cz = ChunkKeys.z(request.cubeColumn);
            int cy = request.cubeYs[request.cubeAt];
            if (CubeLoader.isLoaded(world, cx, cy, cz)) {
                if (++checks > CUBE_CHECKS_PER_TURN) {
                    break;
                }
                request.cubeAt++;
                request.cubesLeft--;
                request.outcome.cubesAlreadyLoaded++;
                continue;
            }
            if (request.cubeCredit <= 0) {
                if (spent >= units) {
                    break;
                }
                spent++;
                request.cubeCredit = CubeRequest.CUBES_PER_LOAD;
            }
            request.cubeCredit--;
            request.cubeAt++;
            request.cubesLeft--;
            switch (CubeLoader.load(world, cx, cy, cz)) {
                case LOADED:
                    request.outcome.cubesLoaded++;
                    LEDGER.recordCubeLoaded(request.hold.id, request.cubeColumn, cy);
                    break;
                case ALREADY_LOADED:
                    request.outcome.cubesAlreadyLoaded++;
                    break;
                case NOT_SAVED:
                    request.outcome.cubesNotSaved++;
                    break;
                default:
                    request.outcome.cubesFailed++;
                    break;
            }
        }
        return spent;
    }

    private static void measure(MinecraftServer server, long now) {
        long total = 0L;
        for (long nanos : server.tickTimeArray) {
            total += nanos;
        }
        double meanMspt = total / (double) server.tickTimeArray.length / 1.0e6D;
        double heap = heapPercentAfterGc();
        ServerHealth.State before = HEALTH.state();
        ServerHealth.State after = HEALTH.update(meanMspt, heap, now,
            McmcpConfig.getChunkThrottleMspt(), McmcpConfig.getChunkPauseMspt(),
            McmcpConfig.getChunkPauseHeapPercent());
        // Ticks finished a second by the wall clock: the mean tick time leaves out the gaps between ticks,
        // so a server thread that stops for seconds between quick ticks reads fast by it. Not on an
        // integrated server, which stops ticking whenever its player pauses the game.
        double realTps = server.isDedicatedServer() ? realTpsSincePause(System.nanoTime()) : -1.0D;
        // One long tick with a healthy server on both sides of it is not an overload (#269): the level is
        // judged without it, and the numbers reported keep it. Chunk loading, above, still counts it.
        long nowNanos = System.nanoTime();
        com.micatechnologies.minecraft.mcmcp.perf.HitchLog.Hitch excused =
            com.micatechnologies.minecraft.mcmcp.perf.HitchLog.SERVER.excused(nowNanos);
        double judgedMspt = com.micatechnologies.minecraft.mcmcp.perf.HitchLog.meanMillis(server.tickTimeArray, excused);
        double judgedTps = com.micatechnologies.minecraft.mcmcp.perf.HitchLog.tpsWithout(realTps,
            Math.min(ServerLoad.REAL_TPS_WINDOW_NANOS, nowNanos - firstTickNanos), nowNanos, excused);
        ServerLoad.measured(ServerLoad.fromHealth(CALLS.update(judgedMspt, heap, judgedTps, now,
            McmcpConfig.getHealthHoldJobsMspt(), McmcpConfig.getHealthRefuseWritesMspt(),
            McmcpConfig.getChunkPauseHeapPercent(), McmcpConfig.getHealthHoldJobsBelowTps(),
            McmcpConfig.getHealthRefuseWritesBelowTps())), meanMspt, heap, realTps, CALLS.millisUntilRecovery(now));
        if (after != before) {
            Mcmcp.LOGGER.warn("MCMCP chunk loading is now " + after.name().toLowerCase(java.util.Locale.ROOT)
                + ": mean tick " + Math.round(meanMspt * 10.0D) / 10.0D + " ms, heap after GC "
                + Math.round(HEALTH.lastHeapPercent()) + "%, MCMCP holds " + LEDGER.heldChunks() + " chunk(s).");
        }
        if (after == ServerHealth.State.PAUSED
            && HEALTH.pausedForMillis(now) > McmcpConfig.getChunkShedAfterSeconds() * 1000L) {
            shedOne(now);
        }
    }

    /**
     * Gives back one hold while the server stays paused: a call's hold its call is done with first, then
     * the longest idle. Never the hold of a call still running.
     */
    private static void shedOne(long now) {
        for (String id : LEDGER.shedOrder(now)) {
            HoldLedger.Hold hold = LEDGER.get(id);
            if (hold == null || hold.temporary && !hold.callGone(now)) {
                continue;
            }
            Mcmcp.LOGGER.warn("MCMCP released hold " + id + " (" + hold.chunks.size() + " chunks, " + hold.caller
                + ") because the server has been struggling for " + HEALTH.pausedForMillis(now) / 1000L + " s.");
            synchronized (SHED_LOG) {
                SHED_LOG.add(id + " released: server under load");
                if (SHED_LOG.size() > 20) {
                    SHED_LOG.remove(0);
                }
            }
            releaseNow(id, "the server has been struggling and shed it");
            return;
        }
    }

    private static void expire(long now) {
        for (String id : LEDGER.expired(now)) {
            HoldLedger.Hold hold = LEDGER.get(id);
            if (hold == null) {
                continue;
            }
            if (hold.temporary) {
                // A call's hold ends with its call. One still here was never given back (#132).
                Mcmcp.LOGGER.warn("MCMCP released hold " + id + " (" + hold.chunks.size() + " chunks, " + hold.caller
                    + "): " + (hold.callGone(now) ? "its call had ended without releasing it" : "its lease ran out") + ".");
                releaseNow(id, "it expired");
                continue;
            }
            boolean lease = now >= hold.createdMillis + hold.maxMillis;
            releaseNow(id, lease ? "its lease of " + hold.maxMillis / 1000L + " s ran out"
                : "nothing read or wrote in it for its idleSeconds (" + hold.idleMillis / 1000L + ")");
        }
    }

    private static void reconcile() {
        // A forced chunk no hold references is a leak; give it back.
        for (HoldLedger.Place place : new ArrayList<>(FORCED.keySet())) {
            if (!LEDGER.isHeld(place.dimension, place.chunk)) {
                Mcmcp.LOGGER.warn("MCMCP found a forced chunk no hold uses, " + ChunkKeys.describe(place.chunk)
                    + " in dimension " + place.dimension + "; releasing it.");
                unforce(DimensionManager.getWorld(place.dimension), new HoldLedger.Released(place, false));
            }
        }
    }

    /** Old-generation heap in use after the last collection, as a percentage of its maximum. */
    static double heapPercentAfterGc() {
        long used = 0L;
        long max = 0L;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() != MemoryType.HEAP) {
                continue;
            }
            String name = pool.getName();
            if (!name.contains("Old") && !name.contains("Tenured")) {
                continue;
            }
            MemoryUsage afterGc = pool.getCollectionUsage();
            if (afterGc != null && afterGc.getMax() > 0L) {
                used += afterGc.getUsed();
                max += afterGc.getMax();
            }
        }
        if (max <= 0L) {
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            return heap.getMax() > 0L ? heap.getUsed() * 100.0D / heap.getMax() : 0.0D;
        }
        return used * 100.0D / max;
    }

    // ------------------------------------------------------------------
    // Reporting
    // ------------------------------------------------------------------

    private static long retryAfter(String caller) {
        long now = System.currentTimeMillis();
        long budget = BUDGET.millisUntilRoom(caller, now, McmcpConfig.getChunkLoadsPerMinute(),
            McmcpConfig.getChunkLoadsPerMinutePerCaller());
        long health = HEALTH.millisUntilRecovery(now);
        long queue = QUEUE.isEmpty() ? 0L : 1_000L;
        return Math.max(1_000L, Math.max(budget, Math.max(health, queue)));
    }

    /** A hold cap's refusal: which cap, who holds what, and the caller's own share. */
    private static Busy capBusy(HoldLedger.CapRefusal cap, long nowMillis, long waitedMillis) {
        // When to try again: soon, if calls still running fill the cap; otherwise when the first lasting
        // hold it counts would idle out, which is the soonest room can appear on its own. None at all
        // when only the asker's own running calls stand in the way: retrying cannot help that call.
        long retry = 0L;
        if (cap.mayClear) {
            retry = 2_000L;
        }
        else if (cap.soonestLastingEndMillis != Long.MAX_VALUE) {
            retry = Math.max(1_000L, Math.min(600_000L, cap.soonestLastingEndMillis - nowMillis));
        }
        JsonObject json = busy("limit", cap.limit, retry);
        json.addProperty("cap", cap.cap);
        json.addProperty("adding", cap.adding);
        json.addProperty("capHeldChunks", cap.scopeHeldChunks);
        json.addProperty("heldChunks", cap.heldChunks);
        json.addProperty("callers", cap.callers);
        json.addProperty("yourHeldChunks", cap.callerHeldChunks);
        if (cap.groupHeldChunks != cap.callerHeldChunks) {
            json.addProperty("playerHeldChunks", cap.groupHeldChunks);
        }
        String message = cap.message();
        if (waitedMillis > 0L) {
            json.addProperty("waitedMs", waitedMillis);
            message = "Waited " + waitedMillis / 1000L + " s in line for room and did not get in. " + message;
        }
        return new Busy(message, json);
    }

    private static JsonObject busy(String reason, @Nullable String limit, long retryAfterMillis) {
        JsonObject json = new JsonObject();
        json.addProperty("reason", reason);
        if (limit != null) {
            json.addProperty("limit", limit);
        }
        json.addProperty("mspt", Math.round(HEALTH.lastMspt() * 10.0D) / 10.0D);
        json.addProperty("heapPercent", Math.round(HEALTH.lastHeapPercent()));
        if (retryAfterMillis > 0L) {
            json.addProperty("retryAfterMs", retryAfterMillis);
        }
        return json;
    }

    private static void ungenerated(Outcome outcome, long chunk) {
        outcome.ungenerated++;
        if (outcome.ungeneratedChunks.size() < MAX_LISTED) {
            outcome.ungeneratedChunks.add(chunk);
        }
    }

    static JsonArray chunkList(List<Long> chunks) {
        JsonArray array = new JsonArray();
        for (long chunk : chunks) {
            JsonArray pair = new JsonArray();
            pair.add(ChunkKeys.x(chunk));
            pair.add(ChunkKeys.z(chunk));
            array.add(pair);
        }
        return array;
    }

    /**
     * The {@code chunks} block for a call that did not load: what the box contains, loaded or not.
     * Server thread. An empty read over chunks that are not loaded must never look like empty ground.
     */
    public static JsonObject describeUnloaded(WorldServer world, Set<Long> chunks) {
        Unloaded counted = new Unloaded();
        for (long chunk : chunks) {
            counted.add(world, chunk);
        }
        return counted.toJson(world, chunks);
    }

    /**
     * {@link #describeUnloaded}'s counts, kept apart from the walk that fills them so the walk can be
     * cut across several server-thread tasks (#219): a thin box a million blocks long is 65,536
     * chunks, and asking whether each was ever generated can read a region file's header, which in
     * one task held the server thread for as long as that took. Filled in the set's own order, so
     * the chunks listed are the ones a single walk lists. Every method is for the server thread.
     */
    public static final class Unloaded {

        private int loaded;
        private int held;
        private int unloaded;
        private int ungenerated;
        private final List<Long> missing = new ArrayList<>();
        private final List<Long> neverGenerated = new ArrayList<>();

        /** Counts {@code chunks[from..to)}. */
        public void add(WorldServer world, long[] chunks, int from, int to) {
            for (int i = from; i < to; i++) {
                add(world, chunks[i]);
            }
        }

        void add(WorldServer world, long chunk) {
            int cx = ChunkKeys.x(chunk);
            int cz = ChunkKeys.z(chunk);
            if (world.getChunkProvider().chunkExists(cx, cz)) {
                loaded++;
                if (LEDGER.isHeld(world.provider.getDimension(), chunk)) {
                    held++;
                }
            }
            else if (CubeLoader.columnExists(world, cx, cz)) {
                unloaded++;
                if (missing.size() < MAX_LISTED) {
                    missing.add(chunk);
                }
            }
            else {
                ungenerated++;
                if (neverGenerated.size() < MAX_LISTED) {
                    neverGenerated.add(chunk);
                }
            }
        }

        /** The {@code chunks} block, once every chunk of {@code chunks} has been counted. */
        public JsonObject toJson(WorldServer world, Set<Long> chunks) {
            int dimension = world.provider.getDimension();
            JsonObject json = new JsonObject();
            json.addProperty("inBox", chunks.size());
            json.addProperty("loaded", 0);
            json.addProperty("alreadyLoaded", loaded);
            json.addProperty("held", held);
            json.addProperty("unloaded", unloaded);
            json.addProperty("ungenerated", ungenerated);
            if (!missing.isEmpty()) {
                json.add("unloadedChunks", chunkList(missing));
            }
            if (!neverGenerated.isEmpty()) {
                json.add("ungeneratedChunks", chunkList(neverGenerated));
            }
            if (unloaded > 0) {
                json.addProperty("note", "Cells in unloaded chunks were not read. Pass load: true, or hold the "
                    + "region with server_keep_loaded, to read them.");
            }
            // Reading in a hold renews its idle timer, never its lease, so a long test is told before its
            // region unloads under it rather than after (#91).
            long leaseLeft = LEDGER.leaseEndsAtMillis(dimension, chunks) - System.currentTimeMillis();
            if (leaseLeft < LEASE_WARNING_MILLIS) {
                json.addProperty("holdLeaseEndsInSeconds", Math.max(0L, leaseLeft / 1000L));
                json.addProperty("holdNote", "A hold over these chunks ends soon. Extend it with server_keep_loaded "
                    + "op 'renew' if you still need them.");
            }
            return json;
        }
    }

    /** For {@code /mcmcp chunks}, {@code server_tick_stats} and {@code game_health}. Server thread. */
    public static JsonObject status(@Nullable String onlyCaller) {
        return status(onlyCaller, null);
    }

    /**
     * As above, with {@code you} the asker's hold caller, to report their own count beside the caps.
     * With {@code onlyCaller} null every caller's share is listed: who holds what, so a stale hold
     * can be found and released when a cap is in the way (#121).
     */
    public static JsonObject status(@Nullable String onlyCaller, @Nullable String you) {
        long now = System.currentTimeMillis();
        JsonObject json = new JsonObject();
        json.addProperty("state", HEALTH.state().name().toLowerCase(java.util.Locale.ROOT));
        json.addProperty("meanTickMs", Math.round(HEALTH.lastMspt() * 10.0D) / 10.0D);
        json.addProperty("heapPercentAfterGc", Math.round(HEALTH.lastHeapPercent()));
        json.addProperty("heldChunks", LEDGER.heldChunks());
        int cubesLoaded = LEDGER.cubesLoaded();
        if (cubesLoaded > 0) {
            // Only once there are any: a server that is not cubic shows what it always has.
            json.addProperty("heldCubes", cubesLoaded);
            json.addProperty("maxCubesPerCall", McmcpConfig.getChunkMaxCubesPerCall());
        }
        json.addProperty("maxHeldChunks", McmcpConfig.getChunkMaxHeld());
        HoldLedger.Caps caps = caps();
        // The player cap as it applies: 0 when it is the server's own.
        json.addProperty("maxHeldChunksPerPlayer", caps.playerLimit());
        json.addProperty("maxHeldChunksPerCaller", McmcpConfig.getChunkMaxHeldPerCaller());
        json.addProperty("readTileChunks", McmcpConfig.getChunkReadTileChunks());
        json.addProperty("callers", LEDGER.callers());
        if (you != null) {
            json.addProperty("you", you);
            json.addProperty("yourHeldChunks", LEDGER.heldChunks(you));
            if (HoldLedger.isPlayerAgent(you)) {
                // What the player cap counts: every agent of the player (#192).
                json.addProperty("playerHeldChunks", LEDGER.heldChunksOfGroup(you));
            }
            // What a fresh hold of yours may take now, under every cap: the number to plan by.
            json.addProperty("yourRoom", LEDGER.room(you, caps));
        }
        json.addProperty("loadsLastMinute", BUDGET.lastMinute(now));
        // Released camera chunks left loaded for a while (ChunkLinger): outside every hold cap, so shown here.
        json.addProperty("lingeringChunks", LINGER.size());
        json.addProperty("maxLingeringChunks", McmcpConfig.getChunkLingerMax());
        if (LINGER.size() > 0) {
            json.addProperty("lingeringSecondsLeft", LINGER.secondsLeft(now));
        }
        json.addProperty("waitingRequests", QUEUE.size());
        json.addProperty("waitingForRoom", LINE.size());
        Map<String, String> labels = new HashMap<>();
        JsonArray holds = new JsonArray();
        for (HoldLedger.Hold hold : LEDGER.holds()) {
            if (hold.label != null) {
                labels.put(hold.caller, hold.label);
            }
            if (onlyCaller != null && !HoldLedger.covers(onlyCaller, hold.caller)) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("id", hold.id);
            entry.addProperty("owner", hold.caller);
            if (hold.label != null) {
                entry.addProperty("ownerLabel", hold.label);
            }
            entry.addProperty("dimension", hold.dimension);
            entry.addProperty("chunks", hold.chunks.size());
            int cubes = hold.cubesLoaded();
            if (cubes > 0) {
                // Cubic Chunks cubes MCMCP loaded that ride on this hold's columns (#252): no cap counts them.
                entry.addProperty("cubes", cubes);
            }
            entry.addProperty("temporary", hold.temporary);
            if (hold.tool != null) {
                entry.addProperty("tool", hold.tool);
            }
            if (hold.temporary) {
                // A call's hold ends with its call, not at this lease: said, so a running call's is not
                // read as a leak and released from under it (#192).
                java.util.function.LongSupplier ended = hold.callEndedAt;
                boolean running = ended == null || ended.getAsLong() == 0L;
                entry.addProperty("call", running ? "running" : "ended, being released");
                entry.addProperty("heldForSeconds", Math.max(0L, (now - hold.createdMillis) / 1000L));
            }
            entry.addProperty("expiresInSeconds", Math.max(0L, (hold.expiresAtMillis() - now) / 1000L));
            if (!hold.temporary) {
                entry.addProperty("leaseEndsInSeconds",
                    Math.max(0L, (hold.createdMillis + hold.maxMillis - now) / 1000L));
            }
            holds.add(entry);
        }
        json.add("holds", holds);
        if (onlyCaller == null) {
            JsonArray byCaller = new JsonArray();
            for (HoldLedger.Share share : LEDGER.shares()) {
                JsonObject entry = new JsonObject();
                entry.addProperty("caller", share.caller);
                if (labels.containsKey(share.caller)) {
                    entry.addProperty("label", labels.get(share.caller));
                }
                entry.addProperty("chunks", share.chunks);
                entry.addProperty("holds", share.holds);
                entry.addProperty("calls", share.calls);
                if (share.nextExpiryMillis != Long.MAX_VALUE) {
                    entry.addProperty("nextExpiresInSeconds", Math.max(0L, (share.nextExpiryMillis - now) / 1000L));
                }
                byCaller.add(entry);
            }
            json.add("byCaller", byCaller);
        }
        JsonArray ended = new JsonArray();
        for (HoldLedger.Ended entry : LEDGER.recentlyEnded(onlyCaller)) {
            // Ten minutes: long enough to explain a hold that is gone, short enough not to be a history.
            if (now - entry.atMillis > 600_000L) {
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.id);
            item.addProperty("owner", entry.caller);
            item.addProperty("chunks", entry.chunks);
            item.addProperty("secondsAgo", Math.max(0L, (now - entry.atMillis) / 1000L));
            item.addProperty("why", entry.why);
            ended.add(item);
        }
        if (ended.size() > 0) {
            json.add("recentlyEnded", ended);
        }
        synchronized (SHED_LOG) {
            if (!SHED_LOG.isEmpty()) {
                json.add("recentlyShed", Json.arrayOfStrings(new ArrayList<>(SHED_LOG)));
            }
        }
        return json;
    }

    /** The chunk set a list of block positions touches, for {@code load: true} on a list write. */
    public static Set<Long> chunksOf(List<int[]> xz) {
        Set<Long> keys = new LinkedHashSet<>();
        for (int[] pair : xz) {
            keys.add(ChunkKeys.ofBlock(pair[0], pair[1]));
        }
        return keys;
    }

    /** Releases what a server's MCMCP held when the server stops. */
    public static void serverStopping() {
        releaseAll("the server is stopping");
        ServerLoad.reset();
        com.micatechnologies.minecraft.mcmcp.perf.HitchLog.SERVER.reset();
        firstTickNanos = 0L;
        resumedNanos = 0L;
    }

    /** On Forge's bus. */
    public static final class Events {

        @SubscribeEvent
        public void onTick(TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            MinecraftServer server = ServerThreadBridge.server();
            if (server != null) {
                tick(server);
            }
        }

        /**
         * After the tick recorder, which is registered first at this priority: measured before it, a long
         * tick was in the numbers and not yet in the log that says whether it stood alone.
         */
        @SubscribeEvent(priority = net.minecraftforge.fml.common.eventhandler.EventPriority.LOWEST)
        public void onTickRecorded(TickEvent.ServerTickEvent event) {
            MinecraftServer server = event.phase == TickEvent.Phase.END ? ServerThreadBridge.server() : null;
            if (server != null) {
                measureIfDue(server);
            }
        }

        @SubscribeEvent
        public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            String caller = "player:" + event.player.getUniqueID();
            leaveLine(caller, "its player logged out");
            for (String id : LEDGER.ownedBy(caller, true)) {
                releaseNow(id, "its player logged out");
            }
        }
    }
}
