package com.micatechnologies.minecraft.mcmcp.anvil;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

/** Reading region files that came from outside the world: the file, a section, and the id tables. */
class AnvilFormatTest {

    // ------------------------------------------------------------------
    // The file
    // ------------------------------------------------------------------

    /** A region file holding {@code payload} zlib-packed as the chunk at local 3, 2, in sector 2. */
    private static File region(byte[] payload, int claimedLength, int sectors) throws IOException {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(packed)) {
            out.write(payload);
        }
        byte[] body = packed.toByteArray();
        ByteBuffer file = ByteBuffer.allocate(8192 + 4096 * Math.max(1, sectors));
        file.putInt((3 + 2 * 32) * 4, 2 << 8 | sectors);
        file.putInt(4096 + (3 + 2 * 32) * 4, 1_700_000_000);
        file.position(8192);
        file.putInt(claimedLength < 0 ? body.length + 1 : claimedLength);
        file.put((byte) 2);
        file.put(body);
        File path = File.createTempFile("mcmcp-region", ".mca");
        path.deleteOnExit();
        Files.write(path.toPath(), file.array());
        return path;
    }

    @Test
    void aChunkIsReadBackAsTheBytesThatWerePackedAndAnEmptySlotIsNull() throws IOException {
        byte[] payload = new byte[9000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 7);
        }
        try (AnvilRegionFile file = new AnvilRegionFile(region(payload, -1, 3))) {
            assertTrue(file.has(3, 2));
            assertFalse(file.has(0, 0));
            assertEquals(1, file.count());
            assertEquals(1_700_000_000, file.timestamp(3, 2));
            assertArrayEquals(payload, file.read(3, 2));
            assertNull(file.read(0, 0));
        }
    }

    @Test
    void aChunkWhoseLengthOrSectorsReachPastTheFileIsRefusedNotRead() throws IOException {
        try (AnvilRegionFile file = new AnvilRegionFile(region(new byte[100], 1 << 30, 1))) {
            assertThrows(IOException.class, () -> file.read(3, 2));
        }
        // 200 sectors claimed in a file that has one.
        File path = region(new byte[100], -1, 1);
        byte[] bytes = Files.readAllBytes(path.toPath());
        ByteBuffer.wrap(bytes).putInt((3 + 2 * 32) * 4, 2 << 8 | 200);
        Files.write(path.toPath(), bytes);
        try (AnvilRegionFile file = new AnvilRegionFile(path)) {
            assertThrows(IOException.class, () -> file.read(3, 2));
        }
    }

    @Test
    void aChunkForgeCountedAs255SectorsIsReadByItsOwnLengthAndStillCappedByTheFile() throws IOException {
        byte[] payload = new byte[5000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 13);
        }
        try (AnvilRegionFile file = new AnvilRegionFile(region(payload, -1, AnvilRegionFile.MAX_COUNTED_SECTORS))) {
            assertArrayEquals(payload, file.read(3, 2));
        }
        try (AnvilRegionFile file = new AnvilRegionFile(region(payload, 300 * 4096,
            AnvilRegionFile.MAX_COUNTED_SECTORS))) {
            assertThrows(IOException.class, () -> file.read(3, 2), "a length past the end of the file");
        }
    }

    @Test
    void aFileTooShortToHoldAHeaderIsNotARegionFile() throws IOException {
        File path = File.createTempFile("mcmcp-region", ".mca");
        path.deleteOnExit();
        Files.write(path.toPath(), new byte[100]);
        assertThrows(IOException.class, () -> new AnvilRegionFile(path));
    }

    @Test
    void aRegionsPlaceComesFromItsNameAndNothingElseIsARegionFile() {
        assertArrayEquals(new int[] {-14, -21}, AnvilRegionFile.coordinates("r.-14.-21.mca"));
        assertNull(AnvilRegionFile.coordinates("r.1.2.mcr"));
        assertNull(AnvilRegionFile.coordinates("../r.1.2.mca"));
        assertNull(AnvilRegionFile.coordinates("level.dat"));
    }

    // ------------------------------------------------------------------
    // A section
    // ------------------------------------------------------------------

    private static void setNibble(byte[] nibbles, int cell, int value) {
        int at = cell >> 1;
        nibbles[at] = (byte) ((cell & 1) == 0 ? nibbles[at] & 0xF0 | value : nibbles[at] & 0x0F | value << 4);
    }

    @Test
    void aVanillaSectionJoinsBlocksAddAndDataIntoOneStateACell() {
        byte[] blocks = new byte[4096];
        byte[] data = new byte[2048];
        byte[] add = new byte[2048];
        int stone = AnvilSection.index(0, 0, 0);
        int high = AnvilSection.index(5, 9, 3);
        blocks[stone] = 1;
        setNibble(data, stone, 3);
        // Id 0x9AB = 2475 with meta 7: its top four bits are in Add.
        blocks[high] = (byte) 0xAB;
        setNibble(add, high, 9);
        setNibble(data, high, 7);
        AnvilSection section = AnvilSection.decode(blocks, data, add, null);
        assertEquals(AnvilSection.state(1, 3), section.states[section.cells[stone]]);
        assertEquals(AnvilSection.state(2475, 7), section.states[section.cells[high]]);
        assertEquals(0, section.states[section.cells[AnvilSection.index(15, 15, 15)]]);
        assertEquals(3, section.states.length);
        int[] counts = section.counts();
        assertEquals(4094, counts[section.cells[AnvilSection.index(1, 0, 0)]]);
    }

    @Test
    void anExtendedSectionReadsItsPaletteIndexFromBlocksAndTheDataNibble() {
        // Index 0x123 = 291: high byte 0x12 in Blocks, low nibble 3 in Data.
        int[] palette = new int[300];
        palette[291] = AnvilSection.state(4337, 5);
        palette[1] = AnvilSection.state(3, 0);
        byte[] blocks = new byte[4096];
        byte[] data = new byte[2048];
        int cell = AnvilSection.index(2, 4, 6);
        blocks[cell] = 0x12;
        setNibble(data, cell, 3);
        setNibble(data, cell + 1, 1);
        AnvilSection section = AnvilSection.decode(blocks, data, null, palette);
        assertEquals(4337, AnvilSection.blockId(section.states[section.cells[cell]]));
        assertEquals(5, AnvilSection.meta(section.states[section.cells[cell]]));
        assertEquals(AnvilSection.state(3, 0), section.states[section.cells[cell + 1]]);
    }

    @Test
    void aSectionWithArraysOfTheWrongLengthOrACellPastItsPaletteIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> AnvilSection.decode(new byte[100], new byte[2048], null, null));
        assertThrows(IllegalArgumentException.class, () -> AnvilSection.decode(new byte[4096], new byte[7], null, null));
        assertThrows(IllegalArgumentException.class,
            () -> AnvilSection.decode(new byte[4096], new byte[2048], new byte[3], null));
        byte[] blocks = new byte[4096];
        blocks[0] = 1;
        assertThrows(IllegalArgumentException.class,
            () -> AnvilSection.decode(blocks, new byte[2048], null, new int[] {0, 16}));
        assertThrows(IllegalArgumentException.class,
            () -> AnvilSection.decode(new byte[4096], new byte[2048], null, new int[0]));
    }

    // ------------------------------------------------------------------
    // Id tables
    // ------------------------------------------------------------------

    private static JsonObject json(String text) {
        return Json.parse(text).getAsJsonObject();
    }

    @Test
    void aRegistryTableIsReadWithSectionsOrAsAFlatListOfBlocks() {
        IdTable sectioned = IdTable.parse(json("{\"blocks\":{\"minecraft:stone\":1},\"biomes\":{\"minecraft:plains\":1}}"));
        assertEquals(1, (int) sectioned.blocks().get("minecraft:stone"));
        assertEquals(1, (int) sectioned.biomes().get("minecraft:plains"));
        IdTable flat = IdTable.parse(json("{\"minecraft:stone\":1,\"csm:airportlight\":4337}"));
        assertEquals(4337, (int) flat.blocks().get("csm:airportlight"));
        assertTrue(flat.biomes().isEmpty());
    }

    @Test
    void aTableWithTwoNamesForOneIdOrAnIdThatIsNotAWholeNumberIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> IdTable.parse(json("{\"a:b\":1,\"c:d\":1}")));
        assertThrows(IllegalArgumentException.class, () -> IdTable.parse(json("{\"a:b\":1.5}")));
        assertThrows(IllegalArgumentException.class, () -> IdTable.parse(json("{\"a:b\":-1}")));
        assertThrows(IllegalArgumentException.class, () -> IdTable.parse(json("{\"a:b\":\"one\"}")));
        assertThrows(IllegalArgumentException.class, () -> IdTable.parse(json("{\"blocks\":{}}")));
    }

    @Test
    void idsAreMappedByNameAndANameTheServerLacksMattersOnlyOnceACellUsesIt() {
        Map<String, Integer> source = new HashMap<>();
        source.put("minecraft:stone", 1);
        source.put("csm:airportlight", 4337);
        source.put("gone:block", 900);
        Map<String, Integer> server = new HashMap<>();
        server.put("minecraft:stone", 1);
        server.put("csm:airportlight", 5120);
        IdRemap remap = new IdRemap("block", source, name -> server.getOrDefault(name, -1));
        assertEquals(1, remap.changed());
        assertEquals(1, remap.map(1));
        assertEquals(5120, remap.map(4337));
        assertTrue(remap.complete(), "a name the server lacks is no trouble while nothing uses it");
        assertEquals(IdRemap.UNMAPPED, remap.map(900));
        assertEquals(IdRemap.UNMAPPED, remap.map(77));
        assertEquals(IdRemap.UNMAPPED, remap.map(1 << 20));
        assertFalse(remap.complete());
        assertEquals(3, remap.missingCount());
        assertEquals("id 77 (not in the registry table)", remap.missing(10).get(0));
        assertEquals("gone:block (id 900)", remap.missing(10).get(1));
        assertEquals(1, remap.missing(1).size());
    }

    @Test
    void withNoTableEveryIdIsTakenAsItIs() {
        IdRemap remap = new IdRemap("biome", new HashMap<String, Integer>(), name -> -1);
        assertTrue(remap.isIdentity());
        assertEquals(42, remap.map(42));
        assertTrue(remap.complete());
    }
}
