package com.micatechnologies.minecraft.mcmcp.regions;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import javax.annotation.Nullable;

/**
 * Reads saved chunks out of a world's region files with handles of its own, read only (#241).
 *
 * <h2>Why not vanilla's cache</h2>
 *
 * {@code RegionFileCache} holds at most 256 open region files and, past that, closes every one of
 * them, including the one the file IO thread may be half way through writing a chunk to; that write
 * then fails into a printed stack trace and the chunk's save is lost. A wide survey from another
 * thread adds exactly the cache misses that set it off. So this never touches the cache: it opens
 * its own handles ({@code "r"}: it cannot create, extend or write a file), and closes them when the
 * survey ends.
 *
 * <h2>Racing the server's own writes</h2>
 *
 * Without the server's lock a read can meet a chunk being rewritten in place. That is caught rather
 * than prevented: the chunk's location entry is read before and after its data and must agree, and
 * the data is inflated to the end, where zlib's Adler-32 (or gzip's CRC-32) fails on bytes that are
 * half old and half new. A read that fails is tried again a few times; one that keeps failing is
 * reported as unreadable, never as a biome.
 */
public final class RegionReader implements Closeable {

    /** Tries per chunk before it counts as unreadable. */
    static final int ATTEMPTS = 3;

    /** Largest chunk accepted, inflated: well past any real chunk, short of a runaway allocation. */
    static final int MAX_CHUNK_BYTES = 64 * 1024 * 1024;

    private static final int SECTOR = 4096;

    private final File regionDirectory;
    private final Map<Long, RandomAccessFile> open = new HashMap<>();
    private final Map<Long, Boolean> missing = new HashMap<>();

    /** @param regionDirectory the dimension's {@code region} folder */
    public RegionReader(File regionDirectory) {
        this.regionDirectory = regionDirectory;
    }

    /**
     * A saved chunk's NBT, inflated; null when it was never saved (or its region file does not exist).
     *
     * @throws IOException when the chunk is saved but could not be read whole after a few tries
     */
    @Nullable
    public byte[] chunk(int chunkX, int chunkZ) throws IOException {
        RandomAccessFile file = file(chunkX >> 5, chunkZ >> 5);
        if (file == null) {
            return null;
        }
        long entryAt = 4L * ((chunkX & 31) + (chunkZ & 31) * 32);
        IOException last = null;
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            try {
                int location = readInt(file, entryAt);
                if (location == 0) {
                    return null;
                }
                byte[] inflated = readAt(file, location);
                if (readInt(file, entryAt) != location) {
                    throw new IOException("The chunk moved while it was read");
                }
                return inflated;
            }
            catch (IOException e) {
                last = e;
                Thread.yield();
            }
        }
        throw last;
    }

    private static byte[] readAt(RandomAccessFile file, int location) throws IOException {
        long offset = (long) (location >>> 8) * SECTOR;
        int sectors = location & 0xFF;
        if (offset < 2L * SECTOR || sectors == 0) {
            throw new IOException("A chunk location points into the header");
        }
        long fileLength = file.length();
        if (offset + 5 > fileLength) {
            throw new EOFException("A chunk location points past the end of its region file");
        }
        file.seek(offset);
        int length = file.readInt();
        if (sectors == 255) {
            // Forge's large chunks: 255 means "at least", and the length header says how many.
            sectors = (length + 4) / SECTOR + 1;
        }
        if (length <= 1 || (long) length > (long) sectors * SECTOR || offset + 4 + length > fileLength) {
            throw new IOException("A chunk's length " + length + " does not fit its " + sectors + " sector(s)");
        }
        int compression = file.readUnsignedByte();
        byte[] compressed = new byte[length - 1];
        file.readFully(compressed);
        InputStream in;
        if (compression == 2) {
            in = new InflaterInputStream(new java.io.ByteArrayInputStream(compressed));
        }
        else if (compression == 1) {
            in = new GZIPInputStream(new java.io.ByteArrayInputStream(compressed));
        }
        else {
            throw new IOException("Unknown chunk compression " + compression);
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, compressed.length * 4));
            byte[] buffer = new byte[16 * 1024];
            int read;
            // To the end, every time: the checksum is only checked there.
            while ((read = stream.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() > MAX_CHUNK_BYTES) {
                    throw new IOException("A chunk inflates past " + MAX_CHUNK_BYTES + " bytes");
                }
            }
            return out.toByteArray();
        }
    }

    private static int readInt(RandomAccessFile file, long at) throws IOException {
        file.seek(at);
        return file.readInt();
    }

    @Nullable
    private RandomAccessFile file(int regionX, int regionZ) throws IOException {
        long key = ((long) regionX << 32) | (regionZ & 0xFFFFFFFFL);
        RandomAccessFile file = open.get(key);
        if (file != null || missing.containsKey(key)) {
            return file;
        }
        File path = new File(regionDirectory, "r." + regionX + "." + regionZ + ".mca");
        if (!path.isFile() || path.length() < 2L * SECTOR) {
            missing.put(key, Boolean.TRUE);
            return null;
        }
        try {
            file = new RandomAccessFile(path, "r");
        }
        catch (FileNotFoundException e) {
            missing.put(key, Boolean.TRUE);
            return null;
        }
        open.put(key, file);
        return file;
    }

    /** How many region files are open now. */
    public int openFiles() {
        return open.size();
    }

    @Override
    public void close() {
        for (RandomAccessFile file : open.values()) {
            try {
                file.close();
            }
            catch (IOException ignored) {
                // Read only: nothing to lose.
            }
        }
        open.clear();
        missing.clear();
    }
}
