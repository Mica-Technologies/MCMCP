package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class NbtBiomesTest {

    /** A chunk as vanilla writes one: sections, the biomes in the middle, entities after. */
    static byte[] chunk(int x, int z, boolean intBiomes, int biome) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(3);
        out.writeUTF("DataVersion");
        out.writeInt(1343);
        out.writeByte(10);
        out.writeUTF("Level");
        out.writeByte(3);
        out.writeUTF("xPos");
        out.writeInt(x);
        out.writeByte(3);
        out.writeUTF("zPos");
        out.writeInt(z);
        out.writeByte(4);
        out.writeUTF("LastUpdate");
        out.writeLong(123456789L);
        // Sections: a list of compounds with byte arrays, which must be skipped.
        out.writeByte(9);
        out.writeUTF("Sections");
        out.writeByte(10);
        out.writeInt(2);
        for (int s = 0; s < 2; s++) {
            out.writeByte(1);
            out.writeUTF("Y");
            out.writeByte(s);
            out.writeByte(7);
            out.writeUTF("Blocks");
            out.writeInt(4096);
            out.write(new byte[4096]);
            out.writeByte(7);
            out.writeUTF("Data");
            out.writeInt(2048);
            out.write(new byte[2048]);
            out.writeByte(0);
        }
        if (intBiomes) {
            out.writeByte(11);
            out.writeUTF("Biomes");
            out.writeInt(256);
            for (int i = 0; i < 256; i++) {
                out.writeInt(i == 0 ? -1 : biome);
            }
        }
        else {
            out.writeByte(7);
            out.writeUTF("Biomes");
            out.writeInt(256);
            for (int i = 0; i < 256; i++) {
                out.writeByte(i == 0 ? 255 : biome);
            }
        }
        // Tile entities: an empty list, a string, a long array and a double nested in a compound.
        out.writeByte(9);
        out.writeUTF("TileEntities");
        out.writeByte(0);
        out.writeInt(0);
        out.writeByte(10);
        out.writeUTF("ForgeCaps");
        out.writeByte(8);
        out.writeUTF("id");
        out.writeUTF("mod:thing");
        out.writeByte(12);
        out.writeUTF("Longs");
        out.writeInt(3);
        out.writeLong(1L);
        out.writeLong(2L);
        out.writeLong(3L);
        out.writeByte(6);
        out.writeUTF("D");
        out.writeDouble(1.5D);
        out.writeByte(0);
        out.writeByte(0);
        out.writeByte(0);
        return bytes.toByteArray();
    }

    @Test
    void vanilla_byte_biomes_are_read_past_the_sections_with_unset_columns_as_minus_one() throws IOException {
        NbtBiomes.Found found = NbtBiomes.read(chunk(5, -7, false, 200));
        assertEquals(256, found.biomes.length);
        assertEquals(-1, found.biomes[0]);
        assertEquals(200, found.biomes[1]);
        assertTrue(found.hasPosition);
        assertEquals(5, found.x);
        assertEquals(-7, found.z);
    }

    @Test
    void an_id_extenders_int_biomes_are_read_as_they_are() throws IOException {
        NbtBiomes.Found found = NbtBiomes.read(chunk(0, 0, true, 5000));
        int[] expected = new int[256];
        Arrays.fill(expected, 5000);
        expected[0] = -1;
        assertArrayEquals(expected, found.biomes);
    }

    @Test
    void a_chunk_with_no_biomes_says_so_rather_than_inventing_them() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(10);
        out.writeUTF("");
        out.writeByte(10);
        out.writeUTF("Level");
        out.writeByte(0);
        out.writeByte(0);
        assertNull(NbtBiomes.read(bytes.toByteArray()).biomes);
    }

    @Test
    void truncated_or_malformed_bytes_are_an_error_not_a_biome() throws IOException {
        byte[] whole = chunk(1, 1, false, 3);
        assertThrows(IOException.class, () -> NbtBiomes.read(Arrays.copyOf(whole, whole.length / 2)));
        byte[] bad = whole.clone();
        bad[0] = 9;
        assertThrows(IOException.class, () -> NbtBiomes.read(bad));
    }
}
