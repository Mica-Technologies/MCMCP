package com.micatechnologies.minecraft.mcmcp.anvil;

import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * One 16 x 16 x 16 section of a chunk as a region file stores it, decoded to a palette of blocks and
 * an index a cell (#260).
 *
 * <p>Two layouts are read, told apart by whether the section has a {@code Palette}:
 * <ul>
 *   <li><b>Vanilla 1.12.2.</b> {@code Blocks}, 4,096 bytes, is the low 8 bits of each cell's block id;
 *       {@code Add}, 2,048 bytes of nibbles and often absent, the next 4; {@code Data}, nibbles, the
 *       meta. Ids stop at 4,095.</li>
 *   <li><b>An id extender's</b> (RoughlyEnoughIDs, JustEnoughIDs). {@code Palette} is an int array of
 *       {@code blockId << 4 | meta}. A cell's index into it is {@code Blocks} as the high 8 bits and
 *       the {@code Data} nibble as the low 4, so a section holds at most 4,096 different states and
 *       an id can be as large as an int allows.</li>
 * </ul>
 * Cells run {@code y << 8 | z << 4 | x}; a nibble for an even cell is the low half of its byte.
 *
 * <p>Either way the result is the same: {@link #states}, each {@code blockId << 4 | meta}, and
 * {@link #cells}, an index into it for each cell. An import maps ids once a palette entry, not once
 * a cell.
 *
 * <p>Pure: no Minecraft class. Lengths are checked, since the file came from outside.
 */
public final class AnvilSection {

    public static final int CELLS = 4096;
    private static final int NIBBLES = 2048;

    /** The different states in the section, each {@code blockId << 4 | meta}. Never empty. */
    public final int[] states;

    /** For each cell, in {@code y << 8 | z << 4 | x} order, its index into {@link #states}. */
    public final char[] cells;

    private AnvilSection(int[] states, char[] cells) {
        this.states = states;
        this.cells = cells;
    }

    public static int blockId(int state) {
        return state >>> 4;
    }

    public static int meta(int state) {
        return state & 15;
    }

    public static int state(int blockId, int meta) {
        return blockId << 4 | meta & 15;
    }

    /** A cell's place in {@link #cells}; x, y and z are 0-15 within the section. */
    public static int index(int x, int y, int z) {
        return y << 8 | z << 4 | x;
    }

    /**
     * Decodes a section.
     *
     * @param palette the section's {@code Palette}, or null for the vanilla layout
     * @param add     the section's {@code Add}, or null; only read in the vanilla layout
     * @throws IllegalArgumentException with a plain reason when an array is the wrong length or a
     *                                  cell points past the palette
     */
    public static AnvilSection decode(byte[] blocks, byte[] data, @Nullable byte[] add, @Nullable int[] palette) {
        if (blocks == null || blocks.length != CELLS) {
            throw new IllegalArgumentException("a section's Blocks is " + (blocks == null ? "missing" : blocks.length
                + " bytes") + ", not " + CELLS);
        }
        if (data == null || data.length != NIBBLES) {
            throw new IllegalArgumentException("a section's Data is " + (data == null ? "missing" : data.length
                + " bytes") + ", not " + NIBBLES);
        }
        char[] cells = new char[CELLS];
        if (palette != null) {
            if (palette.length == 0 || palette.length > CELLS) {
                throw new IllegalArgumentException("a section's Palette has " + palette.length + " entries, not 1 to "
                    + CELLS);
            }
            for (int state : palette) {
                if (state < 0) {
                    throw new IllegalArgumentException("a section's Palette holds a negative state, " + state);
                }
            }
            for (int i = 0; i < CELLS; i++) {
                int index = (blocks[i] & 0xFF) << 4 | nibble(data, i);
                if (index >= palette.length) {
                    throw new IllegalArgumentException("a cell points at palette entry " + index + " of "
                        + palette.length);
                }
                cells[i] = (char) index;
            }
            return new AnvilSection(palette.clone(), cells);
        }
        if (add != null && add.length != NIBBLES) {
            throw new IllegalArgumentException("a section's Add is " + add.length + " bytes, not " + NIBBLES);
        }
        // A vanilla state is 16 bits: 12 of id and 4 of meta. Where each was first met, plus one.
        char[] indexOf = new char[1 << 16];
        int[] states = new int[16];
        int count = 0;
        for (int i = 0; i < CELLS; i++) {
            int id = blocks[i] & 0xFF | (add == null ? 0 : nibble(add, i) << 8);
            int state = id << 4 | nibble(data, i);
            int index = indexOf[state];
            if (index == 0) {
                if (count == states.length) {
                    states = Arrays.copyOf(states, count * 2);
                }
                states[count++] = state;
                index = count;
                indexOf[state] = (char) index;
            }
            cells[i] = (char) (index - 1);
        }
        return new AnvilSection(Arrays.copyOf(states, count), cells);
    }

    private static int nibble(byte[] nibbles, int cell) {
        int value = nibbles[cell >> 1] & 0xFF;
        return (cell & 1) == 0 ? value & 15 : value >> 4;
    }

    /** How many cells hold each of {@link #states}, in the same order. */
    public int[] counts() {
        int[] counts = new int[states.length];
        for (char cell : cells) {
            counts[cell]++;
        }
        return counts;
    }
}
