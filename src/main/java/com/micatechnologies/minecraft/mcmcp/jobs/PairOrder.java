package com.micatechnologies.minecraft.mcmcp.jobs;

import com.micatechnologies.minecraft.mcmcp.regions.CellKey;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * Cuts a list of cells into pieces without parting the two halves of a door, a bed or a tall plant (#271).
 * A half written in one call without the other gets a made-up partner, and loses what only the other
 * half stores.
 *
 * <p>Pure: where a cell's other half is comes from whoever knows the blocks.
 */
final class PairOrder {

    private PairOrder() {
    }

    /**
     * The cells' indices in pieces of at most {@code most} (at least 2, so that a pair fits). Order is kept,
     * but for a second half moved up to stand right behind its first when a cut would fall between them.
     *
     * @param at      each cell's position
     * @param partner each cell's other half's position, or null for a block of one cell
     */
    static List<int[]> pieces(CellKey[] at, CellKey[] partner, int most) {
        int limit = Math.max(2, most);
        // Where each half is. A position named twice is written twice, in order, so nothing there moves.
        Map<CellKey, Integer> where = new HashMap<>();
        for (int i = 0; i < at.length; i++) {
            if (partner[i] != null) {
                where.put(at[i], i);
            }
        }
        if (!where.isEmpty()) {
            Map<CellKey, Integer> seen = new HashMap<>();
            for (CellKey cell : at) {
                if (where.containsKey(cell)) {
                    seen.merge(cell, 1, Integer::sum);
                }
            }
            for (Map.Entry<CellKey, Integer> entry : seen.entrySet()) {
                if (entry.getValue() > 1) {
                    where.remove(entry.getKey());
                }
            }
        }
        List<int[]> pieces = new ArrayList<>();
        BitSet placed = new BitSet(at.length);
        int[] piece = new int[Math.min(limit, Math.max(1, at.length))];
        int size = 0;
        for (int i = 0; i < at.length; i++) {
            if (placed.get(i)) {
                continue;
            }
            int other = other(i, at, partner, where);
            int needs = other >= 0 && !placed.get(other) ? 2 : 1;
            if (size + needs > limit) {
                pieces.add(java.util.Arrays.copyOf(piece, size));
                size = 0;
            }
            piece[size++] = i;
            placed.set(i);
            if (needs == 2) {
                piece[size++] = other;
                placed.set(other);
            }
        }
        if (size > 0 || pieces.isEmpty()) {
            pieces.add(java.util.Arrays.copyOf(piece, size));
        }
        return pieces;
    }

    /** The index of cell {@code i}'s other half, when each names the other; -1 for none. */
    private static int other(int i, CellKey[] at, CellKey[] partner, Map<CellKey, Integer> where) {
        if (partner[i] == null || !where.containsKey(at[i])) {
            return -1;
        }
        Integer other = where.get(partner[i]);
        return other != null && other != i && at[i].equals(partner[other]) ? other : -1;
    }

    /** Whether two cells are the halves of one block. */
    static boolean areHalves(@Nullable CellKey a, @Nullable CellKey aPartner, @Nullable CellKey b,
                             @Nullable CellKey bPartner) {
        return a != null && b != null && a.equals(bPartner) && b.equals(aPartner);
    }
}
