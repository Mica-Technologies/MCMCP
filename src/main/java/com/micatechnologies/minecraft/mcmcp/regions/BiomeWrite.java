package com.micatechnologies.minecraft.mcmcp.regions;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The arithmetic of a biome write ({@code server_set_biomes}, #258), kept free of Minecraft so it can
 * be tested: which columns a call names, what each expects to find, how the changes and conflicts are
 * counted, and the undo record that puts the old biomes back.
 *
 * <p>A biome id is an int: vanilla keeps 0 to 254 in a byte per column, with 255 for a column not
 * decided yet; an id extender (JEID, RoughlyEnoughIDs) keeps any id in an int per column, with -1 for
 * one not decided. Here an undecided column is always {@link #UNSET}.
 */
public final class BiomeWrite {

    /** The listing {@code kind} of a biome undo point, and its record's. */
    public static final String UNDO_KIND = "biomes";

    /** A column whose biome has not been decided yet. */
    public static final int UNSET = -1;

    /** The highest id vanilla's byte array holds: 255 there means {@link #UNSET}. */
    public static final int MAX_BYTE_ID = 254;

    /** No expectation for a column. */
    public static final int NO_EXPECTATION = Integer.MIN_VALUE;

    /** The most conflicts a result lists; the count beyond stays exact. */
    public static final int MAX_LISTED = 20;

    /** The most old-to-new pairs a result lists; the column counts beyond stay in the totals. */
    public static final int MAX_PAIRS = 64;

    private BiomeWrite() {
    }

    // ------------------------------------------------------------------
    // The columns a call names
    // ------------------------------------------------------------------

    /** The columns of one call, in the order given: each one's palette index and expectation index. */
    public static final class Columns {
        public final int[] xs;
        public final int[] zs;
        /** Index into the call's palette. */
        public final int[] values;
        /** Index into the expectation palette, or -1 for none; null when the call has none per column. */
        @Nullable
        public final int[] expects;

        Columns(int[] xs, int[] zs, int[] values, @Nullable int[] expects) {
            this.xs = xs;
            this.zs = zs;
            this.values = values;
            this.expects = expects;
        }

        public int size() {
            return values.length;
        }

        /** {minX, minZ, maxX, maxZ}; only for a call with columns. */
        public int[] bounds() {
            int[] box = {xs[0], zs[0], xs[0], zs[0]};
            for (int i = 1; i < xs.length; i++) {
                box[0] = Math.min(box[0], xs[i]);
                box[1] = Math.min(box[1], zs[i]);
                box[2] = Math.max(box[2], xs[i]);
                box[3] = Math.max(box[3], zs[i]);
            }
            return box;
        }

        /** Which palette entries some column uses: the others need not name a biome. */
        public boolean[] used(int paletteSize) {
            boolean[] used = new boolean[paletteSize];
            for (int value : values) {
                used[value] = true;
            }
            return used;
        }

        /** As {@link #used}, for the expectation palette. */
        public boolean[] usedExpectations(int paletteSize) {
            boolean[] used = new boolean[paletteSize];
            if (expects != null) {
                for (int expect : expects) {
                    if (expect >= 0) {
                        used[expect] = true;
                    }
                }
            }
            return used;
        }
    }

    /**
     * Every column of the box between two corners, rows along X from the lowest Z, all palette index 0.
     *
     * @throws IllegalArgumentException with the refusal, when a corner is outside the world or the box
     *                                  is over {@code max} columns
     */
    public static Columns box(long x1, long z1, long x2, long z2, int max) {
        String outside = WorldBounds.horizontalRefusal("The box's corner", x1, z1);
        if (outside == null) {
            outside = WorldBounds.horizontalRefusal("The box's far corner", x2, z2);
        }
        if (outside != null) {
            throw new IllegalArgumentException(outside);
        }
        long minX = Math.min(x1, x2);
        long minZ = Math.min(z1, z2);
        long width = Math.abs(x2 - x1) + 1L;
        long depth = Math.abs(z2 - z1) + 1L;
        long count = width * depth;
        if (count > max) {
            throw new IllegalArgumentException("That box is " + width + " x " + depth + " = " + count
                + " columns; one call writes at most " + max + ". Split it. Nothing was written.");
        }
        int n = (int) count;
        int[] xs = new int[n];
        int[] zs = new int[n];
        for (int i = 0; i < n; i++) {
            xs[i] = (int) (minX + i % width);
            zs[i] = (int) (minZ + i / width);
        }
        return new Columns(xs, zs, new int[n], null);
    }

    /**
     * Columns from flat numbers: {@code dx, dz, index} each, or {@code dx, dz, index, expectIndex} when
     * the call has an expectation palette ({@code expectPaletteSize >= 0}).
     *
     * @throws IllegalArgumentException with the refusal
     */
    public static Columns cells(int originX, int originZ, JsonArray cells, int paletteSize, int expectPaletteSize,
                                int max) {
        int stride = expectPaletteSize >= 0 ? 4 : 3;
        if (cells.size() % stride != 0) {
            throw new IllegalArgumentException("'cells' must be groups of " + stride + " numbers: dx, dz, palette "
                + "index" + (stride == 4 ? ", expectPalette index (-1 for none)" : "") + ". Got " + cells.size()
                + " numbers. Nothing was written.");
        }
        int count = cells.size() / stride;
        if (count > max) {
            throw new IllegalArgumentException(count + " columns is over the " + max + " one call writes. Split "
                + "it. Nothing was written.");
        }
        int[] xs = new int[count];
        int[] zs = new int[count];
        int[] values = new int[count];
        int[] expects = stride == 4 ? new int[count] : null;
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < count; i++) {
            long x;
            long z;
            int value;
            int expect = -1;
            try {
                // In long: an origin near the end of int plus an offset must not wrap into a real place.
                x = (long) originX + wholeNumber(cells.get(i * stride));
                z = (long) originZ + wholeNumber(cells.get(i * stride + 1));
                value = (int) wholeNumber(cells.get(i * stride + 2));
                if (expects != null) {
                    expect = (int) wholeNumber(cells.get(i * stride + 3));
                }
            }
            catch (RuntimeException notNumbers) {
                throw new IllegalArgumentException("'cells' must be whole numbers only: " + notNumbers.getMessage()
                    + ". Nothing was written.");
            }
            String outside = WorldBounds.horizontalRefusal("Column " + i, x, z);
            if (outside != null) {
                throw new IllegalArgumentException(outside);
            }
            if (value < 0 || value >= paletteSize) {
                throw new IllegalArgumentException("Column " + i + " names palette index " + value + "; the palette "
                    + "has " + paletteSize + " entries. Nothing was written.");
            }
            if (expects != null && (expect < -1 || expect >= expectPaletteSize)) {
                throw new IllegalArgumentException("Column " + i + " names expectPalette index " + expect + "; it has "
                    + expectPaletteSize + " entries (-1 for no expectation). Nothing was written.");
            }
            // Named twice, the undo point would hold two befores for one column, and put back the wrong one.
            if (!seen.add((x << 32) | (z & 0xFFFFFFFFL))) {
                throw new IllegalArgumentException("Column " + i + " (x=" + x + ", z=" + z + ") is named twice. "
                    + "Nothing was written.");
            }
            xs[i] = (int) x;
            zs[i] = (int) z;
            values[i] = value;
            if (expects != null) {
                expects[i] = expect;
            }
        }
        return new Columns(xs, zs, values, expects);
    }

    /**
     * Columns from a dense grid, as {@code server_get_biomes format: grid} returns it at step 1: rows
     * along X from the lowest Z, {@code width} to a row, from {@code originX, originZ}. An index of -1
     * leaves its column alone, so an unknown sample in a read is never written.
     *
     * @param expectIndexes the expectation grid's indexes, the same size, or null for none
     * @throws IllegalArgumentException with the refusal
     */
    public static Columns grid(int originX, int originZ, int width, @Nullable Integer depth, @Nullable JsonArray indexes,
                               int paletteSize, @Nullable JsonArray expectIndexes, int expectPaletteSize, int max) {
        if (indexes == null) {
            throw new IllegalArgumentException("'grid' needs 'indexes' (or 'indices'), its palette index per column. "
                + "Nothing was written.");
        }
        if (width < 1) {
            throw new IllegalArgumentException("'grid' needs a 'width' of at least 1. Nothing was written.");
        }
        if (indexes.size() % width != 0) {
            throw new IllegalArgumentException("'grid' has " + indexes.size() + " indexes, which is not whole rows of "
                + width + ". Nothing was written.");
        }
        int rows = indexes.size() / width;
        if (depth != null && depth != rows) {
            throw new IllegalArgumentException("'grid' says depth " + depth + " but its indexes make " + rows
                + " rows of " + width + ". Nothing was written.");
        }
        if (expectIndexes != null && expectIndexes.size() != indexes.size()) {
            throw new IllegalArgumentException("'expectGrid' has " + expectIndexes.size() + " indexes; it must be the "
                + "same size as 'grid' (" + indexes.size() + "). Nothing was written.");
        }
        if (rows > 0) {
            String outside = WorldBounds.horizontalRefusal("The grid's far corner", (long) originX + width - 1L,
                (long) originZ + rows - 1L);
            if (outside != null) {
                throw new IllegalArgumentException(outside);
            }
        }
        List<Integer> named = new ArrayList<>();
        int[] values = new int[indexes.size()];
        int[] expects = expectIndexes == null ? null : new int[indexes.size()];
        for (int i = 0; i < indexes.size(); i++) {
            int value;
            int expect = -1;
            try {
                value = (int) wholeNumber(indexes.get(i));
                if (expectIndexes != null) {
                    expect = (int) wholeNumber(expectIndexes.get(i));
                }
            }
            catch (RuntimeException notNumbers) {
                throw new IllegalArgumentException("'indexes' must be whole numbers only: " + notNumbers.getMessage()
                    + ". Nothing was written.");
            }
            if (value == -1) {
                continue;
            }
            if (value < -1 || value >= paletteSize) {
                throw new IllegalArgumentException("Grid index " + i + " is " + value + "; the grid's palette has "
                    + paletteSize + " entries (-1 leaves a column alone). Nothing was written.");
            }
            if (expect < -1 || (expect >= 0 && expect >= expectPaletteSize)) {
                throw new IllegalArgumentException("expectGrid index " + i + " is " + expect + "; its palette has "
                    + expectPaletteSize + " entries (-1 for no expectation). Nothing was written.");
            }
            values[named.size()] = value;
            if (expects != null) {
                expects[named.size()] = expect;
            }
            named.add(i);
        }
        if (named.size() > max) {
            throw new IllegalArgumentException(named.size() + " columns is over the " + max + " one call writes. "
                + "Split the grid. Nothing was written.");
        }
        int n = named.size();
        int[] xs = new int[n];
        int[] zs = new int[n];
        for (int k = 0; k < n; k++) {
            int i = named.get(k);
            xs[k] = originX + i % width;
            zs[k] = originZ + i / width;
        }
        return new Columns(xs, zs, Arrays.copyOf(values, n), expects == null ? null : Arrays.copyOf(expects, n));
    }

    /** A whole number from JSON, a numeric string included; anything else throws. */
    private static long wholeNumber(JsonElement element) {
        double value = element.getAsDouble();
        if (value != Math.rint(value) || Double.isInfinite(value)) {
            throw new NumberFormatException(element + " is not a whole number");
        }
        return (long) value;
    }

    /**
     * The id a biome reference names outright: {@code "#12"} (as a read names a biome with no registry
     * name) or {@code "12"}; null for a name such as {@code minecraft:plains}, which the registry resolves.
     */
    @Nullable
    public static Integer numericId(@Nullable String reference) {
        if (reference == null) {
            return null;
        }
        String text = reference.trim();
        if (text.startsWith("#")) {
            text = text.substring(1);
        }
        if (text.isEmpty() || text.length() > 9) {
            return null;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return null;
            }
        }
        return Integer.parseInt(text);
    }

    /** Whether a column's array can hold {@code id}: vanilla's bytes hold 0 to 254. */
    public static boolean fits(int id, boolean extended) {
        return id == UNSET || (id >= 0 && (extended || id <= MAX_BYTE_ID));
    }

    /** A byte array entry as an id: 255 is {@link #UNSET}. */
    public static int fromByte(byte value) {
        int id = value & 255;
        return id == 255 ? UNSET : id;
    }

    /** An id as a byte array entry. Only for an id that {@link #fits} without an extender. */
    public static byte toByte(int id) {
        return (byte) (id == UNSET ? 255 : id);
    }

    /** A column's index in a chunk's z-major biome array. */
    public static int index(int x, int z) {
        return ((z & 15) << 4) | (x & 15);
    }

    // ------------------------------------------------------------------
    // What a call found and did
    // ------------------------------------------------------------------

    /** What a biome write did, or would do. Filled on the game thread, read after the last slice. */
    public static final class Tally {
        public int changed;
        public int unchanged;
        public int unloaded;
        public int conflicts;
        /** Columns written that did not keep the new id: the chunk's array would not take it. */
        public int failed;
        private final Map<Long, Integer> pairs = new LinkedHashMap<>();
        private final List<int[]> conflictsAt = new ArrayList<>();
        private final List<int[]> failedAt = new ArrayList<>();

        /** A column going from {@code from} to {@code to}. */
        public void change(int from, int to) {
            changed++;
            pairs.merge(((long) from << 32) | (to & 0xFFFFFFFFL), 1, Integer::sum);
        }

        /** A column that does not hold what was expected: left alone. */
        public void conflict(int x, int z, int expected, int actual) {
            conflicts++;
            if (conflictsAt.size() < MAX_LISTED) {
                conflictsAt.add(new int[] {x, z, expected, actual});
            }
        }

        /** A column written that did not keep the new id. */
        public void failed(int x, int z, int wanted, int kept) {
            failed++;
            if (failedAt.size() < MAX_LISTED) {
                failedAt.add(new int[] {x, z, wanted, kept});
            }
        }

        /** The first {@link #MAX_LISTED} conflicts: x, z, expected id, actual id each. */
        public List<int[]> conflictsAt() {
            return java.util.Collections.unmodifiableList(conflictsAt);
        }

        /** Every id this tally names, for the caller to turn into names. */
        public Set<Integer> ids() {
            Set<Integer> ids = new HashSet<>();
            for (long pair : pairs.keySet()) {
                ids.add((int) (pair >> 32));
                ids.add((int) pair);
            }
            for (int[] conflict : conflictsAt) {
                ids.add(conflict[2]);
                ids.add(conflict[3]);
            }
            for (int[] fail : failedAt) {
                ids.add(fail[2]);
                ids.add(fail[3]);
            }
            return ids;
        }

        /**
         * The counts, each old-to-new pair with its columns (most first), and the conflicts found.
         *
         * @param dryRun whether nothing was written: {@code wouldChange} instead of {@code changed}
         */
        public JsonObject toJson(Map<Integer, String> names, boolean dryRun) {
            JsonObject json = new JsonObject();
            json.addProperty(dryRun ? "wouldChange" : "changed", changed);
            json.addProperty("unchanged", unchanged);
            if (unloaded > 0) {
                json.addProperty("unloaded", unloaded);
            }
            json.addProperty("conflicts", conflicts);
            if (!conflictsAt.isEmpty()) {
                JsonArray list = new JsonArray();
                for (int[] conflict : conflictsAt) {
                    JsonObject item = new JsonObject();
                    item.addProperty("x", conflict[0]);
                    item.addProperty("z", conflict[1]);
                    item.addProperty("expected", name(names, conflict[2]));
                    item.addProperty("actual", name(names, conflict[3]));
                    list.add(item);
                }
                json.add("conflictsAt", list);
            }
            if (failed > 0) {
                json.addProperty("failed", failed);
                JsonArray list = new JsonArray();
                for (int[] fail : failedAt) {
                    JsonObject item = new JsonObject();
                    item.addProperty("x", fail[0]);
                    item.addProperty("z", fail[1]);
                    item.addProperty("wanted", name(names, fail[2]));
                    item.addProperty("kept", name(names, fail[3]));
                    list.add(item);
                }
                json.add("failedAt", list);
            }
            List<Map.Entry<Long, Integer>> sorted = new ArrayList<>(pairs.entrySet());
            sorted.sort((a, b) -> b.getValue() - a.getValue());
            JsonArray changes = new JsonArray();
            for (int i = 0; i < sorted.size() && i < MAX_PAIRS; i++) {
                long pair = sorted.get(i).getKey();
                JsonObject item = new JsonObject();
                item.addProperty("from", name(names, (int) (pair >> 32)));
                item.addProperty("to", name(names, (int) pair));
                item.addProperty("columns", sorted.get(i).getValue());
                changes.add(item);
            }
            json.add("changes", changes);
            if (sorted.size() > MAX_PAIRS) {
                json.addProperty("changesNotListed", sorted.size() - MAX_PAIRS);
            }
            return json;
        }
    }

    /** A biome's name for a result: its registry name, "unset", or "#id" when it has none. */
    public static String name(Map<Integer, String> names, int id) {
        if (id == UNSET) {
            return "unset";
        }
        String name = names.get(id);
        return name == null ? "#" + id : name;
    }

    // ------------------------------------------------------------------
    // The undo record
    // ------------------------------------------------------------------

    /**
     * The columns a write changed, with their biomes before and after, in the order written. Stored
     * under names of its own ({@code columns}, {@code biomesBefore}, {@code biomesAfter}), so a reader
     * of block undo points finds no blocks in it rather than misreading it.
     */
    public static final class UndoRecord {
        /** x, z pairs. */
        private int[] columns = new int[64];
        private int[] before = new int[32];
        private int[] after = new int[32];
        private int count;

        public UndoRecord() {
        }

        /** A stored record, checked. */
        public UndoRecord(int[] columns, int[] before, int[] after) {
            String malformed = malformed(columns, before, after);
            if (malformed != null) {
                throw new IllegalArgumentException(malformed);
            }
            this.columns = columns.clone();
            this.before = before.clone();
            this.after = after.clone();
            this.count = before.length;
        }

        /** Why stored arrays are not a biome undo record, or null when they are one. */
        @Nullable
        public static String malformed(@Nullable int[] columns, @Nullable int[] before, @Nullable int[] after) {
            if (columns == null || before == null || after == null) {
                return "the undo point has no biome columns";
            }
            if (before.length != after.length || columns.length != before.length * 2) {
                return "the undo point's biome arrays do not match: " + columns.length / 2 + " columns, "
                    + before.length + " before, " + after.length + " after";
            }
            return null;
        }

        public void record(int x, int z, int was, int now) {
            if (count == before.length) {
                before = Arrays.copyOf(before, count * 2);
                after = Arrays.copyOf(after, count * 2);
                columns = Arrays.copyOf(columns, count * 4);
            }
            columns[count * 2] = x;
            columns[count * 2 + 1] = z;
            before[count] = was;
            after[count] = now;
            count++;
        }

        public int count() {
            return count;
        }

        public int x(int i) {
            return columns[i * 2];
        }

        public int z(int i) {
            return columns[i * 2 + 1];
        }

        public int before(int i) {
            return before[i];
        }

        public int after(int i) {
            return after[i];
        }

        /** The x, z pairs, exactly as many as recorded. */
        public int[] columns() {
            return Arrays.copyOf(columns, count * 2);
        }

        public int[] befores() {
            return Arrays.copyOf(before, count);
        }

        public int[] afters() {
            return Arrays.copyOf(after, count);
        }

        /** A copy of what is recorded so far, safe to hand to another thread. */
        public UndoRecord copy() {
            return new UndoRecord(columns(), befores(), afters());
        }

        /** {minX, minZ, maxX, maxZ}, or null when nothing is recorded. */
        @Nullable
        public int[] bounds() {
            if (count == 0) {
                return null;
            }
            int[] box = {columns[0], columns[1], columns[0], columns[1]};
            for (int i = 1; i < count; i++) {
                box[0] = Math.min(box[0], columns[i * 2]);
                box[1] = Math.min(box[1], columns[i * 2 + 1]);
                box[2] = Math.max(box[2], columns[i * 2]);
                box[3] = Math.max(box[3], columns[i * 2 + 1]);
            }
            return box;
        }
    }
}
