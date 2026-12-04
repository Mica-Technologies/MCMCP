package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CameraChunksTallyTest {

    private static List<Long> row(int fromX, int toX) {
        List<Long> keys = new ArrayList<>();
        for (int x = fromX; x <= toX; x++) {
            keys.add(ChunkKeys.of(x, 0));
        }
        return keys;
    }

    @Test
    void aChunkInBothOfAViewsBoxesIsCountedOnce() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        List<Long> sent = new ArrayList<>(row(0, 9));
        sent.addAll(row(5, 14));
        Set<Long> added = tally.recordSent(sent, Collections.<Long>emptySet());
        assertEquals(15, tally.streamed);
        assertEquals(15, added.size());
        tally.recordServerDrop(added, 15, 0);
        assertEquals(15, tally.dropped);
        assertTrue(tally.balanced());
    }

    @Test
    void aLaterViewSentChunksAnEarlierViewAddedDoesNotCountThemAgain() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> first = tally.recordSent(row(0, 9), Collections.<Long>emptySet());
        // The second view's stream sends 5..14 again; 5..9 the client holds now, because of the first.
        Set<Long> second = tally.recordSent(row(5, 14), new HashSet<>(row(5, 9)));
        assertEquals(15, tally.streamed);
        assertEquals(0, tally.alreadyHeld);
        assertEquals(5, second.size());
        Set<Long> pending = new LinkedHashSet<>(first);
        pending.addAll(second);
        tally.recordServerDrop(pending, 15, 0);
        assertEquals(tally.streamed, tally.dropped);
        assertTrue(tally.balanced());
    }

    @Test
    void chunksTheClientHeldBeforeAreNamedAndNotDropped() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> added = tally.recordSent(row(0, 9), new HashSet<>(row(0, 2)));
        assertEquals(10, tally.streamed);
        assertEquals(3, tally.alreadyHeld);
        assertEquals(7, added.size());
        tally.recordServerDrop(added, 6, 1);
        assertEquals(6, tally.dropped);
        assertEquals(1, tally.keptWatched);
        assertTrue(tally.balanced());
    }

    @Test
    void aChunkDroppedMidSheetAndStreamedAgainCountsBothTimes() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> first = tally.recordSent(row(0, 3), Collections.<Long>emptySet());
        tally.recordServerDrop(first, 4, 0);
        Set<Long> again = tally.recordSent(row(0, 3), Collections.<Long>emptySet());
        tally.recordServerDrop(again, 4, 0);
        assertEquals(8, tally.streamed);
        assertEquals(8, tally.dropped);
        assertTrue(tally.balanced());
    }

    @Test
    void aDropTheServerAnsweredForAPlayerWhoLeftCountsTheChunksAsGoneWithTheWorld() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> added = tally.recordSent(row(0, 4), Collections.<Long>emptySet());
        tally.recordServerDrop(added, 0, 0);
        assertEquals(5, tally.goneWithWorld);
        assertTrue(tally.balanced());
    }

    @Test
    void aLocalDropLeavesTheNearChunksHeldAndSaysSo() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> added = tally.recordSent(row(0, 4), Collections.<Long>emptySet());
        tally.recordLocalDrop(added, 3);
        assertEquals(3, tally.dropped);
        assertEquals(2, tally.leftHeld);
        assertTrue(tally.balanced());
    }

    @Test
    void chunksAFailedStreamNeverListedAreCountedInBeforeTheyAreDropped() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> added = tally.recordSent(row(0, 1), Collections.<Long>emptySet());
        tally.recordUnlisted(3);
        Set<Long> toDrop = new LinkedHashSet<>(added);
        toDrop.addAll(row(10, 12));
        tally.recordServerDrop(toDrop, 5, 0);
        assertTrue(tally.balanced());
        tally.recordUnlisted(1);
        assertFalse(tally.balanced(), "one counted in and never out is caught");
    }

    @Test
    void aDimensionChangeAccountsForWhatTheOldWorldTookWithIt() {
        CameraChunks.Tally tally = new CameraChunks.Tally();
        Set<Long> added = tally.recordSent(row(0, 4), Collections.<Long>emptySet());
        tally.recordGone(added);
        assertEquals(5, tally.goneWithWorld);
        assertTrue(tally.balanced());
    }

    @Test
    void aCameraChunkTheServerHadNothingForIsBlamedOnTheServerNotTheRenderDistance() {
        String text = CameraChunks.notSentMessage(14000, 80, -2000, 875, -125, 289, 241, 0, 48, 48, false, false);
        assertTrue(text.contains("875, -125"), text);
        assertTrue(text.contains("server had nothing to send"), text);
        assertTrue(text.contains("289 chunks: 241 sent, 48 not sent (48 never generated)"), text);
        assertTrue(text.contains("bringPlayer"), text);
        assertTrue(text.contains("server_pregen_chunks"), text);
        assertFalse(text.contains("does not hold"), text);
        assertFalse(text.contains("blocks of the player"), text);
    }

    @Test
    void withoutLoadAccessTheMessageSaysSoAndHowToGetIt() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 49, 0, 0, 49, -1, true, false);
        assertTrue(text.contains("no 'load' access"), text);
        assertTrue(text.contains("'load' companion access"), text);
    }

    @Test
    void aBuiltChunkTheServerHadLoadedIsNeverCalledUngenerated() {
        // #245: a chunk inside a finished building was reported as "never generated (or never populated)".
        String text = CameraChunks.notSentMessage(-1392, 175, 4266, -87, 266, 77, 73, 0, 4, 0, 0,
            CameraChunks.NotSent.NOT_LOADED, false, false);
        assertFalse(text.contains("never generated"), text);
        assertFalse(text.contains("never populated"), text);
        assertTrue(text.contains("77 chunks: 73 sent, 4 not sent (4 generated but not loaded)"), text);
        assertTrue(text.contains("generated but was not loaded"), text);
    }

    @Test
    void theNotSentCountsAreSplitByWhyWhenTheServerSays() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 100, 90, 1, 9, 2, 3,
            CameraChunks.NotSent.UNPOPULATED, false, false);
        assertTrue(text.contains("90 sent, 9 not sent (2 never generated, 3 generated but never populated, 4 generated "
            + "but not loaded), 1 already being sent to the player"), text);
        assertTrue(text.contains("terrain was never populated"), text);
    }

    @Test
    void anUngeneratedCameraChunkIsSaidToBeUngenerated() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 49, 0, 0, 49, 49, 0,
            CameraChunks.NotSent.NEVER_GENERATED, false, false);
        assertTrue(text.contains("This chunk was never generated"), text);
        assertTrue(text.contains("server_pregen_chunks"), text);
    }

    @Test
    void anOlderServerThatDoesNotSayWhyIsNotClaimedToHaveSaid() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 49, 40, 0, 9, -1, -1,
            CameraChunks.NotSent.UNKNOWN, false, false);
        assertTrue(text.contains("does not say which"), text);
        assertFalse(text.contains("This chunk was never generated"), text);
    }

    @Test
    void whyAChunkWasNotSentComesFromTheServersListsAndIsUnknownWithoutThem() {
        long chunk = ChunkKeys.of(-87, 266);
        Set<Long> none = Collections.emptySet();
        Set<Long> it = Collections.singleton(chunk);
        assertEquals(CameraChunks.NotSent.NEVER_GENERATED, CameraChunks.whyNotSent(chunk, it, none, none, true));
        assertEquals(CameraChunks.NotSent.UNPOPULATED, CameraChunks.whyNotSent(chunk, none, it, none, true));
        assertEquals(CameraChunks.NotSent.BEING_SENT, CameraChunks.whyNotSent(chunk, none, none, it, true));
        assertEquals(CameraChunks.NotSent.NOT_LOADED, CameraChunks.whyNotSent(chunk, none, none, none, true));
        assertEquals(CameraChunks.NotSent.UNKNOWN, CameraChunks.whyNotSent(chunk, none, none, none, false),
            "an older server lists nothing, so a chunk in no list may be any of them");
        assertEquals(CameraChunks.NotSent.NEVER_GENERATED, CameraChunks.whyNotSent(chunk, it, none, none, false));
    }

    @Test
    void aCameraChunkLeftToThePlayersOwnViewIsNotBlamedOnLoading() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 49, 40, 9, 0, 0, 0,
            CameraChunks.NotSent.BEING_SENT, false, false);
        assertTrue(text.contains("already sending the player"), text);
        assertFalse(text.contains("not loaded"), text);
        assertFalse(text.contains("never generated"), text);
    }

    @Test
    void withoutLoadAccessAGeneratedChunkSaysHowToGetIt() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 49, 0, 0, 49, 0, 0,
            CameraChunks.NotSent.NOT_LOADED, true, false);
        assertTrue(text.contains("no 'load' access"), text);
        assertTrue(text.contains("'load' companion access"), text);
    }

    @Test
    void aViewReusingAnEarlierViewsChunksSaysTheEarlierViewAsked() {
        String text = CameraChunks.notSentMessage(0, 64, 0, 0, 0, 0, 0, 0, 0, -1, false, true);
        assertTrue(text.contains("earlier view of this call"), text);
        assertFalse(text.contains("0 chunks"), text);
        assertEquals(text, CameraChunks.notSentMessage(0, 64, 0, 0, 0, 0, 0, 0, 0, -1, false, true));
        assertTrue(Arrays.asList(text.split(" ")).contains("bringPlayer:"), text);
    }
}
