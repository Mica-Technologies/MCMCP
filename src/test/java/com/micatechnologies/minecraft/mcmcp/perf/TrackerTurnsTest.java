package com.micatechnologies.minecraft.mcmcp.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TrackerTurnsTest {

    @AfterEach
    void closeTheWindow() {
        TrackerTurns.end();
        TrackerTurns.close();
    }

    @Test
    void withNoWindowOpenATickTakesNoTurnAndWaitsForNothing() {
        assertFalse(TrackerTurns.begin());
        TrackerTurns.end();
    }

    @Test
    void whileAWindowIsOpenTheTwoSidesAreNeverInsideTheTrackerAtOnce() throws Exception {
        TrackerTurns.open();
        AtomicInteger inside = new AtomicInteger();
        AtomicBoolean overlapped = new AtomicBoolean();
        AtomicInteger untaken = new AtomicInteger();
        Runnable side = () -> {
            for (int tick = 0; tick < 200; tick++) {
                if (!TrackerTurns.begin()) {
                    untaken.incrementAndGet();
                    continue;
                }
                try {
                    if (inside.incrementAndGet() > 1) {
                        overlapped.set(true);
                    }
                    Thread.yield();
                    inside.decrementAndGet();
                }
                finally {
                    TrackerTurns.end();
                }
            }
        };
        Thread server = new Thread(side, "server");
        Thread client = new Thread(side, "client");
        server.start();
        client.start();
        server.join(30_000L);
        client.join(30_000L);
        assertFalse(overlapped.get(), "both sides were inside the tracker at once");
        assertEquals(0, untaken.get());
    }

    @Test
    void aTurnNeverEndedHoldsTheOtherSideOnlyForTheTimeoutNotForever() throws Exception {
        TrackerTurns.open();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread stuck = new Thread(() -> {
            TrackerTurns.begin();
            held.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            }
            catch (InterruptedException ignored) {
                // Ends the test thread.
            }
            TrackerTurns.end();
        }, "stuck");
        stuck.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        long started = System.nanoTime();
        assertFalse(TrackerTurns.begin(), "the other side goes ahead without a turn");
        long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(waited >= TrackerTurns.WAIT_MILLIS - 50 && waited < 5_000L, "waited " + waited + " ms");
        release.countDown();
        stuck.join(5_000L);
    }

    @Test
    void aTurnTakenTwiceIsEndedByOneEnd() {
        TrackerTurns.open();
        assertTrue(TrackerTurns.begin());
        assertTrue(TrackerTurns.begin());
        TrackerTurns.end();
        AtomicBoolean other = new AtomicBoolean();
        Thread thread = new Thread(() -> {
            other.set(TrackerTurns.begin());
            TrackerTurns.end();
        });
        thread.start();
        try {
            thread.join(5_000L);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertTrue(other.get(), "the turn was still held after end()");
    }
}
