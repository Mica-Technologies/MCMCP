package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Buried air and liquid found as bodies under the ground (#230). */
class VoidFinderTest {

    private static final int SX = 6;
    private static final int SY = 10;
    private static final int SZ = 6;

    /** Natural ground from y 0 to y 6, air above; leaves at y 7..8 over one column. */
    private static byte[] hill() {
        byte[] grid = new byte[SX * SY * SZ];
        for (int y = 0; y < SY; y++) {
            for (int z = 0; z < SZ; z++) {
                for (int x = 0; x < SX; x++) {
                    grid[VoidFinder.index(x, y, z, SX, SZ)] = y <= 6 ? VoidFinder.NATURAL : VoidFinder.AIR;
                }
            }
        }
        return grid;
    }

    private static void set(byte[] grid, int x, int y, int z, byte kind) {
        grid[VoidFinder.index(x, y, z, SX, SZ)] = kind;
    }

    @Test
    void aSealedPocketUnderTheGroundIsOneBodyWithItsCover() {
        byte[] grid = hill();
        // A 2 x 1 x 2 pocket at y 3, three blocks under the top (y 6), and a pond cell beside it.
        set(grid, 2, 3, 2, VoidFinder.AIR);
        set(grid, 3, 3, 2, VoidFinder.AIR);
        set(grid, 2, 3, 3, VoidFinder.AIR);
        set(grid, 3, 3, 3, VoidFinder.LIQUID);
        // A one-cell pocket elsewhere, too small to list with minCells 2.
        set(grid, 0 + 1, 1, 4, VoidFinder.AIR);
        VoidFinder.Result result = VoidFinder.find(grid, SX, SY, SZ, 3, 2, 10, true);

        assertEquals(2, result.bodiesFound);
        assertEquals(5, result.buriedCells);
        assertEquals(1, result.bodies.size(), "the one-cell pocket is counted, not listed");
        VoidFinder.Body body = result.bodies.get(0);
        assertEquals(4, body.cells);
        assertEquals(1, body.liquidCells);
        assertEquals(3, body.thinnestCover, "y 6 is the top; the pocket's top is y 3");
        assertFalse(body.touchesOpenAir);
        assertFalse(body.touchesBoxEdge);
        assertEquals(2, body.minX);
        assertEquals(3, body.maxZ);
    }

    @Test
    void aShaftToTheSurfaceTouchesOpenAirAndACanopyIsNotGround() {
        byte[] grid = hill();
        // A cave at y 2 under (4, 4), and a shaft from it up through the top.
        for (int y = 2; y <= 6; y++) {
            set(grid, 4, y, 4, VoidFinder.AIR);
        }
        // Leaves over column (1, 1): looked through, so that column's ground is still y 6.
        set(grid, 1, 7, 1, VoidFinder.SEE);
        set(grid, 1, 8, 1, VoidFinder.SEE);
        VoidFinder.Result result = VoidFinder.find(grid, SX, SY, SZ, 3, 1, 10, false);

        assertEquals(6, result.groundTops[1 + SX * 1]);
        // The shaft's column has its ground at y 1 now (y 0..1 are solid, but 2 in a row is not 3): no
        // ground, so nothing there is buried, and no body.
        assertEquals(-1, result.groundTops[4 + SX * 4]);
        assertEquals(0, result.bodiesFound);
    }

    @Test
    void aCaveMouthBesideAColumnWithoutCoverTouchesOpenAir() {
        byte[] grid = hill();
        // A tunnel at y 2 from (1, 2) to (3, 2), under four blocks, opening into a pit dug at (4, 2) from
        // y 2 up: the pit's column has no ground (two solid blocks under it), so it is open air.
        for (int x = 1; x <= 3; x++) {
            set(grid, x, 2, 2, VoidFinder.AIR);
        }
        for (int y = 2; y <= 6; y++) {
            set(grid, 4, y, 2, VoidFinder.AIR);
        }
        VoidFinder.Result result = VoidFinder.find(grid, SX, SY, SZ, 3, 1, 10, true);
        assertEquals(1, result.bodies.size());
        assertTrue(result.bodies.get(0).touchesOpenAir);
        assertEquals(3, result.bodies.get(0).cells);
    }

    @Test
    void aBodyBesideABuildNamesItAndItsFillBoxesAreExactlyItsCells() {
        byte[] grid = hill();
        for (int x = 1; x <= 4; x++) {
            for (int z = 1; z <= 2; z++) {
                set(grid, x, 2, z, VoidFinder.AIR);
            }
        }
        set(grid, 0, 2, 1, VoidFinder.BUILT);
        VoidFinder.Result result = VoidFinder.find(grid, SX, SY, SZ, 3, 1, 10, true);
        VoidFinder.Body body = result.bodies.get(0);
        assertEquals(Arrays.asList(VoidFinder.index(0, 2, 1, SX, SZ)), body.builtNeighbours);

        boolean[] truncated = {false};
        List<int[]> boxes = VoidFinder.boxes(body, SX, SZ, 16, truncated);
        assertFalse(truncated[0]);
        assertEquals(1, boxes.size(), "a 4 x 1 x 2 room is one box");
        assertTrue(Arrays.equals(new int[] {1, 2, 1, 4, 2, 2}, boxes.get(0)), Arrays.toString(boxes.get(0)));
    }
}
