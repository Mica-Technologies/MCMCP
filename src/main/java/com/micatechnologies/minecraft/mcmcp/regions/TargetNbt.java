package com.micatechnologies.minecraft.mcmcp.regions;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * Tile-entity data in a build target, and the check of it against the world (#238).
 *
 * <p>A Chisels &amp; Bits band re-lettered with the same block and state but other voxel data verified
 * clean, because a target held block states only. A target now keeps, for chosen cells, the tile-entity
 * data the cell should have, as binary NBT with the position and id taken out, and a check reads it
 * against the tile entity there.
 *
 * <p>One rule decides a difference, the one {@code server_apply_ops} writes by: the stored tag merged
 * into the live tag must change nothing. So a stored key must be in the live tag with the same type and
 * value; a compound is compared key by key, the same way, and anything else (a list, an array, a number,
 * a string) whole. Keys the live tag has and the stored one does not are not compared: an op's
 * {@code {nbt}} names only the fields it sets, and a block's other fields are its own business. The
 * root's {@code x}, {@code y}, {@code z} and {@code id} are never compared (they say where the tile
 * entity is, not what it holds); a nested {@code id} is data, an item's for one.
 *
 * <p>Pure: binary NBT is read here, without Minecraft's classes, so all of this is unit-tested.
 */
public final class TargetNbt {

