package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A column hold carries the cubes MCMCP loaded in it, and gives back exactly those with it (#252). */
class HoldCubesTest {

    @Test
    void aHoldCarriesOnlyTheCubesRecordedForItAndOnlyInColumnsItHolds() {
        HoldLedger ledger = new HoldLedger();
        HoldLedger.Hold hold = ledger.create("endpoint/a", 0, columns(0, 2), true, 0L, 1L, 3_600_000L);
        ledger.add(hold);
        assertTrue(ledger.recordCubeLoaded(hold.id, 0L, 3));
        assertTrue(ledger.recordCubeLoaded(hold.id, 0L, -2));
        assertTrue(ledger.recordCubeLoaded(hold.id, 0L, 3), "the same cube twice is one cube");
        assertFalse(ledger.recordCubeLoaded(hold.id, 99L, 0), "a column the hold does not hold carries nothing");
        assertFalse(ledger.recordCubeLoaded("h404", 0L, 0), "nor does a hold that is gone");
        assertEquals(2, hold.cubesLoaded());
        assertEquals(2, ledger.cubesLoaded());
    }

    @Test
    void releasingTheLastHoldOfAColumnGivesBackExactlyTheCubesMcmcpLoadedThere() {
        HoldLedger ledger = new HoldLedger();
        HoldLedger.Hold hold = ledger.create("endpoint/a", 0, columns(0, 2), true, 0L, 1L, 3_600_000L);
        ledger.add(hold);
        ledger.recordCubeLoaded(hold.id, 1L, 7);
        ledger.recordCubeLoaded(hold.id, 1L, -1);
        List<HoldLedger.Released> released = ledger.remove(hold.id);
        assertEquals(2, released.size());
        for (HoldLedger.Released column : released) {
            assertArrayEquals(column.place.chunk == 1L ? new int[] {-1, 7} : new int[0], column.cubes,
                "column " + column.place.chunk);
        }
        assertEquals(0, ledger.cubesLoaded());
    }

    @Test
    void aColumnAnotherHoldStillHoldsKeepsItsCubesAndThatHoldCarriesThemOn() {
        HoldLedger ledger = new HoldLedger();
        HoldLedger.Hold first = ledger.create("endpoint/a", 0, columns(0, 2), true, 0L, 1L, 3_600_000L);
        HoldLedger.Hold second = ledger.create("job:1", 0, columns(1, 2), false, 0L, 60_000L, 3_600_000L);
        ledger.add(first);
        ledger.add(second);
        ledger.recordCubeLoaded(first.id, 0L, 4);
        ledger.recordCubeLoaded(first.id, 1L, 5);
        List<HoldLedger.Released> released = ledger.remove(first.id);
        assertEquals(1, released.size(), "column 1 is still held");
        assertEquals(0L, released.get(0).place.chunk);
        assertArrayEquals(new int[] {4}, released.get(0).cubes);
        assertEquals(1, second.cubesLoaded(), "the cube of column 1 rides on the hold that still holds it");
        List<HoldLedger.Released> later = ledger.remove(second.id);
        boolean found = false;
        for (HoldLedger.Released column : later) {
            if (column.place.chunk == 1L) {
                assertArrayEquals(new int[] {5}, column.cubes);
                found = true;
            }
        }
        assertTrue(found, "given back once its column's last hold ends");
    }

    @Test
    void cubesCountTowardNoCapAndChangeNothingACapReads() {
        HoldLedger ledger = new HoldLedger();
        HoldLedger.Caps caps = new HoldLedger.Caps(100, 0, 50);
        HoldLedger.Hold hold = ledger.create("endpoint/a", 0, columns(0, 10), false, 0L, 60_000L, 3_600_000L);
        ledger.add(hold);
        long version = ledger.version();
        int room = ledger.room("endpoint/a", caps);
        for (int y = -500; y < 500; y++) {
            ledger.recordCubeLoaded(hold.id, 3L, y);
        }
        assertEquals(1000, hold.cubesLoaded());
        assertEquals(version, ledger.version(), "the admission line has nothing new to walk for");
        assertEquals(room, ledger.room("endpoint/a", caps));
        assertEquals(10, ledger.heldChunks("endpoint/a"));
    }

    private static Set<Long> columns(long from, int count) {
        Set<Long> set = new HashSet<>();
        for (long i = 0; i < count; i++) {
            set.add(from + i);
        }
        return set;
    }
}
