package com.micatechnologies.minecraft.mcmcp.anvil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The rules a region import, export and regeneration follow that need no world. */
class RegionImportRulesTest {

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    @Test
    void aChunkWithOneColumnPastTheMaskIsLeftOutSoNeighboursAreNeverTouched() {
        // maxX -6657: chunk -417 covers -6672..-6657 and is in; chunk -416 covers -6656..-6641 and is out.
        ChunkSelection mask = ChunkSelection.of(null, new Integer[] {null, -6657, null, null});
        assertTrue(mask.selects(-417, 0));
        assertFalse(mask.selects(-416, 0));
        assertTrue(mask.masked());
        ChunkSelection offByOne = ChunkSelection.of(null, new Integer[] {null, -6658, null, null});
        assertFalse(offByOne.selects(-417, 0), "a chunk reaching one column past the line is out");
    }

    @Test
    void aChunkBoxSelectsItsChunksWhicheverWayItsCornersAreGiven() {
        ChunkSelection box = ChunkSelection.of(new int[] {5, 2, -1, -3}, null);
        assertTrue(box.selects(-1, -3));
        assertTrue(box.selects(5, 2));
        assertFalse(box.selects(6, 0));
        assertFalse(box.masked());
        assertThrows(IllegalArgumentException.class,
            () -> ChunkSelection.of(null, new Integer[] {10, 5, null, null}), "an empty mask is refused");
    }

    @Test
    void aBoxOfChunksIsSplitIntoTheRegionFilesItTouchesInRowsOfZ() {
        List<int[]> regions = ChunkSelection.regions(-33, -1, 31, 0, 100);
        assertEquals(6, regions.size());
        assertEquals(-2, regions.get(0)[0]);
        assertEquals(-1, regions.get(0)[1]);
        assertThrows(IllegalArgumentException.class, () -> ChunkSelection.regions(0, 0, 32 * 20, 32 * 20, 100));
        assertEquals(4L, ChunkSelection.count(0, 0, 1, 1));
    }

    // ------------------------------------------------------------------
    // Natural blocks
    // ------------------------------------------------------------------

    @Test
    void vanillaTerrainIsNaturalAndABuildIsNotUnlessTheCallerSaysSo() {
        NaturalBlocks natural = NaturalBlocks.of(Arrays.asList("chisel:*", "biomesoplenty:*_ore", "csm:stone"));
        assertTrue(natural.isNatural("minecraft:stone"));
        assertTrue(natural.isNatural("minecraft:water"));
        assertFalse(natural.isNatural("minecraft:planks"));
        assertFalse(natural.isNatural("minecraft:cobblestone"), "cobblestone is placed, not generated");
        assertTrue(natural.isNatural("chisel:marble"));
        assertTrue(natural.isNatural("biomesoplenty:amber_ore"));
        assertFalse(natural.isNatural("biomesoplenty:amber_block"));
        assertTrue(natural.isNatural("CSM:Stone"));
        assertThrows(IllegalArgumentException.class, () -> NaturalBlocks.of(Collections.singletonList("stone")));
        assertThrows(IllegalArgumentException.class, () -> NaturalBlocks.of(Collections.singletonList("a:b c")));
    }

    // ------------------------------------------------------------------
    // Digests
    // ------------------------------------------------------------------

    private static int[] section(int fill) {
        int[] states = new int[AnvilSection.CELLS];
        Arrays.fill(states, fill);
        return states;
    }

    @Test
    void anAbsentSectionAndASectionOfAirHashAlike() {
        ChunkDigest.Result absent = new ChunkDigest().section(section(16)).finish();
        ChunkDigest.Result air = new ChunkDigest().section(section(16)).section(section(0)).finish();
        assertEquals(absent.full, air.full);
        assertNotEquals(absent.full, new ChunkDigest().section(section(32)).finish().full);
    }

    @Test
    void biomesCountInTheFullHashOnlyAndAnUnsetColumnIsOneValue() {
        int[] plains = new int[256];
        Arrays.fill(plains, 1);
        int[] desert = plains.clone();
        desert[7] = 2;
        ChunkDigest.Result a = new ChunkDigest().section(section(16)).biomes(plains).finish();
        ChunkDigest.Result b = new ChunkDigest().section(section(16)).biomes(desert).finish();
        assertNotEquals(a.full, b.full);
        assertEquals(a.blocks, b.blocks);
        int[] unsetByte = plains.clone();
        unsetByte[0] = -1;
        int[] unsetInt = plains.clone();
        unsetInt[0] = -7;
        assertEquals(new ChunkDigest().biomes(unsetByte).finish().full, new ChunkDigest().biomes(unsetInt).finish().full);
    }

    @Test
    void tileEntitiesHashByPlaceAndIdInAnyOrderAndOldStyleIdsMatchTheirNamespacedForm() {
        String one = new ChunkDigest().tileEntity(1, 2, 3, "minecraft:chest").tileEntity(4, 5, 6, "csm:sign").finish().full;
        String two = new ChunkDigest().tileEntity(4, 5, 6, "csm:sign").tileEntity(1, 2, 3, "Chest").finish().full;
        assertEquals(one, two);
        assertNotEquals(one, new ChunkDigest().tileEntity(1, 2, 3, "minecraft:chest").finish().full);
    }

