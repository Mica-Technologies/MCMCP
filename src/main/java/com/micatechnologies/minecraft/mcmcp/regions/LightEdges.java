package com.micatechnologies.minecraft.mcmcp.regions;

import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The cells one call wrote whose light the world did not spread, because a chunk within 16 blocks of them
 * was not loaded (#266). Vanilla skips the light update of such a cell without a word, and nothing makes
 * it up later: a street light a block from a chunk border lit its own side only, for good.
 *
 * <p>Carried by the call's context. {@link #enter} makes it the current one for the length of a
 * game-thread task, which is how the one place every block write goes through knows whose it is.
 *
 * <p>Pure: no Minecraft class.
 */
public final class LightEdges {

    /** Most cells one call keeps; past it they are only counted. */
    static final int MAX_CELLS = 65_536;

    private static final ThreadLocal<LightEdges> CURRENT = new ThreadLocal<>();

    private final Map<Integer, Set<CellKey>> cells = new LinkedHashMap<>();
    private int kept;
    private long notKept;

    /** Makes {@code edges} the current one on this thread; returns what was, for {@link #exit}. */
    @Nullable
    public static LightEdges enter(LightEdges edges) {
        LightEdges before = CURRENT.get();
        CURRENT.set(edges);
        return before;
    }

    public static void exit(@Nullable LightEdges before) {
        if (before == null) {
            CURRENT.remove();
        }
        else {
            CURRENT.set(before);
        }
    }

    /** The collector of the call whose task is running on this thread, or null. */
    @Nullable
    public static LightEdges current() {
        return CURRENT.get();
    }

    public synchronized void add(int dimension, int x, int y, int z) {
        Set<CellKey> there = cells.computeIfAbsent(dimension, key -> new LinkedHashSet<>());
        CellKey cell = CellKey.of(x, y, z);
        if (kept >= MAX_CELLS) {
            if (!there.contains(cell)) {
                notKept++;
            }
        }
        else if (there.add(cell)) {
            kept++;
        }
    }

    /** Takes a cell back: a later write to it was lit in full. */
    public synchronized void remove(int dimension, int x, int y, int z) {
        Set<CellKey> there = cells.get(dimension);
        if (there != null && there.remove(CellKey.of(x, y, z))) {
            kept--;
        }
    }

    public synchronized boolean isEmpty() {
        return kept == 0 && notKept == 0L;
    }

    /** Everything gathered, by dimension, leaving this empty. */
    public synchronized Map<Integer, List<CellKey>> take() {
        Map<Integer, List<CellKey>> taken = new LinkedHashMap<>();
        for (Map.Entry<Integer, Set<CellKey>> entry : cells.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                taken.put(entry.getKey(), new ArrayList<>(entry.getValue()));
            }
        }
        cells.clear();
        kept = 0;
        return taken;
    }

    /** Cells past {@link #MAX_CELLS} since this was last called. */
    public synchronized long takeNotKept() {
        long count = notKept;
        notKept = 0L;
        return count;
    }

    // ------------------------------------------------------------------
    // Groups
    // ------------------------------------------------------------------

    /** Cells to light together, and every chunk that must be loaded for it, as {@link ChunkKeys}. */
    public static final class Group {
        public final List<CellKey> cells = new ArrayList<>();
        public final Set<Long> chunks = new LinkedHashSet<>();
    }

    /** The chunks within 16 blocks of a cell: what vanilla wants loaded to update its light. */
    static Collection<Long> chunksRound(CellKey cell) {
        return ChunkKeys.box(cell.x - 16, cell.z - 16, cell.x + 16, cell.z + 16);
    }

    /**
     * Cuts the cells into groups whose chunks number at most {@code room}, neighbours together so that a
     * row of street lights loads each chunk once. A cell whose own chunks are over {@code room} is a
     * group by itself, for whoever loads it to refuse.
     */
    public static List<Group> groups(Collection<CellKey> cells, int room) {
        // Tile by tile (4 chunks a side), then chunk by chunk: cells next to each other come together.
        List<CellKey> sorted = new ArrayList<>(cells);
        sorted.sort((a, b) -> {
            int c = Integer.compare(a.x >> 6, b.x >> 6);
            c = c != 0 ? c : Integer.compare(a.z >> 6, b.z >> 6);
            c = c != 0 ? c : Integer.compare(a.x >> 4, b.x >> 4);
            c = c != 0 ? c : Integer.compare(a.z >> 4, b.z >> 4);
            return c != 0 ? c : a.compareTo(b);
        });
        List<Group> groups = new ArrayList<>();
        Group group = null;
        for (CellKey cell : sorted) {
            Collection<Long> needs = chunksRound(cell);
            if (group != null) {
                int more = 0;
                for (long chunk : needs) {
                    if (!group.chunks.contains(chunk)) {
                        more++;
                    }
                }
                if (group.chunks.size() + more > room) {
                    group = null;
                }
            }
            if (group == null) {
                group = new Group();
                groups.add(group);
            }
            group.cells.add(cell);
            group.chunks.addAll(needs);
        }
        return groups;
    }
}
