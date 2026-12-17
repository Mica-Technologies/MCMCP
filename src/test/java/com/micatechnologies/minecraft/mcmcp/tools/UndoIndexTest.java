package com.micatechnologies.minecraft.mcmcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** What a prune decides from the index alone, with no folder behind it. */
class UndoIndexTest {

    private static UndoIndex.Entry entry(long number, String owner, String client, long bytes) {
        return new UndoIndex.Entry(number, owner, client, bytes);
    }

    @Test
    void aPruneForgetsWhatItNamesSoTheNextOneDoesNotNameItAgain() {
        UndoIndex index = new UndoIndex();
        for (long i = 1; i <= 5; i++) {
            index.put(entry(i, "a", "x", 10));
        }
        UndoIndex.Plan first = index.prune(new UndoIndex.Limits(2, 0, 0, 0));
        assertEquals(Arrays.asList(3L, 2L, 1L), first.delete);
        assertEquals(3, first.byOwner);
        assertEquals(2, index.size());
        assertTrue(index.prune(new UndoIndex.Limits(2, 0, 0, 0)).delete.isEmpty());
    }

    @Test
    void aPointDeletedForOneLimitTakesNoRoomInAnother() {
        UndoIndex index = new UndoIndex();
        // Newest first: 6 and 5 are owner a's, then 4 is a's third and goes for the owner limit. With
        // a world ceiling of 3, owner b's 3 is still the third kept, and only 2 and 1 go for it.
        index.put(entry(6, "a", "x", 10));
        index.put(entry(5, "a", "x", 10));
        index.put(entry(4, "a", "x", 10));
        index.put(entry(3, "b", "y", 10));
        index.put(entry(2, "c", "y", 10));
        index.put(entry(1, "d", "y", 10));
        UndoIndex.Plan plan = index.prune(new UndoIndex.Limits(2, 0, 3, 0));
        assertEquals(1, plan.byOwner);
        assertEquals(2, plan.byTotal);
        assertEquals(Arrays.asList(4L, 2L, 1L), plan.delete);
    }

    @Test
    void theNewestPointIsKeptWhateverItsSizeAndEverythingPastTheFirstMisfitGoes() {
        UndoIndex index = new UndoIndex();
        index.put(entry(4, "a", "x", 5000));
        index.put(entry(3, "a", "x", 10));
        index.put(entry(2, "a", "x", 10));
        UndoIndex.Plan plan = index.prune(new UndoIndex.Limits(50, 0, 0, 1000));
        assertTrue(plan.newestOverLimit);
        assertEquals(5000, plan.newestBytes);
        assertEquals(Arrays.asList(3L, 2L), plan.delete);
        assertEquals(2, plan.bySize);
    }

    @Test
    void zeroIsNoLimit() {
        UndoIndex index = new UndoIndex();
        for (long i = 1; i <= 2000; i++) {
            index.put(entry(i, "a", "x", 1 << 20));
        }
        assertTrue(index.prune(new UndoIndex.Limits(0, 0, 0, 0)).delete.isEmpty());
        assertEquals(2000, index.size());
    }

    @Test
    void aClientNameIsTheRecordedOneOrElseTheLabelWithoutItsConnection() {
        assertEquals("road-painter", UndoIndex.clientOf("road-painter", "orchestrator:c3", "anything (c3)"));
        assertEquals("claude-code", UndoIndex.clientOf(null, "orchestrator:c3", "claude-code (c3)"));
        assertEquals("claude-code", UndoIndex.clientOf("", "orchestrator:c3/agent:mason", "mason via claude-code (c3)"));
        assertEquals("py-client 1.2", UndoIndex.clientOf(null, "session:abc", "py-client 1.2 (session abcdef01)"));
        // A companion player's points are the player's, whichever agent of theirs wrote.
        assertEquals("player:1234", UndoIndex.clientOf(null, "player:1234", "Alex"));
        assertEquals("", UndoIndex.clientOf(null, "", null));
        assertFalse(UndoIndex.clientOf(null, "orchestrator", "an agent through the orchestrator").isEmpty());
    }
}
