package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class YRangeTest {

    /** A Cubic Chunks world's default: 2^30 either way, the top exclusive in its own API. */
    private static final YRange CUBIC = new YRange(-(1 << 30), (1 << 30) - 1);

    @Test
    void aVanillaWorldIsZeroTo255AsEveryToolAssumedBefore() {
        assertTrue(YRange.VANILLA.isVanilla());
        assertTrue(YRange.VANILLA.contains(0));
        assertTrue(YRange.VANILLA.contains(255));
        assertFalse(YRange.VANILLA.contains(-1));
        assertFalse(YRange.VANILLA.contains(256));
        assertEquals(0, YRange.VANILLA.clamp(-40));
        assertEquals(255, YRange.VANILLA.clamp(9000));
        assertEquals(0, YRange.VANILLA.minSection());
        assertEquals(15, YRange.VANILLA.maxSection());
        assertEquals(256L, YRange.VANILLA.height());
        assertEquals("0-255", YRange.VANILLA.describe());
    }

    @Test
    void aCubicWorldTakesYFarAboveAndBelowVanilla() {
        assertFalse(CUBIC.isVanilla());
        assertTrue(CUBIC.contains(-5000));
        assertTrue(CUBIC.contains(100_000));
        assertNull(CUBIC.refusal("Cell 0", 700));
        assertNotNull(CUBIC.refusal("Cell 0", Integer.MAX_VALUE));
        assertEquals(-(1 << 26), CUBIC.minSection());
        assertEquals((1L << 31), CUBIC.height());
        assertEquals("-1073741824 to 1073741823", CUBIC.describe());
    }

    @Test
    void aCubicWorldIsWrittenOverItsWholeRangeBecauseEveryCellKeyKeepsItsY() {
        // Writes were once held to y -2,048 to 2,047, the 12 bits of y a packed cell key kept (#253).
        // The range a write is checked against is now the world's own, and cells 4,096 apart stay apart.
        assertNull(CUBIC.refusal("Cell 0", 2048));
        assertNull(CUBIC.refusal("Cell 0", -70_000));
        assertNull(CUBIC.refusal("Cell 0", CUBIC.max));
        assertNull(CUBIC.refusal("Cell 0", CUBIC.min));
        assertNotNull(CUBIC.refusal("Cell 0", (long) CUBIC.max + 1L));
        assertFalse(CellKey.of(0, 100, 0).equals(CellKey.of(0, 100 + 4096, 0)));
        assertFalse(CellKey.of(0, CUBIC.min, 0).equals(CellKey.of(0, CUBIC.max, 0)));
    }

    @Test
    void theRefusalNamesTheWorldsOwnRange() {
        String vanilla = YRange.VANILLA.refusal("Cell 3", 256);
        assertNotNull(vanilla);
        assertTrue(vanilla.contains("y=256") && vanilla.contains("0-255"), vanilla);
        String tall = new YRange(-64, 319).refusal("Cell 3", 400);
        assertNotNull(tall);
        assertTrue(tall.contains("-64 to 319"), tall);
    }

    @Test
    void anOverlapIsThePartOfASpanInsideTheWorldInEitherOrder() {
        assertArrayEquals(new int[] {0, 40}, YRange.VANILLA.overlap(40, -10));
        assertArrayEquals(new int[] {200, 255}, YRange.VANILLA.overlap(200, 9000));
        assertNull(YRange.VANILLA.overlap(300, 400));
        assertArrayEquals(new int[] {-300, 400}, CUBIC.overlap(-300, 400));
    }

    @Test
    void aRangeThatRunsDownwardIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new YRange(10, 9));
    }
}
