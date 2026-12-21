package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** What a use is told when its chunk is out of reach (#257). */
class UnloadedChunkTest {

    @Test
    void aChunkNeverGeneratedHasItsOwnCodeSoAScriptDoesNotRetryWithLoad() {
        assertEquals("unloaded", UnloadedChunk.code(true, false));
        assertEquals("unloadedNeighbour", UnloadedChunk.code(true, true));
        assertEquals("ungenerated", UnloadedChunk.code(false, false));
        assertEquals("ungeneratedNeighbour", UnloadedChunk.code(false, true));
        assertTrue(UnloadedChunk.isUngenerated("ungeneratedNeighbour"));
        assertFalse(UnloadedChunk.isUngenerated("unloaded"));
    }

    @Test
    void aChunkNeverGeneratedIsPointedAtPregenAndNeverAtLoad() {
        String advice = UnloadedChunk.advice("[-83,-29]", false, true);
        assertTrue(advice.contains("[-83,-29]") && advice.contains("server_pregen_chunks"), advice);
        assertFalse(advice.contains("Pass load: true"), advice);
    }

    @Test
    void passingLoadIsAdvisedOnlyWhenItWasNotPassed() {
        assertTrue(UnloadedChunk.advice("[1,2]", true, false).contains("Pass load: true"));
        String asked = UnloadedChunk.advice("[1,2]", true, true);
        assertFalse(asked.contains("Pass load: true"), asked);
        assertTrue(asked.contains("server_keep_loaded"), asked);
    }

    @Test
    void aCubeNeverGeneratedIsNotPointedAtPregenWhichMakesNoCubes() {
        String advice = UnloadedChunk.advice("[4,5]", false, true, -1);
        assertTrue(advice.contains("from y -16 to -1") && advice.contains("a player comes near"), advice);
        assertFalse(advice.contains("Generate it with server_pregen_chunks"), advice);
        String unloaded = UnloadedChunk.advice("[4,5]", true, false, 20);
        assertTrue(unloaded.contains("from y 320 to 335") && unloaded.contains("giving y and toY"), unloaded);
        String batch = UnloadedChunk.batchHint(0, 2, true, true);
        assertTrue(batch.contains("a player comes near"), batch);
        assertFalse(batch.contains("Generate those chunks with"), batch);
    }

    @Test
    void aBatchHearsOnceOfEachKindItMetAndNothingWhenItMetNeither() {
        assertNull(UnloadedChunk.batchHint(0, 0, true));
        String both = UnloadedChunk.batchHint(2, 5, false);
        assertTrue(both.contains("5 use(s) are 'ungenerated'") && both.contains("server_pregen_chunks"), both);
        assertTrue(both.contains("2 use(s) are 'unloaded'") && both.contains("Pass load: true"), both);
        String onlyUngenerated = UnloadedChunk.batchHint(0, 3, true);
        assertFalse(onlyUngenerated.contains("'unloaded'"), onlyUngenerated);
    }
}
