package com.micatechnologies.minecraft.mcmcp.anvil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import javax.annotation.Nullable;

/**
 * Reads one Anvil region file ({@code r.X.Z.mca}) that is not part of the running world (#260): a
 * file an agent prepared elsewhere and sent to be imported.
 *
 * <p>The game's own {@code RegionFile} is for the world's files. It creates a file that is missing,
 * pads one that is short, and keeps it open in a cache the world owns. A file that came from outside
 * is read here instead, read-only, and nothing in it is trusted: a chunk's sector range must lie
 * inside the file, its length inside its sectors, and what it inflates to under
 * {@link #MAX_CHUNK_BYTES}, so a header written to mislead costs a refusal and not the heap.
 *
 * <p>Pure: no Minecraft class. What it hands back is a chunk's NBT as bytes.
 */
public final class AnvilRegionFile implements Closeable {

    /** Chunks along one side of a region. */
    public static final int SIDE = 32;

    private static final int SECTOR = 4096;

    /** The most a chunk's NBT may inflate to. A full vanilla chunk is well under one megabyte. */
    public static final int MAX_CHUNK_BYTES = 16 * 1024 * 1024;

    /** A header's sector count for a chunk of that many sectors or more: the length is then the chunk's own. */
    static final int MAX_COUNTED_SECTORS = 255;

    private static final Pattern NAME =Pattern.compile("r\\.(-?[0-9]{1,7})\\.(-?[0-9]{1,7})\\.mca");

    private final RandomAccessFile file;
    private final long length;
    private final int[] offsets = new int[SIDE * SIDE];
    private final int[] stamps = new int[SIDE * SIDE];

    /** The region's x and z, from a file name, or null when the name is not a region file's. */
    @Nullable
    public static int[] coordinates(String fileName) {
        Matcher matcher = NAME.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        return new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2))};
    }

    public AnvilRegionFile(File path) throws IOException {
        file = new RandomAccessFile(path, "r");
        boolean opened = false;
        try {
            length = file.length();
            if (length < 2L * SECTOR) {
                throw new IOException(path.getName() + " is " + length + " bytes, too short to be a region file.");
            }
            byte[] header = new byte[2 * SECTOR];
            file.readFully(header);
            for (int i = 0; i < offsets.length; i++) {
                offsets[i] = intAt(header, i * 4);
                stamps[i] = intAt(header, SECTOR + i * 4);
            }
            opened = true;
        }
        finally {
            if (!opened) {
                file.close();
            }
        }
    }

    private static int intAt(byte[] bytes, int at) {
        return (bytes[at] & 0xFF) << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8
            | bytes[at + 3] & 0xFF;
    }

    private static int slot(int localX, int localZ) {
        if (localX < 0 || localX >= SIDE || localZ < 0 || localZ >= SIDE) {
            throw new IllegalArgumentException("A chunk's place in its region is 0-31: " + localX + ", " + localZ);
        }
        return localX + localZ * SIDE;
    }

    /** Whether the region holds a chunk at this place in it (0-31 each way). */
    public boolean has(int localX, int localZ) {
        return offsets[slot(localX, localZ)] != 0;
    }

    /** How many chunks the region holds. */
    public int count() {
        int count = 0;
        for (int offset : offsets) {
            if (offset != 0) {
                count++;
            }
        }
        return count;
    }

    /** The header's time for a chunk, in seconds; 0 when it has none. */
    public int timestamp(int localX, int localZ) {
        return stamps[slot(localX, localZ)];
    }

    /**
     * A chunk's NBT, inflated, or null when the region has no chunk there.
     *
     * @throws IOException when the chunk's place, length or compression is not what a region file's can be
     */
    @Nullable
    public byte[] read(int localX, int localZ) throws IOException {
        int offset = offsets[slot(localX, localZ)];
        if (offset == 0) {
            return null;
        }
        long sector = (offset >>> 8) & 0xFFFFFFL;
        int sectors = offset & 0xFF;
        long start = sector * SECTOR;
        if (sector < 2 || sectors == 0 || start + (long) sectors * SECTOR > roundedLength()) {
            throw new IOException("chunk " + localX + "," + localZ + " points outside the file");
        }
        byte[] head = new byte[5];
        synchronized (file) {
            file.seek(start);
            file.readFully(head);
            int stored = intAt(head, 0);
            // Forge writes a chunk over a megabyte with a count of 255, the most a header holds, and
            // finds its real length from the chunk's own: so a 255 is read the same way, capped before
            // anything is allocated for it.
            long room = sectors == MAX_COUNTED_SECTORS ? Math.min(MAX_CHUNK_BYTES, length - start - 4L)
                : (long) sectors * SECTOR - 4L;
            if (stored < 1 || stored > room || start + 4L + stored > length) {
                throw new IOException("chunk " + localX + "," + localZ + " has a length of " + stored
                    + " that does not fit its " + sectors + " sector(s)");
            }
            byte[] packed = new byte[stored - 1];
            file.readFully(packed);
            int kind = head[4];
            InputStream in;
            if (kind == 2) {
                in = new InflaterInputStream(new ByteArrayInputStream(packed));
            }
            else if (kind == 1) {
                in = new GZIPInputStream(new ByteArrayInputStream(packed));
            }
            else {
                throw new IOException("chunk " + localX + "," + localZ + " is compressed in a way (" + kind
                    + ") that is neither zlib nor gzip");
            }
            return inflate(in, localX, localZ);
        }
    }

    /** The file's length as whole sectors: the game leaves the last sector short when it writes one. */
    private long roundedLength() {
        return (length + SECTOR - 1) / SECTOR * SECTOR;
    }

    private static byte[] inflate(InputStream in, int localX, int localZ) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (out.size() + read > MAX_CHUNK_BYTES) {
                    throw new IOException("chunk " + localX + "," + localZ + " inflates to more than "
                        + MAX_CHUNK_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
        finally {
            in.close();
        }
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
