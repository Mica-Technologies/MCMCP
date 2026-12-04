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
 */
public final class MeshSettle {

    /** What a caller passes for a grid that cannot be read: nothing can be queued, so none is waited for. */
    public static final long GRID_UNREADABLE = Long.MIN_VALUE;

    /** How long the grid may take to come to the camera before the view stops waiting for it. */
    public static final long GRID_WAIT_MILLIS = 3_000L;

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
     * @return whether the view counts as drawn
     */
    public boolean poll(long grid, int queued, int missing, boolean queueEmpty, long nowMillis) {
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
        quietPolls = missing == 0 && queueEmpty && gridDone && !justQueued ? quietPolls + 1 : 0;
        return quietPolls >= 2;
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
