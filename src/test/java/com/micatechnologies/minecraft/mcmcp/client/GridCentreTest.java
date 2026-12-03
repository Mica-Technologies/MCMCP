package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GridCentreTest {

    /**
     * Section origins on one axis as ViewFrustum.updateChunkPositions lays them out for a view at
     * {@code view}, render distance {@code r}: the same arithmetic as its getBaseCoordinate.
     */
    private static int[] span(int view, int r) {
        int count = r * 2 + 1;
        int k = count * 16;
        int base = view - 8;
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int l = 0; l < count; l++) {
            int i = l * 16;
            int j = i - base + k / 2;
            if (j < 0) {
                j -= k - 1;
            }
            int origin = i - j / k * k;
            min = Math.min(min, origin);
            max = Math.max(max, origin);
        }
        return new int[] {min, max};
    }

    @Test
    void aGridLaidOutForAViewIsCentredOnIt() {
        for (int r : new int[] {2, 8, 12, 16, 32}) {
            for (int view : new int[] {0, 7, -1, -2010, 2395, 29_999_000, -29_999_000}) {
                int[] s = span(view, r);
                assertTrue(GridCentre.centredOn(s[0], s[1], view), "r=" + r + " view=" + view);
            }
        }
    }

    @Test
    void aGridStillAtTheCameraIsNotCentredOnHome() {
        // The #235 trip: home at x -2010, the camera at -1957 then -1221.
        int[] atCamera = span(-1221, 12);
        assertFalse(GridCentre.centredOn(atCamera[0], atCamera[1], -2010));
        int[] nearCamera = span(-1957, 12);
        assertFalse(GridCentre.centredOn(nearCamera[0], nearCamera[1], -2010));
    }

    @Test
    void anEmptySpanIsNeverCentred() {
        assertFalse(GridCentre.centredOn(Integer.MAX_VALUE, Integer.MIN_VALUE, 0));
    }
}
