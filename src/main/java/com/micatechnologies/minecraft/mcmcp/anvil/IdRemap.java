package com.micatechnologies.minecraft.mcmcp.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One registry's ids in a source save, mapped to this server's by name (#260).
 *
 * <p>Built once an import: every name in the source's table is looked up on the server. A name the
 * server does not have is not an error by itself, since a table lists every block of its pack and a
 * terrain file uses a few dozen. It becomes one when a cell uses it: {@link #map} then records the
 * id, and the import refuses with the names in {@link #missing} before anything is written.
 *
 * <p>Pure: no Minecraft class. Not thread-safe; a worker builds what it needs and hands it over.
 */
public final class IdRemap {

    /** Looks a registry name up on this server: its numeric id, or -1 when the server has none by that name. */
    public interface Target {

        int idOf(String name);
    }

    /** {@link #map}'s answer for an id that cannot be mapped. */
    public static final int UNMAPPED = -1;

    private static final int UNNAMED = -2;

    /** By source id: the server's id, {@link #UNMAPPED} for a name the server lacks, {@link #UNNAMED} for no name. */
    private final int[] bySource;
    private final String[] names;
    private final String what;
    private final boolean identity;
    /** Source ids met that could not be mapped, with the name the table gives them or null. */
    private final TreeMap<Integer, String> missing = new TreeMap<>();
    private int changed;

    /**
     * @param what   "block" or "biome", for messages
     * @param source the source save's ids by name; empty for no table, where every id is taken as it is
     */
    public IdRemap(String what, Map<String, Integer> source, Target target) {
        this.what = what;
        this.identity = source.isEmpty();
        int top = -1;
        for (int id : source.values()) {
            top = Math.max(top, id);
        }
        bySource = new int[top + 1];
        names = new String[top + 1];
        java.util.Arrays.fill(bySource, UNNAMED);
        for (Map.Entry<String, Integer> entry : source.entrySet()) {
            int mapped = target.idOf(entry.getKey());
            bySource[entry.getValue()] = mapped < 0 ? UNMAPPED : mapped;
            names[entry.getValue()] = entry.getKey();
            if (mapped >= 0 && mapped != entry.getValue()) {
                changed++;
            }
        }
    }

    /** Whether there is no table, so ids pass through unchanged. */
    public boolean isIdentity() {
        return identity;
    }

    /** How many names have a different id on this server than in the source: 0 when the two agree. */
    public int changed() {
        return changed;
    }

    /**
     * This server's id for a source id, or {@link #UNMAPPED}, which is also recorded for
     * {@link #missing}.
     */
    public int map(int sourceId) {
        if (identity) {
            return sourceId;
        }
        if (sourceId < 0 || sourceId >= bySource.length || bySource[sourceId] == UNNAMED) {
            missing.put(sourceId, null);
            return UNMAPPED;
        }
        int mapped = bySource[sourceId];
        if (mapped == UNMAPPED) {
            missing.put(sourceId, names[sourceId]);
        }
        return mapped;
    }

    /** Whether every id asked for so far could be mapped. */
    public boolean complete() {
        return missing.isEmpty();
    }

    /**
     * The ids that could not be mapped, for the refusal: {@code "csm:airportlight (id 4337)"} for a
     * name this server lacks, {@code "id 5000 (not in the registry table)"} for an id the table does
     * not name. At most {@code limit}.
     */
    public List<String> missing(int limit) {
        List<String> listed = new ArrayList<>();
        for (Map.Entry<Integer, String> entry : missing.entrySet()) {
            if (listed.size() >= limit) {
                break;
            }
            listed.add(entry.getValue() == null ? "id " + entry.getKey() + " (not in the registry table)"
                : entry.getValue() + " (id " + entry.getKey() + ")");
        }
        return Collections.unmodifiableList(listed);
    }

    public int missingCount() {
        return missing.size();
    }

    /** "block" or "biome". */
    public String what() {
        return what;
    }
}
