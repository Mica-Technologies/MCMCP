package com.micatechnologies.minecraft.mcmcp.regions;

import javax.annotation.Nullable;

/**
 * The y a world's blocks can have, both ends included (#248).
 *
 * <p>Vanilla's is 0 to 255. A Cubic Chunks world's runs from its own bottom to its own top, a billion
 * blocks either way by default, so no tool may take 0-255 for granted: a read clamped there saw nothing
 * above or below it, and a write there was refused. Every tool asks its world for its range instead
 * ({@code tools/WorldHeight}) and clamps or refuses against that.
 *
 * <p>Pure: no Minecraft class.
 */
public final class YRange {

    /** A vanilla world's: sixteen sections of sixteen. */
    public static final YRange VANILLA = new YRange(0, 255);

    /**
     * The y a cell keeps when it is packed into one long as {@code BlockPos.toLong} packs it, in 12 bits:
     * how undo points, targets and a write's own bookkeeping key cells. A write outside it would share a
     * key with a cell 4,096 blocks away, so writes are held to it ({@link #writable}). Reads are not.
     */
    public static final YRange PACKED = new YRange(-2048, 2047);

    public final int min;
    public final int max;

    public YRange(int min, int max) {
        if (max < min) {
            throw new IllegalArgumentException("A y range runs upward: " + min + " to " + max);
        }
        this.min = min;
        this.max = max;
    }

    public boolean contains(long y) {
        return y >= min && y <= max;
    }

    /** {@code y} moved into the range. */
    public int clamp(long y) {
        return (int) Math.max(min, Math.min(max, y));
    }

    /**
     * The part of this range a write may reach: all of it in vanilla, and in a taller world the part
     * inside {@link #PACKED}.
     */
    public YRange writable() {
        int low = Math.max(min, PACKED.min);
        int high = Math.min(max, PACKED.max);
        if (low == min && high == max) {
            return this;
        }
        return low > high ? new YRange(PACKED.min, PACKED.min) : new YRange(low, high);
    }

    /** Whether this is vanilla's 0 to 255, which is how most worlds are and what messages may assume. */
    public boolean isVanilla() {
        return min == 0 && max == 255;
    }

    /** The lowest and highest 16-block section, as {@code y >> 4} gives them. */
    public int minSection() {
        return min >> 4;
    }

    public int maxSection() {
        return max >> 4;
    }

    /** How many y there are, in {@code long}: a cubic world's is more than an {@code int} holds. */
    public long height() {
        return (long) max - min + 1L;
    }

    /** For messages: "0-255", "-1073741824 to 1073741823". */
    public String describe() {
        return min < 0 ? min + " to " + max : min + "-" + max;
    }

    /** Why {@code y} is not a block's in this world, or null when it is one. */
    @Nullable
    public String refusal(String what, long y) {
        return contains(y) ? null : what + " is at y=" + y + "; this world's blocks are at y " + describe() + ".";
    }

    /**
     * The part of {@code from}-{@code to} (either order) inside the range, as {min, max}, or null when
     * none of it is.
     */
    @Nullable
    public int[] overlap(long from, long to) {
        long low = Math.max(min, Math.min(from, to));
        long high = Math.min(max, Math.max(from, to));
        return low > high ? null : new int[] {(int) low, (int) high};
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof YRange && ((YRange) other).min == min && ((YRange) other).max == max;
    }

    @Override
    public int hashCode() {
        return 31 * min + max;
    }

    @Override
    public String toString() {
        return describe();
    }
}
