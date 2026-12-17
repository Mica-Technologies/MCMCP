package com.micatechnologies.minecraft.mcmcp.chunkload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Which cubes a Cubic Chunks call loads, how many that is, and when it is too many (#252). */
class CubeRequestTest {

    @Test
    void aBoxsYRangeAsksForTheCubesItOverlapsInEveryColumnAndNoMore() {
        CubeRequest request = CubeRequest.blocks(0, 31);
        assertArrayEquals(new int[] {0, 1}, request.cubeYs(ChunkKeys.of(5, -3)));
        assertEquals(2L, request.count(ChunkKeys.of(-100, 7)));
        assertArrayEquals(new int[] {0, 1}, CubeRequest.blocks(31, 0).cubeYs(0L), "corners either way round");
        assertArrayEquals(new int[] {1}, CubeRequest.blocks(16, 17).cubeYs(0L));
    }

    @Test
    void negativeYLandsInItsOwnCubeNotCubeZero() {
        assertArrayEquals(new int[] {-1}, CubeRequest.blocks(-16, -1).cubeYs(0L));
        assertArrayEquals(new int[] {-1, 0}, CubeRequest.blocks(-1, 0).cubeYs(0L));
        CubeRequest deep = CubeRequest.blocks(-30_000_000, -29_999_990);
        assertArrayEquals(new int[] {-30_000_000 >> 4}, deep.cubeYs(0L), "full-range y, not a truncated key");
        assertEquals(-30_000_000 >> 4 << 4, deep.minBlockY());
    }

    @Test
    void cellsAskOnlyForTheCubesTheirOwnColumnHasACellIn() {
        CubeRequest request = CubeRequest.cells(Arrays.asList(
            new int[] {0, 5, 0}, new int[] {1, 2000, 1}, new int[] {20, -40, 0}, new int[] {3, 7, 3}));
        long here = ChunkKeys.ofBlock(0, 0);
        long there = ChunkKeys.ofBlock(20, 0);
        assertArrayEquals(new int[] {0, 2000 >> 4}, request.cubeYs(here), "two cubes, not the 125 between them");
        assertArrayEquals(new int[] {-3}, request.cubeYs(there));
        assertEquals(0L, request.count(ChunkKeys.of(9, 9)), "a column with no cell asks for nothing");
        assertEquals(3L, request.count(Arrays.asList(here, there, ChunkKeys.of(9, 9))));
        assertEquals(2L, request.mostPerColumn());
    }

    @Test
    void anEmptyListOfCellsAsksForNothingAndDerivesNoRange() {
        CubeRequest request = CubeRequest.cells(Collections.<int[]>emptyList());
        assertEquals(0L, request.count(Collections.singleton(0L)));
        assertEquals(0L, request.mostPerColumn());
        assertEquals(0, request.cubeYs(0L).length);
    }

    @Test
    void aTallBoxOverManyColumnsIsCountedWithoutWrapping() {
        CubeRequest whole = CubeRequest.blocks(-30_000_000, 30_000_000);
        Set<Long> columns = columns(4096);
        long count = whole.count(columns);
        assertEquals(3_750_001L * 4096L, count, "past an int, and counted, not listed");
        assertTrue(count > Integer.MAX_VALUE);
    }

    @Test
    void aCallOverTheCubeLimitIsRefusedInWordsNamingTheSettingAndOneWithinItIsNot() {
        CubeRequest request = CubeRequest.blocks(0, 255);
        assertNull(request.refusal(columns(256), 4096), "256 columns by 16 cubes is exactly the limit");
        String refusal = request.refusal(columns(257), 4096);
        assertNotNull(refusal);
        assertTrue(refusal.contains("chunks.maxCubesPerCall"), refusal);
        assertTrue(refusal.contains("4112"), refusal);
        assertTrue(refusal.contains("Nothing was loaded"), refusal);
        assertNotNull(CubeRequest.blocks(-30_000_000, 30_000_000).refusal(columns(1), 65536),
            "a column the world's whole height is refused, not listed");
    }

    @Test
    void aTiledReadsPiecesShrinkSoATallBoxsPieceStaysWithinTheLimit() {
        assertEquals(64, CubeRequest.tileChunks(64, 2, 4096), "a short box keeps the configured piece");
        assertEquals(16, CubeRequest.tileChunks(64, 256, 4096), "4096 / 256 cubes a column");
        assertEquals(1, CubeRequest.tileChunks(64, 4096, 4096));
        assertEquals(0, CubeRequest.tileChunks(64, 4097, 4096), "one column alone is over: refused");
        assertEquals(64, CubeRequest.tileChunks(64, 0, 4096), "no cubes asked: the piece is unchanged");
    }

    @Test
    void cubeLoadsAreChargedAFractionOfALoadRoundedUp() {
        assertEquals(0, CubeRequest.loadsFor(0));
        assertEquals(1, CubeRequest.loadsFor(1));
        assertEquals(1, CubeRequest.loadsFor(CubeRequest.CUBES_PER_LOAD));
        assertEquals(2, CubeRequest.loadsFor(CubeRequest.CUBES_PER_LOAD + 1));
        assertEquals(Integer.MAX_VALUE, CubeRequest.loadsFor(Long.MAX_VALUE - CubeRequest.CUBES_PER_LOAD));
    }

    @Test
    void aBuilderGathersOnlyTheCubesItsCellsSectionsAndBoxesReachColumnByColumn() {
        CubeRequest request = new CubeRequest.Builder()
            .cell(0, 5, 0)
            .cell(15, 10, 15)
            .cube(0, 40, 0)
            .box(0, 64, 16, 0, 80, 16)
            .sections(Collections.singletonList(new com.micatechnologies.minecraft.mcmcp.regions.SectionKey(1, -2, 1)))
            .build();
        assertArrayEquals(new int[] {0, 40}, request.cubeYs(ChunkKeys.of(0, 0)), "one cube for two cells in it");
        assertArrayEquals(new int[] {4, 5}, request.cubeYs(ChunkKeys.of(0, 1)), "a box over a cube boundary");
        assertArrayEquals(new int[] {-2}, request.cubeYs(ChunkKeys.of(1, 1)), "a section is one cube");
        assertEquals(0L, request.count(ChunkKeys.of(1, 0)));
        assertEquals(5L, request.count(Arrays.asList(ChunkKeys.of(0, 0), ChunkKeys.of(0, 1), ChunkKeys.of(1, 1))));
    }

    @Test
    void aBuilderGivenNothingAsksForNothing() {
        CubeRequest.Builder builder = new CubeRequest.Builder();
        assertTrue(builder.isEmpty(), "so a caller can treat it as naming no y");
        CubeRequest request = builder.build();
        assertEquals(0L, request.count(Collections.singleton(0L)));
        assertEquals(0L, request.mostPerColumn());
    }

    @Test
    void aBoxTooTallToListIsCountedAndRefusedWithoutBeingWalked() {
        CubeRequest request = new CubeRequest.Builder()
            .cell(0, 0, 0)
            .box(0, -30_000_000, 0, 0, 30_000_000, 0)
            .build();
        assertTrue(request.count(Collections.singleton(ChunkKeys.of(0, 0))) > CubeRequest.MAX_LISTED);
        String refusal = request.refusal(Collections.singleton(ChunkKeys.of(0, 0)), 65536);
        assertNotNull(refusal, "over every limit the setting allows, so refused before anything loads");
        assertTrue(refusal.contains(String.valueOf(-30_000_000 >> 4 << 4)), "names the box's own y: " + refusal);
    }

    private static Set<Long> columns(int count) {
        Set<Long> set = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            set.add(ChunkKeys.of(i, 0));
        }
        return set;
    }
}
