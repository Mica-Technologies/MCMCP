package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Cells whose light could not spread, and the chunks it takes to finish them (#266). */
class LightEdgesTest {

    @Test
    void aCellNeedsEveryChunkWithinSixteenBlocks() {
        assertEquals(9, LightEdges.chunksRound(CellKey.of(0, 64, 0)).size());
        assertTrue(LightEdges.chunksRound(CellKey.of(0, 64, 0)).contains(ChunkKeys.of(-1, -1)));
    }

    @Test
    void neighboursShareTheirChunksAndGroupsStayWithinTheRoom() {
        List<LightEdges.Group> one = LightEdges.groups(Arrays.asList(CellKey.of(1, 64, 1), CellKey.of(5, 64, 5)), 25);
        assertEquals(1, one.size());
        assertEquals(9, one.get(0).chunks.size());
        List<LightEdges.Group> far = LightEdges.groups(Arrays.asList(CellKey.of(0, 64, 0), CellKey.of(5000, 64, 0),
            CellKey.of(4, 70, 4)), 12);
        assertEquals(2, far.size());
        int cells = 0;
        for (LightEdges.Group group : far) {
            assertTrue(group.chunks.size() <= 12);
            cells += group.cells.size();
        }
        assertEquals(3, cells);
    }

    @Test
    void aCellNeedingMoreThanTheRoomIsStillInAGroupForItsLoaderToRefuse() {
        assertEquals(1, LightEdges.groups(Collections.singletonList(CellKey.of(0, 64, 0)), 4).size());
    }

    @Test
    void aCellPutBackIsNoLongerWaitedForAndTakingEmptiesTheList() {
        LightEdges edges = new LightEdges();
        edges.add(0, 1, 64, 1);
        edges.add(0, 1, 64, 1);
        edges.add(-1, 2, 64, 2);
        edges.remove(-1, 2, 64, 2);
        assertEquals(1, edges.take().get(0).size());
        assertTrue(edges.isEmpty());
    }
}
