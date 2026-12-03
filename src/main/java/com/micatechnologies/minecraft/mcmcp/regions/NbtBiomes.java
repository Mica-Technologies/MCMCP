package com.micatechnologies.minecraft.mcmcp.regions;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import javax.annotation.Nullable;

/**
 * A saved chunk's biome ids, read straight out of its uncompressed NBT without building the tree
 * (#241).
 *
 * <p>Decoding the whole chunk to reach 256 ids built every section's block, light and metadata arrays,
 * every tile entity and every entity, and threw them away: on a busy modded server that made a survey
 * of six hundred saved chunks take a minute. This walks the bytes, skips what it does not need, and
 * materialises only {@code Level.Biomes}, {@code Level.xPos} and {@code Level.zPos}.
 *
 * <p>Vanilla saves {@code Biomes} as a byte array, 255 for a column not decided yet. An id extender
 * (JEID, RoughlyEnoughIDs) saves an int array, -1 unset. Both come back as ints, -1 unset.
 */
public final class NbtBiomes {

    private static final int TAG_END = 0;
    private static final int TAG_BYTE = 1;
    private static final int TAG_SHORT = 2;
    private static final int TAG_INT = 3;
    private static final int TAG_LONG = 4;
    private static final int TAG_FLOAT = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_BYTE_ARRAY = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_LIST = 9;
    private static final int TAG_COMPOUND = 10;
    private static final int TAG_INT_ARRAY = 11;
    private static final int TAG_LONG_ARRAY = 12;

    /** Deeper than any chunk nests: a file that claims more is not a chunk. */
    private static final int MAX_DEPTH = 64;

    /** What one chunk's NBT said. */
    public static final class Found {
        /** The biome ids, z-major, -1 unset; null when the chunk has none saved. */
        @Nullable
        public final int[] biomes;
        /** The chunk position it says it is at, if it says. */
        public final boolean hasPosition;
        public final int x;
        public final int z;

        Found(@Nullable int[] biomes, boolean hasPosition, int x, int z) {
            this.biomes = biomes;
            this.hasPosition = hasPosition;
            this.x = x;
            this.z = z;
        }
    }

    private NbtBiomes() {
    }

    /**
     * Reads a chunk's root compound.
     *
     * @throws IOException when the bytes are not well-formed NBT
     */
    public static Found read(byte[] nbt) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(nbt));
        int type = in.readUnsignedByte();
        if (type != TAG_COMPOUND) {
            throw new IOException("A chunk's root tag is a compound, not type " + type);
        }
        skipString(in);
        Reader reader = new Reader(in);
        reader.root();
        return new Found(reader.biomes, reader.hasX && reader.hasZ, reader.x, reader.z);
    }

    private static final class Reader {
        private final DataInputStream in;
        int[] biomes;
        boolean hasX;
        boolean hasZ;
        int x;
        int z;

        Reader(DataInputStream in) {
            this.in = in;
        }

        /** The root compound: only {@code Level} is looked into. */
        void root() throws IOException {
            while (true) {
                int type = in.readUnsignedByte();
                if (type == TAG_END) {
                    return;
                }
                String name = in.readUTF();
                if (type == TAG_COMPOUND && "Level".equals(name)) {
                    level();
                }
                else {
                    skip(type, 1);
                }
            }
        }

        /** {@code Level}: the three fields wanted, everything else skipped. */
        void level() throws IOException {
            while (true) {
                int type = in.readUnsignedByte();
                if (type == TAG_END) {
                    return;
                }
                String name = in.readUTF();
                if (type == TAG_INT && "xPos".equals(name)) {
                    x = in.readInt();
                    hasX = true;
                }
                else if (type == TAG_INT && "zPos".equals(name)) {
                    z = in.readInt();
                    hasZ = true;
                }
                else if (type == TAG_BYTE_ARRAY && "Biomes".equals(name)) {
                    int length = arrayLength(1);
                    int[] ids = new int[length];
                    for (int i = 0; i < length; i++) {
                        int id = in.readUnsignedByte();
                        ids[i] = id == 255 ? -1 : id;
                    }
                    biomes = ids;
                }
                else if (type == TAG_INT_ARRAY && "Biomes".equals(name)) {
                    int length = arrayLength(4);
                    int[] ids = new int[length];
                    for (int i = 0; i < length; i++) {
                        ids[i] = in.readInt();
                    }
                    biomes = ids;
                }
                else {
                    skip(type, 2);
                }
            }
        }

        private int arrayLength(int width) throws IOException {
            int length = in.readInt();
            if (length < 0 || (long) length * width > in.available()) {
                throw new IOException("An array claims " + length + " entries, more than the chunk holds");
            }
            return length;
        }

        private void skip(int type, int depth) throws IOException {
            if (depth > MAX_DEPTH) {
                throw new IOException("NBT nested deeper than " + MAX_DEPTH);
            }
            switch (type) {
                case TAG_BYTE:
                    skipBytes(1);
                    break;
                case TAG_SHORT:
                    skipBytes(2);
                    break;
                case TAG_INT:
                case TAG_FLOAT:
                    skipBytes(4);
                    break;
                case TAG_LONG:
                case TAG_DOUBLE:
                    skipBytes(8);
                    break;
                case TAG_BYTE_ARRAY:
                    skipBytes((long) arrayLength(1));
                    break;
                case TAG_INT_ARRAY:
                    skipBytes((long) arrayLength(4) * 4);
                    break;
                case TAG_LONG_ARRAY:
                    skipBytes((long) arrayLength(8) * 8);
                    break;
                case TAG_STRING:
                    skipString(in);
                    break;
                case TAG_LIST: {
                    int element = in.readUnsignedByte();
                    int length = in.readInt();
                    if (length < 0) {
                        throw new IOException("A list of negative length");
                    }
                    if (length > 0 && element == TAG_END) {
                        throw new IOException("A list of end tags");
                    }
                    for (int i = 0; i < length; i++) {
                        skip(element, depth + 1);
                    }
                    break;
                }
                case TAG_COMPOUND:
                    while (true) {
                        int inner = in.readUnsignedByte();
                        if (inner == TAG_END) {
                            break;
                        }
                        skipString(in);
                        skip(inner, depth + 1);
                    }
                    break;
                default:
                    throw new IOException("Unknown NBT tag type " + type);
            }
        }

        private void skipBytes(long count) throws IOException {
            long left = count;
            while (left > 0) {
                int skipped = in.skipBytes((int) Math.min(left, Integer.MAX_VALUE));
                if (skipped <= 0) {
                    throw new java.io.EOFException("NBT ends inside a value");
                }
                left -= skipped;
            }
        }
    }

    private static void skipString(DataInputStream in) throws IOException {
        int length = in.readUnsignedShort();
        if (in.skipBytes(length) != length) {
            throw new java.io.EOFException("NBT ends inside a name");
        }
    }
}
