package com.micatechnologies.minecraft.mcmcp.tools;

import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import javax.annotation.Nullable;
import net.minecraft.world.WorldServer;

/**
 * Runs a bulk write in game-thread tasks cut by the clock as well as by a count (#269).
 *
 * <p>A count says nothing about time. Under a wide roof, vanilla's sky light update takes several
 * milliseconds a block, and 512 cells held the server's thread for four seconds in one task.
 *
 * <p>A write that is done within {@link #FIRST_NANOS} still lands in one tick, as most do. A slower one goes
 * on in tasks of {@link #SLICE_NANOS} with the world ticking between them. Its neighbour updates wait until
 * the whole batch is in, however many tasks that took, so no block several cells big hears of a neighbour
 * while half of it is missing.
 */
final class WriteSlices {

    /** How long the first task may run: long enough for an ordinary write to land whole. */
    static final long FIRST_NANOS = 100_000_000L;
    /** How long each later task may run. */
    static final long SLICE_NANOS = 25_000_000L;

    /** Game thread: writes cells from {@code from}, stopping before {@code to} once {@link Clock#up}. */
    interface Step {
        /** @return the first cell not written; at least one cell on from {@code from} */
        int write(WorldServer world, int from, int to, Clock clock);
    }

    /** Game thread: runs at the end of every task, whatever happened in it. */
    interface After {
        void run(WorldServer world);
    }

    /** Runs after every task, off the game thread. */
    interface Progress {
        void wrote(int done);
    }

    /** One task's time. */
    static final class Clock {

        private final long started = System.nanoTime();
        private final long nanos;

        Clock(long nanos) {
            this.nanos = nanos;
        }

        boolean up() {
            return System.nanoTime() - started >= nanos;
        }
    }

    private WriteSlices() {
    }

    /**
     * From the tool's thread: runs {@code step} over {@code total} cells.
     *
     * @param batch    the most cells written before the held neighbour updates are sent
     * @param deferred the held neighbour updates, or null when the write sends none or sends its own
     * @param drops    where items dropped on the way are counted, or null not to count them
     */
    static void run(ToolContext context, int dimension, int total, int batch, Step step,
                    @Nullable DeferredNeighbours deferred, @Nullable WriteDrops.Tally drops, @Nullable After after,
                    Progress progress) {
        int from = 0;
        int batchEnd = Math.min(total, batch);
        try {
            while (from < total) {
                final int start = from;
                final int end = Math.min(batchEnd, from + Math.max(1, context.writeBatch(batch)));
                final boolean completes = end == batchEnd;
                final long nanos = context.writeSliceNanos(from == 0 ? FIRST_NANOS : SLICE_NANOS);
                from = context.onGameThread(() -> inTask(dimension, drops, after, world -> {
                    Clock clock = new Clock(nanos);
                    int next = step.write(world, start, end, clock);
                    if (deferred != null && completes && next == end) {
                        deferred.flush(world, clock);
                    }
                    return next;
                }));
                if (from == batchEnd) {
                    finishUpdates(context, dimension, deferred, drops, after);
                    batchEnd = (int) Math.min(total, (long) batchEnd + batch);
                }
                progress.wrote(from);
            }
        }
        finally {
            // Stopped part way: what is in the world still has neighbours to tell.
            finishUpdates(context, dimension, deferred, drops, after);
        }
    }

    private static void finishUpdates(ToolContext context, int dimension, @Nullable DeferredNeighbours deferred,
                                      @Nullable WriteDrops.Tally drops, @Nullable After after) {
        if (deferred == null) {
            return;
        }
        // Asked on the game thread, which owns the list: a task whose caller timed out may still be adding.
        boolean done = false;
        while (!done) {
            done = deferred.isEmpty() || context.onGameThreadFollowUp(() -> inTask(dimension, drops, after,
                world -> deferred.flush(world, new Clock(SLICE_NANOS))));
        }
    }

    private interface InWorld<T> {
        T run(WorldServer world);
    }

    private static <T> T inTask(int dimension, @Nullable WriteDrops.Tally drops, @Nullable After after, InWorld<T> work) {
        WorldServer world = ServerWorldTools.requireWorld(dimension);
        WriteDrops.Tally previous = WriteDrops.count(drops);
        try {
            return work.run(world);
        }
        finally {
            WriteDrops.count(previous);
            // Before the world ticks again: the ticks this task scheduled are where sand falls.
            if (after != null) {
                after.run(world);
            }
        }
    }
}
