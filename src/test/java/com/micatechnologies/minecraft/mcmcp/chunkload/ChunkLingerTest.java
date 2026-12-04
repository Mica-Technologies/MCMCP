package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ChunkLingerTest {

    private static HoldLedger.Place place(int x, int z) {
        return new HoldLedger.Place(0, ChunkKeys.of(x, z));
    }

    @Test
    void aChunkGivenBackStaysUntilItsTimeIsUp() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        assertTrue(linger.add(place(1, 1), 1_000L).isEmpty());
        assertTrue(linger.due(60_999L).isEmpty(), "not before its minute is out");
        assertEquals(Collections.singletonList(place(1, 1)), linger.due(61_000L));
        assertFalse(linger.contains(place(1, 1)), "taken out of the line once due");
        assertTrue(linger.due(200_000L).isEmpty(), "and handed back once only");
    }

    @Test
    void aChunkTakenAgainStopsLingeringAndIsNeverUnloadedUnderItsNewHold() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        linger.add(place(1, 1), 1_000L);
        assertTrue(linger.take(place(1, 1)), "it was lingering: the governor marks it as one MCMCP loaded");
        assertFalse(linger.take(place(1, 1)), "once only");
        assertTrue(linger.due(100_000L).isEmpty(), "a held chunk is not the linger's to unload");
    }

    @Test
    void givingAChunkBackAgainStartsItsTimeAgain() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        linger.add(place(1, 1), 1_000L);
        linger.add(place(1, 1), 30_000L);
        assertTrue(linger.due(61_000L).isEmpty());
        assertEquals(1, linger.due(90_000L).size());
    }

    @Test
    void pastTheCapTheOldestArePushedOutForTheCallerToUnloadNow() {
        ChunkLinger linger = new ChunkLinger(60_000L, 2);
        linger.add(place(1, 1), 1_000L);
        linger.add(place(2, 2), 2_000L);
        List<HoldLedger.Place> out = linger.add(place(3, 3), 3_000L);
        assertEquals(Collections.singletonList(place(1, 1)), out);
        assertEquals(2, linger.size());
        assertTrue(linger.contains(place(2, 2)));
        assertTrue(linger.contains(place(3, 3)));
    }

    @Test
    void withNoRoomAtAllAChunkIsHandedStraightBack() {
        ChunkLinger linger = new ChunkLinger(60_000L, 0);
        assertEquals(Collections.singletonList(place(1, 1)), linger.add(place(1, 1), 1_000L));
        assertEquals(0, linger.size());
    }

    @Test
    void theSameChunkInAnotherDimensionIsAnotherChunk() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        linger.add(place(1, 1), 1_000L);
        assertFalse(linger.take(new HoldLedger.Place(-1, ChunkKeys.of(1, 1))));
        assertTrue(linger.contains(place(1, 1)));
    }

    @Test
    void drainingHandsEveryLingeringChunkBack() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        linger.add(place(1, 1), 1_000L);
        linger.add(place(2, 2), 2_000L);
        assertEquals(Arrays.asList(place(1, 1), place(2, 2)), linger.drain());
        assertEquals(0, linger.size());
    }

    /**
     * The stall this exists for: a contact sheet of a place, a second place and the first again, taken
     * three times in a minute. Each view loads about 72 chunks. Unloaded at once, every view loaded its
     * chunks again and the third sheet ran out of the caller's 400 loads a minute; lingering, only the
     * first visit to each place loads.
     */
    @Test
    void aSeriesOfSheetsGoingBackToTheSamePlacesStaysWithinTheLoadBudget() {
        int[][] views = {{0, 0}, {20, 20}, {0, 0}};
        assertTrue(loadsFor(views, 3, false) > 400, "today's unloading runs out of a minute's budget");
        assertEquals(144, loadsFor(views, 3, true), "lingering, each place is loaded once");
    }

    /** Loads a series of sheets makes within one minute, each view a 9 x 8 box at its corner. */
    private static int loadsFor(int[][] views, int sheets, boolean lingering) {
        ChunkLinger linger = new ChunkLinger(60_000L, ChunkLinger.MAX_CHUNKS);
        LoadBudget budget = new LoadBudget();
        long now = 0L;
        for (int sheet = 0; sheet < sheets; sheet++) {
            for (int[] view : views) {
                int loads = 0;
                List<HoldLedger.Place> box = new java.util.ArrayList<>();
                for (int x = view[0]; x < view[0] + 9; x++) {
                    for (int z = view[1]; z < view[1] + 8; z++) {
                        box.add(place(x, z));
                    }
                }
                for (HoldLedger.Place chunk : box) {
                    if (!linger.take(chunk)) {
                        loads++;
                    }
                }
                budget.record("player:a", loads, now);
                for (HoldLedger.Place chunk : box) {
                    if (lingering) {
                        linger.add(chunk, now);
                    }
                }
                now += 1_000L;
            }
            now += 5_000L;
        }
        return budget.lastMinute("player:a", now);
    }
    @Test
    void loweringTheCapUnloadsTheOldestAtOnceAndZeroTurnsLingeringOff() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        linger.add(place(1, 1), 1_000L);
        linger.add(place(2, 2), 2_000L);
        linger.add(place(3, 3), 3_000L);
        assertEquals(Arrays.asList(place(1, 1), place(2, 2)), linger.setMaxChunks(1));
        assertEquals(1, linger.size());
        assertEquals(Collections.singletonList(place(3, 3)), linger.setMaxChunks(0));
        assertEquals(Collections.singletonList(place(4, 4)), linger.add(place(4, 4), 4_000L),
            "with the cap at 0 a chunk given back is unloaded straight away");
        assertEquals(0, linger.size());
    }

    @Test
    void saysHowLongUntilTheLastLingeringChunkIsUnloaded() {
        ChunkLinger linger = new ChunkLinger(60_000L, 16);
        assertEquals(0, linger.secondsLeft(0L));
        linger.add(place(1, 1), 1_000L);
        linger.add(place(2, 2), 10_000L);
        assertEquals(60, linger.secondsLeft(10_000L));
        assertEquals(0, linger.secondsLeft(70_000L));
    }
}