    /** Root keys never compared, and taken out before a tag is stored. */
    public static final Set<String> VOLATILE = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("x", "y", "z",
        "id")));

    /** Most bytes of tile-entity data one cell keeps; a larger tag is not stored, and counted. */
    public static final int MAX_CELL_BYTES = 256 * 1024;

    /** Most bytes of tile-entity data one capture keeps in all; past it, cells are stored without. */
    public static final long MAX_CAPTURE_BYTES = 64L * 1024 * 1024;

    /** Most id patterns one call takes. */
    public static final int MAX_PATTERNS = 32;

    /** Most differing keys one sample names. */
    public static final int MAX_KEYS_LISTED = 4;

    /** What a sample says when the cell has no tile entity at all. */
    public static final String NO_TILE_ENTITY = "~noTileEntity";

    private TargetNbt() {
    }

    // ------------------------------------------------------------------
    // Which cells: patterns
    // ------------------------------------------------------------------

    /**
     * Which cells a call names, from {@code compareNbt} ({@code true} or a list of id patterns) or a
     * capture's {@code nbt} (a list). A pattern is a block id with {@code *} for any run, matched as
     * {@code server_target accept}'s filter matches ({@link StateFilter}).
     */
    public static final class Selector {
        @Nullable
        private final List<String> patterns;

        private Selector(@Nullable List<String> patterns) {
            this.patterns = patterns;
        }

        /** Every cell. */
        public static Selector all() {
            return new Selector(null);
        }

        /** The cells whose block matches one of {@code patterns}. */
        public static Selector of(List<String> patterns) {
            return new Selector(new ArrayList<>(patterns));
        }

        /** Whether a cell that wants (or holds) {@code state} is named. */
        public boolean accepts(@Nullable String state) {
            if (state == null) {
                return false;
            }
            if (patterns == null) {
                return true;
            }
            for (String pattern : patterns) {
                if (StateFilter.matches(pattern, state)) {
                    return true;
                }
            }
            return false;
        }

        /** The patterns, or null for every cell. */
        @Nullable
        public List<String> patterns() {
            return patterns == null ? null : Collections.unmodifiableList(patterns);
        }
    }

    /**
     * Reads a {@code compareNbt} or {@code nbt} argument: absent, null or {@code false} is null (off),
     * {@code true} is every cell when {@code allowAll}, and a list of strings is those patterns.
     *
     * @throws IllegalArgumentException with a message a caller can act on
     */
    @Nullable
    public static Selector parseSelector(@Nullable JsonElement value, String argument, boolean allowAll) {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        String shape = allowAll ? "true or a list of block-id patterns" : "a list of block-id patterns";
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) {
            if (!value.getAsBoolean()) {
                return null;
            }
            if (!allowAll) {
                throw new IllegalArgumentException("'" + argument + "' is " + shape + ", such as "
                    + "[\"chiselsandbits:*\"].");
            }
            return Selector.all();
        }
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            // One pattern given bare: taken as a list of one, as a model often writes it.
            return patterns(Collections.singletonList(value.getAsString()), argument);
        }
        if (!value.isJsonArray()) {
            throw new IllegalArgumentException("'" + argument + "' is " + shape + ", such as [\"chiselsandbits:*\"].");
        }
        JsonArray array = value.getAsJsonArray();
        List<String> list = new ArrayList<>();
        for (JsonElement item : array) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("'" + argument + "' is " + shape + "; an entry was not a string.");
            }
            list.add(item.getAsString());
        }
        return patterns(list, argument);
    }

    private static Selector patterns(List<String> raw, String argument) {
        List<String> clean = new ArrayList<>();
        for (String pattern : raw) {
            String trimmed = pattern.trim();
            if (!trimmed.isEmpty()) {
                clean.add(trimmed);
            }
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("'" + argument + "' names no pattern.");
        }
        if (clean.size() > MAX_PATTERNS) {
            throw new IllegalArgumentException("'" + argument + "' takes at most " + MAX_PATTERNS + " patterns; it had "
                + clean.size() + ".");
        }
        return Selector.of(clean);
    }

    // ------------------------------------------------------------------
    // Comparing
    // ------------------------------------------------------------------

    /**
     * The keys of the stored tag whose values the live tag does not have, as dotted paths through
     * compounds ({@code "X"}, {@code "display.Name"}), at most {@code max} of them, in key order.
     * Empty when the stored tag merged into the live one would change nothing.
     *
     * @param live the live tag, or null when the cell has no tile entity: then {@link #NO_TILE_ENTITY}
     */
    public static List<String> differences(Map<String, Object> stored, @Nullable Map<String, Object> live, int max) {
        if (live == null) {
            return Collections.singletonList(NO_TILE_ENTITY);
        }
        List<String> out = new ArrayList<>();
        walk(stored, live, "", true, out, Math.max(1, max));
        return out;
    }

    /** Whether the stored tag merged into the live one would change nothing. */
    public static boolean matches(Map<String, Object> stored, @Nullable Map<String, Object> live) {
        return live != null && differences(stored, live, 1).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static void walk(Map<String, Object> want, Map<String, Object> live, String prefix, boolean root,
                             List<String> out, int max) {
        // Sorted, so the keys a sample names do not depend on hashing.
        for (String key : new TreeMap<>(want).keySet()) {
            if (out.size() >= max) {
                return;
            }
            if (root && VOLATILE.contains(key)) {
                continue;
            }
            Object wanted = want.get(key);
            Object there = live.get(key);
            if (wanted instanceof Map && there instanceof Map) {
                walk((Map<String, Object>) wanted, (Map<String, Object>) there, prefix + key + ".", false, out, max);
            }
            else if (!wanted.equals(there)) {
                out.add(prefix + key);
            }
        }
    }

    // ------------------------------------------------------------------
    // Reading binary NBT
    // ------------------------------------------------------------------

    private static final int END = 0;
    private static final int BYTE = 1;
    private static final int SHORT = 2;
    private static final int INT = 3;
    private static final int LONG = 4;
    private static final int FLOAT = 5;
    private static final int DOUBLE = 6;
    private static final int BYTE_ARRAY = 7;
    private static final int STRING = 8;
    private static final int LIST = 9;
    private static final int COMPOUND = 10;
    private static final int INT_ARRAY = 11;
    private static final int LONG_ARRAY = 12;
    private static final int MAX_DEPTH = 512;

    /**
     * A named root compound in binary NBT ({@code CompressedStreamTools.write}'s form, uncompressed), as
     * a tree that compares by value: a compound is a {@link Map}, a list a {@link List}, a number its boxed
     * type (a byte is never equal to an int of the same value, as in NBT), a string a {@link String}, and
     * an array a {@link ByteBuffer}, {@link IntBuffer} or {@link LongBuffer}, which compare by content.
     *
     * @throws IOException when the bytes are not a compound
     */
    public static Map<String, Object> read(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        int type = in.readUnsignedByte();
        if (type != COMPOUND) {
            throw new IOException("tile-entity data is not a compound (tag type " + type + ")");
        }
        in.readUTF();
        return compound(in, 0);
    }

    private static Map<String, Object> compound(DataInputStream in, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("tile-entity data nested too deep");
        }
        Map<String, Object> map = new HashMap<>();
        while (true) {
            int type = in.readUnsignedByte();
            if (type == END) {
                return map;
            }
            String key = in.readUTF();
            map.put(key, value(in, type, depth + 1));
        }
    }

    private static Object value(DataInputStream in, int type, int depth) throws IOException {
        switch (type) {
            case BYTE:
                return in.readByte();
            case SHORT:
                return in.readShort();
            case INT:
                return in.readInt();
            case LONG:
                return in.readLong();
            case FLOAT:
                return in.readFloat();
            case DOUBLE:
                return in.readDouble();
            case BYTE_ARRAY: {
                byte[] values = new byte[length(in)];
                in.readFully(values);
                return ByteBuffer.wrap(values);
            }
            case STRING:
                return in.readUTF();
            case LIST: {
                int elementType = in.readUnsignedByte();
                int size = length(in);
                List<Object> list = new ArrayList<>(Math.min(size, 1024));
                for (int i = 0; i < size; i++) {
                    list.add(value(in, elementType, depth + 1));
                }
                return list;
            }
            case COMPOUND:
                return compound(in, depth);
            case INT_ARRAY: {
                int[] values = new int[length(in)];
                for (int i = 0; i < values.length; i++) {
                    values[i] = in.readInt();
                }
                return IntBuffer.wrap(values);
            }
            case LONG_ARRAY: {
                long[] values = new long[length(in)];
                for (int i = 0; i < values.length; i++) {
                    values[i] = in.readLong();
                }
                return LongBuffer.wrap(values);
            }
            default:
                throw new IOException("unknown tag type " + type + " in tile-entity data");
        }
    }

    private static int length(DataInputStream in) throws IOException {
        int length = in.readInt();
        // A bound for a corrupt length only: a live tile entity's tag is read through here too, and may
        // be far larger than a stored one.
        if (length < 0 || length > (1 << 26)) {
            throw new IOException("a length of " + length + " in tile-entity data");
        }
        return length;
    }
}
