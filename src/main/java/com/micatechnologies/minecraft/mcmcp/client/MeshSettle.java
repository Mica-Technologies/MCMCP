package com.micatechnologies.minecraft.mcmcp.client;

/**
 * When a screenshot's view counts as drawn, and when the sections its grid's move left unbuilt are
 * queued (#242, #244). No Minecraft class, so it is unit-tested on its own.
 *
 * <p>An empty build queue is not a built view. When the renderer's grid moves, every section that
 * changes place is left with no mesh and nothing queued to build it ({@code RenderChunk.setPosition}
 * drops the mesh and does not mark it), so the queue is empty over a void. A contact sheet whose
 * second view stood 870 blocks away and whose third stood at home again settled its third frame on two
 * quiet polls and drew a thin strip of terrain in the void: the grid had gone to the far camera and
 * back, and nothing had queued the sections at home.
 *
 * <p>So every view queues the grid's stranded sections once the grid stands where the view is, and
 * again whenever the grid has moved since; and it counts as settled only once that is done for where
 * the grid stands now, the chunks round the camera are here, and the build queue has been empty on two
 * polls in a row after it. Never more than once per place: a section past 24 blocks from the player
 * whose side neighbour is not loaded is refused by the builder and stays unbuilt, and queueing it on
 * every poll would keep the queue from ever going quiet.
 *
 * <p>Nor is an empty queue a finished one (#275). The queue holds what waits to be compiled; a section
 * a worker has taken is in no queue until its mesh lands. Vanilla builds the sections nearest the camera
 * on the client thread, so it seldom showed. OptiFine compiles those in the background too: a camera in
 * a room of slow blocks settled on two quiet polls, a few hundredths of a second in, with its own
 * section and those round it still being compiled, and an unbuilt section hides everything behind it. So the
 * sections with no mesh and no mark to build one are counted as well, and the view waits for them.
 * One that stays so long after the queue went quiet was refused or lost, not slow: it is queued again,
 * {@link #MAX_REQUEUES} times at most.
 */
public final class MeshSettle {

    /** What a caller passes for a grid that cannot be read: nothing can be queued, so none is waited for. */
    public static final long GRID_UNREADABLE = Long.MIN_VALUE;

    /** How long the grid may take to come to the camera before the view stops waiting for it. */
    public static final long GRID_WAIT_MILLIS = 3_000L;

    /** How long unfinished sections may stand unchanged, with nothing queued, before they are queued again. */
    public static final long STUCK_MILLIS = 2_000L;

    /** Times stuck sections are queued again before the view stops waiting for them. */
    public static final int MAX_REQUEUES = 2;

    private int lastUnfinished;
    private long unfinishedSince;
    private int requeues;
    private boolean gaveUpOnUnfinished;

    private final long startedAt;
    private boolean remeshedOnce;
    private long remeshedAt;
    private boolean gaveUpOnGrid;
    private int quietPolls;
    private int queuedInAll;

    public MeshSettle(long nowMillis) {
        this.startedAt = nowMillis;
    }

    /** Whether to queue the stranded sections now: the grid stands where they have not been queued. */
    public boolean remeshDue(long grid) {
        return grid != GRID_UNREADABLE && !gaveUpOnGrid && (!remeshedOnce || grid != remeshedAt);
    }

    /**
     * One poll.
     *
     * @param grid        where the grid stands ({@code ChunkRenderHealth.gridOrigin})
     * @param queued      what the remesh this poll queued: -1 when the grid has not yet come to the
     *                    camera, and {@link Integer#MIN_VALUE} when none was due
     * @param missing     chunks round the camera that are not here
     * @param queueEmpty  whether the renderer has nothing waiting to build
     * @param unfinished  sections with no mesh that nothing is waiting to build: being compiled now, or
     *                    stuck ({@code ChunkRenderHealth.unfinishedSections}); 0 when that cannot be read
     * @return whether the view counts as drawn
     */
    public boolean poll(long grid, int queued, int missing, boolean queueEmpty, int unfinished, long nowMillis) {
        if (unfinished != lastUnfinished || !queueEmpty || queued > 0) {
            // Something is still landing: only a count that stands still is stuck.
            lastUnfinished = unfinished;
            unfinishedSince = nowMillis;
        }
        boolean justQueued = false;
        if (queued >= 0) {
            remeshedOnce = true;
            remeshedAt = grid;
            queuedInAll += queued;
            justQueued = queued > 0;
        }
        else if (queued == -1 && !remeshedOnce && nowMillis - startedAt >= GRID_WAIT_MILLIS) {
            // The grid never stood here within the wait: settle on what can be seen rather than run to
            // the deadline every time.
            gaveUpOnGrid = true;
        }
        boolean gridDone = grid == GRID_UNREADABLE || gaveUpOnGrid || remeshedOnce && grid == remeshedAt;
        // Sections just marked are put in the build queue by the next frame's search, not this one: the
        // queue reads empty for a moment after them.
        quietPolls = missing == 0 && queueEmpty && gridDone && !justQueued
            && (unfinished == 0 || gaveUpOnUnfinished) ? quietPolls + 1 : 0;
        return quietPolls >= 2;
    }

    /**
     * Whether to queue the unfinished sections again now: they have stood unchanged for
     * {@link #STUCK_MILLIS} with an empty queue. Each yes counts as one try; past
     * {@link #MAX_REQUEUES} the view stops waiting for them instead.
     */
    public boolean requeueDue(long nowMillis) {
        if (lastUnfinished == 0 || gaveUpOnUnfinished || nowMillis - unfinishedSince < STUCK_MILLIS) {
            return false;
        }
        if (requeues >= MAX_REQUEUES) {
            gaveUpOnUnfinished = true;
            return false;
        }
        requeues++;
        unfinishedSince = nowMillis;
        return true;
    }

    /** Sections still without a mesh at the last poll. */
    public int unfinished() {
        return lastUnfinished;
    }

    /**
     * A rebuild started outside the polls (the half-time fallback): {@code queued} more sections, or a
     * whole F3+A for 0. The quiet polls start again, since the queue fills only on the next frame.
     */
    public void rebuilding(int queued) {
        queuedInAll += Math.max(0, queued);
        quietPolls = 0;
    }

    /** Sections the view queued for building, over every place its grid stood. */
    public int queuedInAll() {
        return queuedInAll;
    }

    /** Whether the view stopped waiting for its grid to come to the camera. */
    public boolean gaveUpOnGrid() {
        return gaveUpOnGrid;
    }
}