    @Test
    void aDecodedSectionExpandsThroughItsMappedPalette() {
        byte[] blocks = new byte[4096];
        blocks[5] = 1;
        AnvilSection decoded = AnvilSection.decode(blocks, new byte[2048], null, null);
        int[] expanded = ChunkDigest.expand(decoded, new int[] {0, 999});
        assertEquals(999, expanded[5]);
        assertEquals(0, expanded[6]);
    }

    @Test
    void aChunkIsNewWithoutAWorldCopyAndUnchangedOnlyWhenItsDigestMatches() {
        assertEquals(ImportTally.Kind.NEW, ImportTally.classify(false, null, "a"));
        assertEquals(ImportTally.Kind.UNCHANGED, ImportTally.classify(true, "a", "a"));
        assertEquals(ImportTally.Kind.CHANGED, ImportTally.classify(true, "b", "a"));
        assertEquals(ImportTally.Kind.CHANGED, ImportTally.classify(true, null, "a"));
    }

    // ------------------------------------------------------------------
    // Manifests and summaries
    // ------------------------------------------------------------------

    @Test
    void aManifestSurvivesARoundTripWithItsCreatedChunksAndExtraFields() {
        RegionManifest manifest = new RegionManifest();
        manifest.dimension = -1;
        manifest.chunks.put(RegionManifest.key(-3, 4), new RegionManifest.Entry("abc", 12L, 34L));
        manifest.chunks.put(RegionManifest.key(5, 6), new RegionManifest.Entry(null, 0L, 0L));
        manifest.created.add(RegionManifest.key(5, 6));
        manifest.meta.addProperty("id", "r1");
        RegionManifest back = RegionManifest.parse(Json.parse(Json.write(manifest.toJson())).getAsJsonObject());
        assertEquals(-1, back.dimension);
        assertEquals("abc", back.chunks.get("-3,4").digest);
        assertEquals(34L, back.chunks.get("-3,4").lastUpdate);
        assertTrue(back.created.contains("5,6"));
        assertEquals("r1", back.meta.get("id").getAsString());
        assertEquals(-48, back.blockBounds()[0]);
        assertEquals(6 * 16 + 15, back.blockBounds()[3]);
        assertNull(RegionManifest.parseKey("x,1"));
        assertThrows(IllegalArgumentException.class, () -> RegionManifest.parse(new JsonObject()));
    }

    @Test
    void anApplySummaryNamesEveryCountTheCallerRetriesOnAndCapsItsLists() {
        ImportTally tally = new ImportTally();
        tally.selected = 3;
        tally.replaced = 1;
        tally.pending = 200;
        for (int i = 0; i < 200; i++) {
            ImportTally.list(tally.pendingChunks, i, 0, "near", Collections.singletonList("Builder"));
        }
        JsonObject json = tally.apply(new int[] {-14, -21}, 0, null, true, 5L);
        assertEquals(200, json.getAsJsonObject("chunks").get("pending").getAsInt());
        assertEquals(ImportTally.MAX_LISTED, json.getAsJsonArray("pendingChunks").size());
        assertEquals("Builder", json.getAsJsonArray("pendingChunks").get(0).getAsJsonObject()
            .getAsJsonArray("near").get(0).getAsString());
        assertEquals(0, json.getAsJsonObject("verify").get("mismatched").getAsInt());
        assertEquals(-14, json.getAsJsonArray("region").get(0).getAsInt());
    }

    // ------------------------------------------------------------------
    // Uploads
    // ------------------------------------------------------------------

    @Test
    void anUploadNameIsPlainAndNeverADeviceNameOrAWayOutOfTheInbox() {
        assertNull(UploadPieces.nameRefusal("name", "r.-14.-21.mca"));
        assertNull(UploadPieces.nameRefusal("group", "west-land_2"));
        for (String bad : new String[] {"..", ".", "a/b", "a\\b", "", "nul", "CON", "aux.mca", "com1.txt", "x.",
            ".hidden", "a b", "\u00e9"}) {
            assertNotNull(UploadPieces.nameRefusal("name", bad), bad);
        }
        assertNotNull(UploadPieces.nameRefusal("name", null));
        assertTrue(UploadPieces.isSha256("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
        assertFalse(UploadPieces.isSha256("xyz"));
    }

    @Test
    void piecesArriveInOrderAndOffsetZeroStartsTheFileAgain() {
        long max = 64L << 20;
        assertNull(UploadPieces.pieceRefusal(0, 0, 10, 4, max));
        assertNull(UploadPieces.pieceRefusal(4, 4, 10, 6, max));
        assertNull(UploadPieces.pieceRefusal(0, 8, 10, 4, max), "offset 0 restarts");
        assertNotNull(UploadPieces.pieceRefusal(6, 4, 10, 4, max), "a gap");
        assertNotNull(UploadPieces.pieceRefusal(4, 4, 10, 7, max), "past the total");
        assertNotNull(UploadPieces.pieceRefusal(0, 0, max + 1, 1, max), "over the cap");
        assertNotNull(UploadPieces.pieceRefusal(0, 0, 10, UploadPieces.MAX_PIECE_BYTES + 1L, max));
        assertEquals("local", UploadPieces.owner(null));
        assertEquals("player-d04d5aaa-c6c9", UploadPieces.owner("D04D5AAA-C6C9/../"));
    }
}
