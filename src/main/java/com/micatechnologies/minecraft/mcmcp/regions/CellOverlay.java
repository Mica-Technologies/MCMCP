package com.micatechnologies.minecraft.mcmcp.regions;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a replay of fill and setblock ops leaves in each cell it touched: a value per cell, kept in
 * 16 x 16 x 16 sections allocated only where an op reaches.
 *
 * <p>A district's op list touches a million cells spread over a square kilometre. A map from position
 * to value costs tens of bytes a cell, and one array over the bounding box would be mostly empty. A
 * section is 16 KB and is allocated the first time any op writes into it.
 *
 * <p>Values are what the caller stores, 0 meaning untouched, so a caller storing a block state id
 * stores it plus one. Pure, and not thread-safe.
 */
public final class CellOverlay {

    /** By section x, y and z in full (#253): a packed long kept 12 bits of section y. */
    private final Map<SectionKey, int[]> sections = new HashMap<>();
    private long cells;

    private static int index(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    /** The value at a cell, or 0 if no op touched it. */
    public int get(int x, int y, int z) {
        int[] section = sections.get(SectionKey.ofCell(x, y, z));
        return section == null ? 0 : section[index(x, y, z)];
    }

    /** The most sections one overlay holds: 512 MB of cells at the very worst. */
    public static final int MAX_SECTIONS = 32_768;

    /** Sets a cell's value; {@code value} must not be 0. */
    public void set(int x, int y, int z, int value) {
        SectionKey key = SectionKey.ofCell(x, y, z);
        int[] section = sections.get(key);
        if (section == null) {
            // 16 KB each: a line of cells 4 million long is under any cell limit and a quarter of a
            // million sections, 4 GB, on the thread that was asked to try it out.
            if (sections.size() >= MAX_SECTIONS) {
                throw new IllegalArgumentException("These ops touch more than " + MAX_SECTIONS + " 16-block "
                    + "sections, the most one call holds. Nothing was written. Split them by area.");
            }
            section = new int[4096];
            sections.put(key, section);
        }
        int at = index(x, y, z);
        if (section[at] == 0) {
            cells++;
        }
        section[at] = value;
    }

    /** Cells holding a value. */
    public long cells() {
        return cells;
    }

    public int sectionCount() {
        return sections.size();
    }

    /** Receives each touched cell. */
    public interface Visitor {
        void visit(int x, int y, int z, int value);
    }

    /**
     * The sections in the order to write them: bottom up, so a torch or a door is written after the
     * floor it stands on, then by x and z for a fixed order.
     */
    public List<SectionKey> sectionsBottomUp() {
        List<SectionKey> keys = new ArrayList<>(sections.keySet());
        // SectionKey's own order: y, then x, then z.
        Collections.sort(keys);
        return keys;
    }

    /** A section's 4096 values, for a codec in this package; null if it was never written. */
    int[] sectionArray(SectionKey key) {
        return sections.get(key);
    }

    /** Puts a whole section back, as a codec read it. */
    void putSection(SectionKey key, int[] values) {
        int[] previous = sections.put(key, values);
        if (previous != null) {
            for (int value : previous) {
                if (value != 0) {
                    cells--;
                }
            }
        }
        for (int value : values) {
            if (value != 0) {
                cells++;
            }
        }
    }

    /** Cells in a section: where {@link #visit(SectionKey, int, java.util.function.BooleanSupplier, Visitor)} ends. */
    public static final int SECTION_CELLS = 4096;

    /** Visits one section's touched cells, bottom layer first. */
    public void visit(SectionKey sectionKey, Visitor visitor) {
        visit(sectionKey, 0, () -> false, visitor);
    }

    /**
     * Visits one section's touched cells from index {@code from}, bottom layer first, until {@code stop},
     * which is asked after each cell visited.
     *
     * @return the index to go on from, or {@link #SECTION_CELLS} when the section is done
     */
    public int visit(SectionKey sectionKey, int from, java.util.function.BooleanSupplier stop, Visitor visitor) {
        int[] section = sections.get(sectionKey);
        if (section == null) {
            return SECTION_CELLS;
        }
        int baseX = sectionKey.x << 4;
        int baseY = sectionKey.y << 4;
        int baseZ = sectionKey.z << 4;
        for (int i = from; i < SECTION_CELLS; i++) {
            if (section[i] != 0) {
                visitor.visit(baseX + (i & 15), baseY + (i >> 8), baseZ + ((i >> 4) & 15), section[i]);
                if (stop.getAsBoolean()) {
                    return i + 1;
                }
            }
        }
        return SECTION_CELLS;
    }
}
