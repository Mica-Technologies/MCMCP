package com.micatechnologies.minecraft.mcmcp.perf;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Turns between the integrated server's world ticks and the client's tick while
 * {@code server_profile_ticking} has Forge's tracker on (#251).
 *
 * <p>Forge's {@code TimeTracker} is one static object, hooked in base {@code World}, and nothing in it
 * is thread-safe. In singleplayer both worlds call it: the server thread for the server's tile
 * entities, the client thread for the client's. {@code trackEnd} reads its current-object reference
 * twice, and the other thread can clear it in between: an NPE inside {@code World.updateEntities},
 * which crashes the client as "Ticking block entity". With no ASM there is no way into the tracker, so
 * the two threads take turns instead: while a window is open, each holds this lock across the part of
 * its tick that calls the tracker, and only one is ever inside it.
 *
 * <p>A turn is waited for with a timeout, never indefinitely: if either side were ever to wait on the
 * other while holding it, the waiter goes ahead after {@link #WAIT_MILLIS} (racing, as before this
 * class) rather than the game hanging.
 *
 * <p>Pure: no Minecraft class.
 */
public final class TrackerTurns {

    /** The longest a tick waits for the other side's turn to end. */
    static final long WAIT_MILLIS = 1_000L;

    private static final ReentrantLock LOCK = new ReentrantLock();
    private static volatile boolean open;

    private TrackerTurns() {
    }

    /** A profiling window opened: from now, ticks take turns. */
    public static void open() {
        open = true;
    }

    /** The window closed: ticks run as they like again. A turn already taken is still ended by its own {@link #end}. */
    public static void close() {
        open = false;
    }

    public static boolean isOpen() {
        return open;
    }

    /**
     * At the start of a tick: takes this thread's turn if a window is open, waiting at most
     * {@link #WAIT_MILLIS} for the other side's to end.
     *
     * @return whether the turn was taken
     */
    public static boolean begin() {
        if (!open) {
            return false;
        }
        try {
            return LOCK.tryLock(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** At the end of a tick: ends this thread's turn, every hold of it, if it has one. Safe to call when it has none. */
    public static void end() {
        while (LOCK.isHeldByCurrentThread()) {
            LOCK.unlock();
        }
    }
}
