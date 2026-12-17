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
    void aTargetIsWrittenInTheWideFormatWhetherOrNotItHasTileEntityData() throws IOException {
        // Version 3 (#253) keeps every position as three ints; versions 1 and 2 are read, not written.
        BuildTarget target = new BuildTarget(0);
        target.put(0, 64, 0, "minecraft:stone");
        assertEquals(3, versionOf(target.toBytes()));
        BuildTarget back = BuildTarget.fromBytes(target.toBytes());
        assertFalse(back.hasNbt());
        assertNull(back.nbt(0, 64, 0));
        assertEquals("minecraft:stone", back.get(0, 64, 0));
    }

    @Test
    void aTargetRoundTripsAtAnyYAndAtTheFarthestXAndZ() throws IOException {
        BuildTarget target = new BuildTarget(0);
        target.put(29_999_984, 5_000, -29_999_984, "minecraft:stone");
        target.put(-29_999_984, -70_000, 29_999_984, "chiselsandbits:chiseled_rock", true, VOXELS_A);
        target.put(3, 1_000_000_000, 3, "chiselsandbits:chiseled_rock", false, VOXELS_B);
        target.put(3, -1_000_000_000, 3, "minecraft:glass");

        BuildTarget back = BuildTarget.fromBytes(target.toBytes());

        assertEquals(4, back.cells());
        assertEquals("minecraft:stone", back.get(29_999_984, 5_000, -29_999_984));
        assertEquals("chiselsandbits:chiseled_rock", back.get(-29_999_984, -70_000, 29_999_984));
        assertTrue(back.isProtected(-29_999_984, -70_000, 29_999_984));
        assertArrayEquals(VOXELS_A, back.nbt(-29_999_984, -70_000, 29_999_984));
        assertArrayEquals(VOXELS_B, back.nbt(3, 1_000_000_000, 3));
        assertEquals("minecraft:glass", back.get(3, -1_000_000_000, 3));
        assertArrayEquals(new int[] {-29_999_984, -1_000_000_000, -29_999_984, 29_999_984, 1_000_000_000, 29_999_984},
            back.bounds());
    }

    @Test
    void twoCellsFourThousandNinetySixApartInYKeepTheirOwnStateAndData() throws IOException {
        // One packed long per cell kept 12 bits of y, so these were one cell and one tag (#253).
        BuildTarget target = new BuildTarget(0);
        target.put(7, 100, 7, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        target.put(7, 100 + 4096, 7, "chiselsandbits:chiseled_rock", false, VOXELS_B);
        target.put(7, 100 - 4096, 7, "minecraft:stone");

        for (BuildTarget t : new BuildTarget[] {target, BuildTarget.fromBytes(target.toBytes())}) {
            assertEquals(3, t.cells());
            assertEquals(2, t.nbtCells());
            assertArrayEquals(VOXELS_A, t.nbt(7, 100, 7));
            assertArrayEquals(VOXELS_B, t.nbt(7, 100 + 4096, 7));
            assertNull(t.nbt(7, 100 - 4096, 7));
            assertEquals("minecraft:stone", t.get(7, 100 - 4096, 7));
        }
    }

    // ------------------------------------------------------------------
    // Targets saved by an MCMCP from before #253, in the packed layout
    // ------------------------------------------------------------------

    /** A position packed as versions 1 and 2 stored it: x and z 26 bits each, y 12, as BlockPos.toLong. */
    private static long legacyPack(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) y & 0xFFFL) << 26 | ((long) z & 0x3FFFFFFL);
    }

    private static void varInt(java.io.DataOutputStream out, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            out.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte(value);
    }

    /**
     * The bytes an MCMCP from before #253 wrote: version 1 without tile-entity data, 2 with. Each cell is
     * {x, y, z, palette index + 1 (with 1 << 30 for protected)}; each nbt cell {x, y, z, nbt index}.
     */
    private static byte[] legacyBytes(int version, int dimension, String[] palette, int[][] cells, byte[][] nbt,
                                      int[][] nbtCells) throws IOException {
        java.util.Map<Long, int[]> sections = new java.util.TreeMap<>();
        for (int[] cell : cells) {
            long key = legacyPack(cell[0] >> 4, cell[1] >> 4, cell[2] >> 4);
            int[] values = sections.computeIfAbsent(key, k -> new int[4096]);
            values[((cell[1] & 15) << 8) | ((cell[2] & 15) << 4) | (cell[0] & 15)] = cell[3];
        }
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(bytes);
        java.io.DataOutputStream data = new java.io.DataOutputStream(gzip);
        data.writeInt(0x4D435447);
        data.writeInt(version);
        data.writeInt(dimension);
        data.writeInt(palette.length);
        for (String state : palette) {
            data.writeUTF(state);
        }
        data.writeInt(sections.size());
        for (java.util.Map.Entry<Long, int[]> section : sections.entrySet()) {
            data.writeLong(section.getKey());
            int[] values = section.getValue();
            int i = 0;
            while (i < values.length) {
                int run = 1;
                while (i + run < values.length && values[i + run] == values[i]) {
                    run++;
                }
                varInt(data, values[i]);
                varInt(data, run);
                i += run;
            }
        }
        if (version == 2) {
            data.writeInt(nbt.length);
            for (byte[] tag : nbt) {
                data.writeInt(tag.length);
                data.write(tag);
            }
            data.writeInt(nbtCells.length);
            for (int[] cell : nbtCells) {
                data.writeLong(legacyPack(cell[0], cell[1], cell[2]));
                varInt(data, cell[3]);
            }
        }
        data.flush();
        gzip.finish();
        return bytes.toByteArray();
    }

    @Test
    void aTargetSavedInVersionOneStillReadsBackCellForCell() throws IOException {
        int protect = 1 << 30;
        byte[] bytes = legacyBytes(1, -1, new String[] {"minecraft:stone", "minecraft:air"},
            new int[][] {{-20, 60, -300, 1}, {19, 62, -300, 2}, {-5, 61, -300, 1 | protect},
                {29_999_999, 2_047, -29_999_999, 1}, {-29_999_999, -2_048, 29_999_999, 2}},
            new byte[0][], new int[0][]);

        BuildTarget back = BuildTarget.fromBytes(bytes);

        assertEquals(-1, back.dimension());
        assertEquals(5, back.cells());
        assertEquals("minecraft:stone", back.get(-20, 60, -300));
        assertEquals("minecraft:air", back.get(19, 62, -300));
        assertTrue(back.isProtected(-5, 61, -300));
        assertEquals("minecraft:stone", back.get(29_999_999, 2_047, -29_999_999));
        assertEquals("minecraft:air", back.get(-29_999_999, -2_048, 29_999_999));
        assertFalse(back.hasNbt());
        assertEquals(3, versionOf(back.toBytes()), "saved again, it is written in the wide format");
        assertEquals(5, BuildTarget.fromBytes(back.toBytes()).cells());
    }

    @Test
    void aTargetSavedInVersionTwoStillReadsBackWithItsTileEntityData() throws IOException {
        byte[] bytes = legacyBytes(2, 0, new String[] {"chiselsandbits:chiseled_rock", "minecraft:stone"},
            new int[][] {{-1392, 175, 4266, 1}, {-1391, 0, -4266, 1 | (1 << 30)},
                {29_999_999, -2_000, -29_999_999, 1}, {5, 64, 5, 2}},
            new byte[][] {VOXELS_A, VOXELS_B},
            new int[][] {{-1392, 175, 4266, 0}, {-1391, 0, -4266, 0}, {29_999_999, -2_000, -29_999_999, 1}});

        BuildTarget back = BuildTarget.fromBytes(bytes);

        assertEquals(4, back.cells());
        assertEquals(3, back.nbtCells());
        assertArrayEquals(VOXELS_A, back.nbt(-1392, 175, 4266));
        assertArrayEquals(VOXELS_A, back.nbt(-1391, 0, -4266));
        assertTrue(back.isProtected(-1391, 0, -4266));
        assertArrayEquals(VOXELS_B, back.nbt(29_999_999, -2_000, -29_999_999));
        assertNull(back.nbt(5, 64, 5));
        assertEquals("minecraft:stone", back.get(5, 64, 5));
        BuildTarget again = BuildTarget.fromBytes(back.toBytes());
        assertArrayEquals(VOXELS_B, again.nbt(29_999_999, -2_000, -29_999_999));
        assertEquals(3, again.nbtCells());
    }

    @Test
    void tileEntityDataRoundTripsAtNegativeCoordinatesAndIsStoredOncePerDistinctTag() throws IOException {
        BuildTarget target = new BuildTarget(0);
        target.put(-1392, 175, 4266, "chiselsandbits:chiseled_rock", false, VOXELS_A);
        target.put(-1391, 0, -4266, "chiselsandbits:chiseled_rock", true, VOXELS_A);
        target.put(29_999_999, 255, -29_999_999, "chiselsandbits:chiseled_rock", false, VOXELS_B);
        target.put(5, 64, 5, "minecraft:stone");
        byte[] bytes = target.toBytes();
        assertEquals(3, versionOf(bytes));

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
