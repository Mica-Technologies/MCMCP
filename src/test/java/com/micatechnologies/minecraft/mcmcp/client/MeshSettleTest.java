package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MeshSettleTest {

    private static final int NONE_DUE = Integer.MIN_VALUE;
    private static final long HOME = 1L;
    private static final long FAR = 2L;

    @Test
    void anEmptyQueueOverAGridNobodyRemeshedIsNotSettled() {
        // The contact sheet's third view: the grid came home from a far camera, every section here is
        // unbuilt and none is queued, so the queue reads empty.
        MeshSettle settle = new MeshSettle(0L);
        assertTrue(settle.remeshDue(HOME));
        assertFalse(settle.poll(HOME, -1, 0, true, 0, 10L), "the grid has not come to the camera yet");
        assertFalse(settle.poll(HOME, -1, 0, true, 0, 20L));
        assertFalse(settle.poll(HOME, -1, 0, true, 0, 30L));
    }

    @Test
    void theStrandedSectionsAreQueuedOnceAndTheViewSettlesWhenTheyAreBuilt() {
        MeshSettle settle = new MeshSettle(0L);
        assertFalse(settle.poll(HOME, 120, 0, true, 0, 10L), "just queued: the queue fills on the next frame");
        assertFalse(settle.remeshDue(HOME), "not again at the same place");
        assertFalse(settle.poll(HOME, NONE_DUE, 0, false, 0, 20L), "building");
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 0, 30L));
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 0, 40L));
        assertEquals(120, settle.queuedInAll());
    }

    @Test
    void aGridThatMovesAfterItsRemeshIsRemeshedAgainWhereItStandsNow() {
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 0, 0, true, 0, 10L);
        assertTrue(settle.remeshDue(FAR));
        assertFalse(settle.poll(FAR, NONE_DUE, 0, true, 0, 20L), "this place was not remeshed");
        assertFalse(settle.poll(FAR, NONE_DUE, 0, true, 0, 30L));
        assertFalse(settle.poll(FAR, 7, 0, true, 0, 40L));
        assertFalse(settle.poll(FAR, NONE_DUE, 0, true, 0, 50L));
        assertTrue(settle.poll(FAR, NONE_DUE, 0, true, 0, 60L));
    }

    @Test
    void aViewWhoseGridHadNothingStrandedSettlesOnTwoQuietPolls() {
        MeshSettle settle = new MeshSettle(0L);
        assertFalse(settle.poll(HOME, 0, 0, true, 0, 10L));
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 0, 20L));
    }

    @Test
    void chunksMissingAtTheCameraHoldTheSettleOff() {
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 0, 3, true, 0, 10L);
        assertFalse(settle.poll(HOME, NONE_DUE, 3, true, 0, 20L));
        assertFalse(settle.poll(HOME, NONE_DUE, 3, true, 0, 30L));
    }

    @Test
    void anUnreadableGridIsNotWaitedFor() {
        MeshSettle settle = new MeshSettle(0L);
        assertFalse(settle.remeshDue(MeshSettle.GRID_UNREADABLE));
        assertFalse(settle.poll(MeshSettle.GRID_UNREADABLE, NONE_DUE, 0, true, 0, 10L));
        assertTrue(settle.poll(MeshSettle.GRID_UNREADABLE, NONE_DUE, 0, true, 0, 20L));
    }

    @Test
    void aGridThatNeverComesToTheCameraIsGivenUpOnAfterTheWait() {
        MeshSettle settle = new MeshSettle(0L);
        assertFalse(settle.poll(HOME, -1, 0, true, 0, 100L));
        assertFalse(settle.poll(HOME, -1, 0, true, 0, MeshSettle.GRID_WAIT_MILLIS));
        assertTrue(settle.gaveUpOnGrid());
        assertFalse(settle.remeshDue(HOME));
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 0, MeshSettle.GRID_WAIT_MILLIS + 10L));
    }

    @Test
    void aRebuildOutsideThePollsStartsTheQuietCountAgain() {
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 0, 0, true, 0, 10L);
        settle.rebuilding(40);
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 0, 20L));
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 0, 30L));
        assertEquals(40, settle.queuedInAll());
    }

    @Test
    void sectionsStillBeingCompiledHoldTheSettleOffThoughTheQueueIsEmpty() {
        // #275: a worker had taken the sections round the camera, so the queue read empty, and the
        // frame was read before any of them had a mesh: sky only, reported as settled.
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 5, 0, true, 0, 10L);
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 5, 20L));
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 5, 30L));
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 2, 40L));
        assertEquals(2, settle.unfinished());
        assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 0, 50L));
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 0, 60L));
    }

    @Test
    void sectionsWhoseCountStillFallsAreSlowAndNotQueuedAgain() {
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 0, 0, true, 3, 0L);
        settle.poll(HOME, NONE_DUE, 0, true, 2, MeshSettle.STUCK_MILLIS - 1L);
        assertFalse(settle.requeueDue(MeshSettle.STUCK_MILLIS + 10L));
        assertTrue(settle.requeueDue(2L * MeshSettle.STUCK_MILLIS), "unchanged for the whole wait");
    }

    @Test
    void stuckSectionsAreQueuedAgainAFewTimesAndThenNoLongerWaitedFor() {
        MeshSettle settle = new MeshSettle(0L);
        settle.poll(HOME, 0, 0, true, 1, 0L);
        long now = 0L;
        for (int i = 0; i < MeshSettle.MAX_REQUEUES; i++) {
            now += MeshSettle.STUCK_MILLIS;
            assertTrue(settle.requeueDue(now));
            assertFalse(settle.poll(HOME, NONE_DUE, 0, true, 1, now));
        }
        now += MeshSettle.STUCK_MILLIS;
        assertFalse(settle.requeueDue(now));
        settle.poll(HOME, NONE_DUE, 0, true, 1, now);
        assertTrue(settle.poll(HOME, NONE_DUE, 0, true, 1, now + 10L));
        assertEquals(1, settle.unfinished(), "still said, so the view is not called settled");
    }
}
