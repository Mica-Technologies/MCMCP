package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CellKeyTest {

    @Test
    void twoCellsFourThousandNinetySixApartInYAreTwoKeysWhereBlockPosToLongMadeThemOne() {
        // The maps a write keeps (two-part halves, tile-entity data, cells someone else changed) are
        // keyed this way since #253; BlockPos.toLong kept 12 bits of y.
        Map<CellKey, String> map = new HashMap<>();
        map.put(CellKey.of(5, 100, 5), "lower");
        map.put(CellKey.of(5, 100 + 4096, 5), "upper");
        map.put(CellKey.of(5, 100 - 4096, 5), "deeper");
        assertEquals(3, map.size());
        assertEquals("lower", map.get(CellKey.of(5, 100, 5)));
        assertEquals("upper", map.get(new CellKey(5, 100 + 4096, 5)));
        assertEquals("deeper", map.get(CellKey.of(5, 100 - 4096, 5)));
    }

    @Test
    void everyIntOfACellIsPartOfItsKeyAtTheFarthestXZAndAnyY() {
        Set<CellKey> keys = new HashSet<>();
        int[] ys = {Integer.MIN_VALUE, -1_000_000_000, -70_000, -1, 0, 255, 5_000, 1_000_000_000, Integer.MAX_VALUE};
        int[] xzs = {-29_999_984, -1, 0, 29_999_984};
        for (int y : ys) {
            for (int x : xzs) {
                for (int z : xzs) {
                    assertTrue(keys.add(CellKey.of(x, y, z)), x + "," + y + "," + z);
                }
            }
        }
        assertEquals(ys.length * xzs.length * xzs.length, keys.size());
        assertNotEquals(CellKey.of(1, 2, 3), CellKey.of(3, 2, 1));
    }

    @Test
    void keysSortBottomUpThenByXThenZAsAWriteTakesThem() {
        List<CellKey> keys = new ArrayList<>();
        keys.add(CellKey.of(0, 5_000, 0));
        keys.add(CellKey.of(9, -70_000, 0));
        keys.add(CellKey.of(-9, -70_000, 4));
        keys.add(CellKey.of(-9, -70_000, 1));
        Collections.sort(keys);
        assertEquals(CellKey.of(-9, -70_000, 1), keys.get(0));
        assertEquals(CellKey.of(-9, -70_000, 4), keys.get(1));
        assertEquals(CellKey.of(9, -70_000, 0), keys.get(2));
        assertEquals(CellKey.of(0, 5_000, 0), keys.get(3));
    }

    @Test
    void aSectionKeyKeepsItsYPastTheTwelveBitsAPackedKeyGaveIt() {
        // A section y of 4,096 or more (cell y 65,536 and up) wrapped in the old packed section key.
        assertNotEquals(SectionKey.ofCell(0, 100, 0), SectionKey.ofCell(0, 100 + 65_536, 0));
        assertEquals(new SectionKey(1_874_999, -62_500_000, -1_874_999), SectionKey.ofCell(29_999_984, -1_000_000_000, -29_999_984));
        assertEquals(1_874_999, SectionKey.ofCell(29_999_984, 0, 0).chunkX());
    }
}
