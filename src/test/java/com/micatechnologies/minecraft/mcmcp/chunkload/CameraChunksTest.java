package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CameraChunksTest {

    private static long total(List<int[]> rects) {
        return CameraChunks.chunksOf(rects).size();
    }

    @Test
    void aViewOfANearbySubjectStreamsBothWithTheRingThatLetsThemDraw() {
        List<int[]> plan = CameraChunks.plan(new double[] {1500.5, 90, 20.5}, new double[] {1530, 70, 40}, 12);
        assertEquals(1, plan.size());
        int cam = 1500 >> 4;
        int sub = 1530 >> 4;
        assertArrayEquals(new int[] {cam - 3, (20 >> 4) - 3, sub + 3, (40 >> 4) + 3}, plan.get(0));
        assertTrue(total(plan) <= CameraChunks.MAX_CHUNKS);
    }

    @Test
    void theCamerasOwnChunkAndThoseTheSettleWaitsForAreAlwaysStreamed() {
        double[] from = {-2000, 120, 3000};
        double[] subject = {-2000 + 200, 70, 3000 + 200};
        Set<Long> streamed = CameraChunks.chunksOf(CameraChunks.plan(from, subject, 16));
        for (long key : CameraChunks.needed(from, subject, 16)) {
            assertTrue(streamed.contains(key), "the settle waits for " + ChunkKeys.describe(key));
        }
        assertTrue(streamed.contains(ChunkKeys.ofBlock((int) subject[0], (int) subject[2])), "what it looks at");
        assertTrue(total(CameraChunks.plan(from, subject, 16)) <= CameraChunks.MAX_CHUNKS);
    }

    @Test
    void aSubjectPastTheRenderDistanceIsStreamedOnlyAsFarAsCanBeDrawn() {
        double[] from = {0, 100, 0};
        List<int[]> plan = CameraChunks.plan(from, new double[] {5000, 70, 0}, 8);
        for (int[] rect : plan) {
            assertTrue(rect[2] <= 8, "nothing past the render distance: " + Arrays.toString(rect));
            assertTrue(rect[0] >= -8 && rect[1] >= -8 && rect[3] <= 8, Arrays.toString(rect));
        }
        assertTrue(CameraChunks.chunksOf(plan).contains(ChunkKeys.of(0, 0)));
    }

    @Test
    void noPlanEverStreamsMoreThanOneViewsShare() {
        double[][] subjects = {{300, 70, 300}, {-250, 70, 90}, {0, 70, 0}, {160, 70, -160}, {700, 70, 700}};
        for (double[] subject : subjects) {
            for (int distance : new int[] {2, 6, 12, 16, 32}) {
                List<int[]> plan = CameraChunks.plan(new double[] {1, 90, 1}, subject, distance);
                assertTrue(total(plan) <= CameraChunks.MAX_CHUNKS, Arrays.toString(subject) + " at " + distance);
                for (int[] rect : plan) {
                    assertTrue(CameraChunks.count(rect) <= CameraChunks.MAX_CHUNKS);
                    assertTrue(rect[0] <= rect[2] && rect[1] <= rect[3], Arrays.toString(rect));
                }
            }
        }
    }

    @Test
    void aNearCameraAimedAtAFarPointNeedsOnlyWhatItCanDraw() {
        Set<Long> needed = CameraChunks.needed(new double[] {0, 100, 0}, new double[] {5000, 70, 0}, 8);
        assertTrue(needed.contains(ChunkKeys.of(8, 0)), "the subject stands at the render distance's edge");
        assertFalse(needed.contains(ChunkKeys.ofBlock(5000, 0)));
        assertEquals(26, needed.size());
    }

    @Test
    void aBlockBoxCoversTheWholeOfItsChunks() {
        assertArrayEquals(new int[] {-32, 16, 47, 63}, CameraChunks.blockBox(new int[] {-2, 1, 2, 3}));
        int[] box = CameraChunks.blockBox(new int[] {-2, 1, 2, 3});
        assertEquals(15, ChunkKeys.boxCount(box[0], box[1], box[2], box[3]));
    }

    @Test
    void onlyChunksTheClientDidNotHoldBeforeAreDropped() {
        Set<Long> before = new HashSet<>(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(1, 0)));
        Set<Long> added = CameraChunks.added(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(2, 0), ChunkKeys.of(3, 0)),
            before);
        assertEquals(new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(2, 0), ChunkKeys.of(3, 0))), added);
    }

    @Test
    void aStreamThatNeverListedWhatItSentStillHasItsChunksDropped() {
        // The second box of a view timed out after the server had sent two of its chunks.
        Set<Long> pending = new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(0, 0)));
        Set<Long> attempted = new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(5, 5),
            ChunkKeys.of(6, 5), ChunkKeys.of(7, 5)));
        Set<Long> heldNow = new HashSet<>(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(5, 5), ChunkKeys.of(6, 5)));
        assertEquals(new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(5, 5), ChunkKeys.of(6, 5))),
            CameraChunks.toDrop(pending, attempted, heldNow), "never one that did not arrive, never one held before");
    }

    @Test
    void aClientDroppingOnItsOwnKeepsEveryChunkTheServerMayBeSendingThePlayer() {
        Set<Long> drop = new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(10, 0), ChunkKeys.of(11, 0),
            ChunkKeys.of(12, -12), ChunkKeys.of(-100, 4)));
        // View distance 10, so 11 chunks out is kept for the server's re-centring and 12 is let go.
        Set<Long> safe = CameraChunks.safeToDropLocally(drop, 0, 0, 10);
        assertEquals(new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(12, -12), ChunkKeys.of(-100, 4))), safe);
    }

    @Test
    void decisionsFollowWhatTheCallerAskedAndWhatTheServerCanDo() {
        assertEquals(CameraChunks.Decision.BRING_PLAYER, CameraChunks.decide(true, true, 25, false, false));
        assertEquals(CameraChunks.Decision.OFF, CameraChunks.decide(false, false, 25, false, false));
        assertEquals(CameraChunks.Decision.HELD, CameraChunks.decide(false, true, 0, false, false));
        assertEquals(CameraChunks.Decision.HELD, CameraChunks.decide(false, true, 0, false, true));
        assertEquals(CameraChunks.Decision.REUSE, CameraChunks.decide(false, true, 0, true, true));
        assertEquals(CameraChunks.Decision.UNAVAILABLE, CameraChunks.decide(false, true, 3, false, true));
        assertEquals(CameraChunks.Decision.STREAM, CameraChunks.decide(false, true, 1, false, false));
    }

    @Test
    void aSheetDropsWhatItsNextViewDoesNotNeedOnlyOnceItHoldsTooMany() {
        Set<Long> pending = new LinkedHashSet<>();
        for (int i = 0; i < CameraChunks.SCOPE_SOFT_CAP; i++) {
            pending.add(ChunkKeys.of(i, 0));
        }
        Set<Long> next = new HashSet<>(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(1, 0)));
        assertTrue(CameraChunks.evictBefore(pending, next).isEmpty());
        pending.add(ChunkKeys.of(-1, -1));
        Set<Long> evicted = CameraChunks.evictBefore(pending, next);
        assertEquals(pending.size() - 2, evicted.size());
        assertFalse(evicted.contains(ChunkKeys.of(0, 0)));
    }

    @Test
    void aListOfChunksSurvivesTheWire() {
        Set<Long> keys = new LinkedHashSet<>(Arrays.asList(ChunkKeys.of(-1, 5), ChunkKeys.of(1875000, -1875000)));
        assertArrayEquals(new int[] {-1, 5, 1875000, -1875000}, CameraChunks.flatten(keys));
        assertEquals(keys, CameraChunks.unflatten(CameraChunks.flatten(keys)));
    }

    @Test
    void aSettleDoesNotWaitForChunksTheServerWasAskedForAndDidNotSend() {
        Set<Long> notComing = new HashSet<>(Arrays.asList(ChunkKeys.of(50, 48), ChunkKeys.of(50, 49),
            ChunkKeys.of(90, 90)));
        List<Long> awaited = CameraChunks.awaited(48, 48, 2, notComing);
        assertEquals(23, awaited.size(), "25 round the camera, less the two of them never sent");
        assertFalse(awaited.contains(ChunkKeys.of(50, 48)));
        assertTrue(awaited.contains(ChunkKeys.of(48, 48)), "the camera's own chunk is still waited for");
        assertTrue(awaited.contains(ChunkKeys.of(46, 46)));
    }

    @Test
    void withNothingStreamedEveryChunkRoundTheCameraIsWaitedFor() {
        assertEquals(25, CameraChunks.awaited(-3, 7, 2, new HashSet<>()).size());
    }
}
