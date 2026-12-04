package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class BuildTargetTest {

    @Test
    void aCellNoBuildTouchedIsDontCareNotAir() {
        BuildTarget target = new BuildTarget(0);
        target.put(0, 64, 0, "minecraft:air");

        assertEquals("minecraft:air", target.get(0, 64, 0), "a cleared cell is wanted air");
        assertNull(target.get(1, 64, 0), "an untouched cell is not claimed");
        assertEquals(1, target.cells());
    }

    @Test
    void roundTripsThroughItsCodecAtNegativeCoordinatesWithProtectedCells() throws IOException {
        BuildTarget target = new BuildTarget(-1);
        for (int x = -20; x < 20; x++) {
            for (int y = 0; y < 3; y++) {
                target.put(x, 60 + y, -300, y == 0 ? "minecraft:stone" : "minecraft:air");
            }
        }
        target.put(-5, 61, -300, "minecraft:oak_door[facing=north,half=lower]", true);

        BuildTarget back = BuildTarget.fromBytes(target.toBytes());

        assertEquals(-1, back.dimension());
        assertEquals(target.cells(), back.cells());
        assertEquals("minecraft:stone", back.get(-20, 60, -300));
        assertEquals("minecraft:oak_door[facing=north,half=lower]", back.get(-5, 61, -300));
        assertTrue(back.isProtected(-5, 61, -300));
        assertFalse(back.isProtected(-4, 61, -300));
        assertArrayEquals(new int[] {-20, 60, -300, 19, 62, -300}, back.bounds());
    }

    @Test
    void aCompressedTargetIsSmall() {
        // A 64 x 32 x 64 shell is 131,072 cells; runs of one state compress to almost nothing.
        BuildTarget target = new BuildTarget(0);
        for (int x = 0; x < 64; x++) {
            for (int y = 0; y < 32; y++) {
                for (int z = 0; z < 64; z++) {
                    boolean wall = x == 0 || x == 63 || z == 0 || z == 63 || y == 0;
                    target.put(x, y, z, wall ? "csm:brick" : "minecraft:air");
                }
            }
        }
        assertTrue(target.toBytes().length < 4_000, "got " + target.toBytes().length + " bytes");
    }

    @Test
    void aLaterLayerOverwritesItsCellsButNeverAProtectedOne() {
        BuildTarget structure = new BuildTarget(0);
        structure.put(0, 0, 0, "minecraft:air");
        structure.put(1, 0, 0, "minecraft:air");
        structure.put(2, 0, 0, "minecraft:stone", true);
        BuildTarget fitout = new BuildTarget(0);
        fitout.put(1, 0, 0, "csm:desk");
        fitout.put(2, 0, 0, "csm:desk");
        fitout.put(3, 0, 0, "csm:chair");

        structure.merge(fitout);

        assertEquals("minecraft:air", structure.get(0, 0, 0), "untouched by the later layer");
        assertEquals("csm:desk", structure.get(1, 0, 0), "the later layer wins");
        assertEquals("minecraft:stone", structure.get(2, 0, 0), "a hand edit is kept");
        assertEquals("csm:chair", structure.get(3, 0, 0), "and it adds its own cells");
    }

    @Test
    void refusesSomethingThatIsNotATarget() {
        assertThrows(IOException.class, () -> BuildTarget.fromBytes(new byte[] {31, -117, 8, 0}));
    }

    // ------------------------------------------------------------------
    // Tile-entity data (#238)
    // ------------------------------------------------------------------

    private static final byte[] VOXELS_A = {10, 0, 0, 7, 0, 1, 'X', 0, 0, 0, 2, 1, 2, 0};
    private static final byte[] VOXELS_B = {10, 0, 0, 7, 0, 1, 'X', 0, 0, 0, 2, 3, 4, 0};

    /** The format version a target's bytes carry, read through the gzip. */
    private static int versionOf(byte[] bytes) throws IOException {
        java.io.DataInputStream data = new java.io.DataInputStream(
            new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(bytes)));
        data.readInt();
        return data.readInt();
    }

    @Test
    void aTargetWithNoTileEntityDataIsWrittenInTheFormatOlderBuildsRead() throws IOException {
        BuildTarget target = new BuildTarget(0);
        target.put(0, 64, 0, "minecraft:stone");
        assertEquals(1, versionOf(target.toBytes()), "an MCMCP from before #238 must still read it");
        BuildTarget back = BuildTarget.fromBytes(target.toBytes());
        assertFalse(back.hasNbt());
        assertNull(back.nbt(0, 64, 0));
    }

    @Test
    void tileEntityDataRoundTripsAtNegativeCoordinatesAndIsStoredOncePerDistinctTag() throws IOException {
        BuildTarget target = new BuildTarget(0);
        target.put(-1392, 175, 4266, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        target.put(-1391, 0, -4266, "chiselsandbits:chiseled_rock", true, VOXELS_A);
        target.put(29_999_999, 255, -29_999_999, "chiselsandbits:chiseled_rock", false, VOXELS_B);
        target.put(5, 64, 5, "minecraft:stone");
        byte[] bytes = target.toBytes();
        assertEquals(2, versionOf(bytes));

        BuildTarget back = BuildTarget.fromBytes(bytes);

        assertEquals(3, back.nbtCells());
        assertArrayEquals(VOXELS_A, back.nbt(-1392, 175, 4266));
        assertArrayEquals(VOXELS_A, back.nbt(-1391, 0, -4266));
        assertTrue(back.isProtected(-1391, 0, -4266), "the protected flag survives beside the data");
        assertArrayEquals(VOXELS_B, back.nbt(29_999_999, 255, -29_999_999));
        assertNull(back.nbt(5, 64, 5));
        assertEquals(target.cells(), back.cells());
    }

    @Test
    void aCellPutAgainWithoutDataLosesTheDataItWasToHave() {
        BuildTarget target = new BuildTarget(0);
        target.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        target.put(0, 64, 0, "minecraft:stone");
        assertNull(target.nbt(0, 64, 0), "what is wanted there now is a plain block");
        assertFalse(target.hasNbt());
    }

    @Test
    void aLaterLayersCellWinsWithItsDataOrWithout() {
        BuildTarget earlier = new BuildTarget(0);
        earlier.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        earlier.put(1, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        earlier.put(2, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        BuildTarget later = new BuildTarget(0);
        later.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_B);
        later.put(1, 64, 0, "minecraft:stone");

        earlier.merge(later);

        assertArrayEquals(VOXELS_B, earlier.nbt(0, 64, 0), "re-lettered: the later data");
        assertNull(earlier.nbt(1, 64, 0), "replaced by a plain block: no data");
        assertArrayEquals(VOXELS_A, earlier.nbt(2, 64, 0), "a cell the later layer leaves keeps its data");
    }

    @Test
    void aProtectedCellKeepsItsDataWhateverALaterLayerWants() {
        BuildTarget kept = new BuildTarget(0);
        kept.put(0, 64, 0, "chiselsandbits:chiseled_rock", true, VOXELS_A);
        BuildTarget later = new BuildTarget(0);
        later.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_B);

        kept.merge(later);

        assertArrayEquals(VOXELS_A, kept.nbt(0, 64, 0));
    }

    @Test
    void aSavedTargetsDataSurvivesASaveMergeAndAUnionOfLayers() throws IOException {
        java.io.File folder = java.nio.file.Files.createTempDirectory("mcmcp-targetnbt").toFile();
        try {
            TargetStore store = new TargetStore(folder);
            BuildTarget first = new BuildTarget(0);
            first.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_A);
            first.put(1, 64, 0, "minecraft:stone");
            store.save("shop/band", first, false, 1L);
            BuildTarget second = new BuildTarget(0);
            second.put(1, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_B);
            store.save("shop/band", second, false, 2L);
            BuildTarget fit = new BuildTarget(0);
            fit.put(0, 64, 0, "chiselsandbits:chiseled_rock", false, VOXELS_B);
            store.save("shop/relettered", fit, false, 3L);

            BuildTarget band = store.load("shop/band");
            assertArrayEquals(VOXELS_A, band.nbt(0, 64, 0), "the save merge kept the first save's data");
            assertArrayEquals(VOXELS_B, band.nbt(1, 64, 0));
            BuildTarget union = store.union("shop/*");
            assertArrayEquals(VOXELS_B, union.nbt(0, 64, 0), "the later layer's data wins in a union");
            assertEquals(2, union.nbtCells());
        }
        finally {
            for (java.io.File file : java.nio.file.Files.walk(folder.toPath()).sorted(java.util.Comparator.reverseOrder())
                .map(java.nio.file.Path::toFile).toArray(java.io.File[]::new)) {
                file.delete();
            }
        }
    }
}
