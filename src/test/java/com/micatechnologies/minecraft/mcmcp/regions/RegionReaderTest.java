package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RegionReaderTest {

    @TempDir
    File folder;

    /** Writes chunk (x, z) of region 0,0 at sector 2, as vanilla lays a region file out. */
    private File region(int x, int z, byte[] nbt) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(compressed)) {
            out.write(nbt);
        }
        byte[] data = compressed.toByteArray();
        int sectors = (data.length + 5) / 4096 + 1;
        File file = new File(folder, "r.0.0.mca");
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(8192L + sectors * 4096L);
            raf.seek(4L * (x + z * 32));
            raf.writeInt((2 << 8) | sectors);
            raf.seek(8192L);
            raf.writeInt(data.length + 1);
            raf.writeByte(2);
            raf.write(data);
        }
        return file;
    }

    @Test
    void a_saved_chunk_comes_back_inflated_and_an_unsaved_one_as_nothing() throws IOException {
        byte[] nbt = NbtBiomesTest.chunk(3, 4, false, 7);
        region(3, 4, nbt);
        try (RegionReader reader = new RegionReader(folder)) {
            assertArrayEquals(nbt, reader.chunk(3, 4));
            assertNull(reader.chunk(4, 4));
            assertEquals(7, NbtBiomes.read(reader.chunk(3, 4)).biomes[5]);
        }
    }

    @Test
    void a_region_file_that_does_not_exist_is_never_created() throws IOException {
        try (RegionReader reader = new RegionReader(folder)) {
            assertNull(reader.chunk(40, 40));
        }
        assertEquals(0, folder.listFiles().length);
    }

    @Test
    void bytes_half_overwritten_fail_their_checksum_instead_of_reading_as_a_chunk() throws IOException {
        byte[] nbt = NbtBiomesTest.chunk(0, 0, false, 7);
        File file = region(0, 0, nbt);
        byte[] raw = Files.readAllBytes(file.toPath());
        // A byte inside the compressed data, as a write in progress would leave it.
        int at = 8192 + 5 + 40;
        raw[at] ^= 0x5A;
        Files.write(file.toPath(), raw);
        try (RegionReader reader = new RegionReader(folder)) {
            assertThrows(IOException.class, () -> reader.chunk(0, 0));
        }
    }

    @Test
    void a_forge_large_chunk_of_255_sectors_or_more_is_read_by_its_length_header() throws IOException {
        // Random bytes barely compress, so this needs more than 255 sectors once deflated.
        byte[] nbt = new byte[1_100_000];
        new java.util.Random(7).nextBytes(nbt);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(compressed)) {
            out.write(nbt);
        }
        byte[] data = compressed.toByteArray();
        int sectors = (data.length + 5) / 4096 + 1;
        File file = new File(folder, "r.0.0.mca");
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(8192L + sectors * 4096L);
            raf.seek(0L);
            raf.writeInt((2 << 8) | 255);
            raf.seek(8192L);
            raf.writeInt(data.length + 1);
            raf.writeByte(2);
            raf.write(data);
        }
        try (RegionReader reader = new RegionReader(folder)) {
            assertArrayEquals(nbt, reader.chunk(0, 0));
        }
    }

    @Test
    void a_location_pointing_into_the_header_is_refused() throws IOException {
        File file = region(0, 0, NbtBiomesTest.chunk(0, 0, false, 1));
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(4L);
            raf.writeInt((1 << 8) | 1);
        }
        try (RegionReader reader = new RegionReader(folder)) {
            assertThrows(IOException.class, () -> reader.chunk(1, 0));
        }
    }
}
