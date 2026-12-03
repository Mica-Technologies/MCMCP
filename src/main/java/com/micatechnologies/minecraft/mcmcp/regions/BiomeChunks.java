package com.micatechnologies.minecraft.mcmcp.regions;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The {@code chunks} format of {@code server_get_biomes} (#241): one dominant biome and a mixed flag
 * per chunk, so a job that paints biomes can check a large box in a few bytes a chunk.
 *
 * <p>Every column of a chunk that lies inside the box counts, whatever the step: a chunk's biome array
 * is read whole anyway. A chunk is mixed when its columns in the box hold more than one biome.
 */
public final class BiomeChunks {

    /** A chunk's dominant biome: the most columns, the lower id on a tie; -1 when none is known. */
    public static final class Dominant {
        public final int id;
        public final boolean mixed;
        public final int known;

        Dominant(int id, boolean mixed, int known) {
            this.id = id;
            this.mixed = mixed;
            this.known = known;
        }
    }

    private final int fromX;
    private final int fromZ;
    private final int width;
    private final int depth;
    private final int[] dominant;
    private final boolean[] mixed;
    private final char[] sources;

    /**
     * @param fromX the lowest chunk X
     * @param fromZ the lowest chunk Z of this page
     * @param width chunks along X
     * @param depth rows of chunks in this page
     */
    public BiomeChunks(int fromX, int fromZ, int width, int depth) {
        this.fromX = fromX;
        this.fromZ = fromZ;
        this.width = width;
        this.depth = depth;
        this.dominant = new int[width * depth];
        this.mixed = new boolean[dominant.length];
        this.sources = new char[dominant.length];
        java.util.Arrays.fill(dominant, -1);
        java.util.Arrays.fill(sources, BiomeSurvey.UNKNOWN);
    }

    /**
     * The dominant biome over a chunk's columns {@code minX..maxX}, {@code minZ..maxZ} (0 to 15,
     * inclusive) of its z-major array; -1 entries are not counted.
     */
    public static Dominant dominant(int[] ids, int minX, int maxX, int minZ, int maxZ) {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        int known = 0;
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                int index = (z << 4) | x;
                int id = index < ids.length ? ids[index] : -1;
                if (id >= 0) {
                    counts.merge(id, 1, Integer::sum);
                    known++;
                }
            }
        }
        int best = -1;
        int bestCount = 0;
        for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
            int count = entry.getValue();
            if (count > bestCount || (count == bestCount && entry.getKey() < best)) {
                best = entry.getKey();
                bestCount = count;
            }
        }
        return new Dominant(best, counts.size() > 1, known);
    }

    /** The first {@code count} rows of chunks alone. */
    public BiomeChunks firstRows(int count) {
        BiomeChunks page = new BiomeChunks(fromX, fromZ, width, count);
        System.arraycopy(dominant, 0, page.dominant, 0, page.dominant.length);
        System.arraycopy(mixed, 0, page.mixed, 0, page.mixed.length);
        System.arraycopy(sources, 0, page.sources, 0, page.sources.length);
        return page;
    }

    public int size() {
        return dominant.length;
    }

    /** Chunk X of entry {@code index}. */
    public int chunkX(int index) {
        return fromX + index % width;
    }

    /** Chunk Z of entry {@code index}. */
    public int chunkZ(int index) {
        return fromZ + index / width;
    }

    /** Entry index of chunk ({@code chunkX}, {@code chunkZ}). */
    public int index(int chunkX, int chunkZ) {
        return (chunkZ - fromZ) * width + (chunkX - fromX);
    }

    public boolean known(int index) {
        return dominant[index] >= 0;
    }

    public void set(int index, Dominant found, char source) {
        if (found.id < 0) {
            return;
        }
        dominant[index] = found.id;
        mixed[index] = found.mixed;
        sources[index] = source;
    }

    /** Distinct biome ids found, for the caller to name. */
    public Set<Integer> distinctIds() {
        Set<Integer> found = new HashSet<>();
        for (int id : dominant) {
            if (id >= 0) {
                found.add(id);
            }
        }
        return found;
    }

    /** How many chunks came from each source. */
    public JsonObject sources() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (char source : sources) {
            counts.merge(sourceName(source), 1, Integer::sum);
        }
        JsonObject json = new JsonObject();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            json.addProperty(entry.getKey(), entry.getValue());
        }
        return json;
    }

    private static String sourceName(char source) {
        switch (source) {
            case BiomeSurvey.LOADED:
                return "loaded";
            case BiomeSurvey.UNSAVED:
                return "unsaved";
            case BiomeSurvey.SAVED:
                return "saved";
            case BiomeSurvey.PREDICTED:
                return "predicted";
            default:
                return "unknown";
        }
    }

    /**
     * The chunks as a palette, a flat index array of dominant biomes (rows along X from the lowest Z,
     * -1 unknown), the indexes of the mixed chunks, and one source letter per chunk.
     */
    public JsonObject toJson(Map<Integer, String> names) {
        Map<Integer, Integer> palette = new LinkedHashMap<>();
        JsonArray indexes = new JsonArray();
        JsonArray mixedIndexes = new JsonArray();
        for (int i = 0; i < dominant.length; i++) {
            int id = dominant[i];
            if (id < 0) {
                indexes.add(-1);
                continue;
            }
            Integer at = palette.get(id);
            if (at == null) {
                at = palette.size();
                palette.put(id, at);
            }
            indexes.add(at);
            if (mixed[i]) {
                mixedIndexes.add(i);
            }
        }
        JsonArray paletteJson = new JsonArray();
        for (Integer id : palette.keySet()) {
            String name = names.get(id);
            paletteJson.add(name == null ? "#" + id : name);
        }
        JsonObject json = new JsonObject();
        json.addProperty("chunkX", fromX);
        json.addProperty("chunkZ", fromZ);
        json.addProperty("width", width);
        json.addProperty("depth", depth);
        json.add("palette", paletteJson);
        json.add("dominant", indexes);
        json.add("mixed", mixedIndexes);
        json.addProperty("source", new String(sources));
        return json;
    }
}
