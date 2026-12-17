package com.micatechnologies.minecraft.mcmcp.anvil;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The counts of one region import or regeneration (#260), and the one compact summary built from
 * them: a 100-region job should read in a line, so every list here is capped and every count exact.
 *
 * <p>Pure.
 */
public final class ImportTally {

    /** What a chunk is, compared with what the world holds there. */
    public enum Kind {
        /** The same blocks, biomes and tile entities: nothing to write. */
        UNCHANGED,
        /** Different: the import replaces it. */
        CHANGED,
        /** Never generated: the import creates it. */
        NEW
    }

    /** The most chunks any list in a result names. */
    public static final int MAX_LISTED = 64;
    /** The most entries a top list (blocks by mod, tile-entity ids) holds. */
    public static final int MAX_TOP = 20;

    /** Classifies a chunk by its digest against the world's, or as new when the world has none. */
    public static Kind classify(boolean generated, @Nullable String live, String source) {
        if (!generated) {
            return Kind.NEW;
        }
        return source.equals(live) ? Kind.UNCHANGED : Kind.CHANGED;
    }

    public int inFile;
    public int selected;
    public int changed;
    public int created;
    public int unchanged;
    public int keptNonNatural;
    public int malformed;
    public int changedSinceExport;
    public int replaced;
    public int pending;
    public int failed;
    public int notGenerated;
    public long entitiesIgnored;
    public long tileEntitiesLost;
    public long tileEntitiesIncoming;
    public long tileEntitiesRemoved;
    public long tileEntitiesAdded;
    public int badStates;
    public int verifyChecked;
    public int verifyMismatched;

    public final Map<String, Long> blocksByMod = new HashMap<>();
    public final Map<String, Long> nonNatural = new HashMap<>();
    public final Map<String, Long> lostIds = new HashMap<>();
    public final java.util.Set<String> unknownTileEntityIds = new java.util.TreeSet<>();
    public final JsonArray kept = new JsonArray();
    public final JsonArray malformedChunks = new JsonArray();
    public final JsonArray pendingChunks = new JsonArray();
    public final JsonArray failedChunks = new JsonArray();
    public final JsonArray mismatchedChunks = new JsonArray();
    public final JsonArray changedSinceExportChunks = new JsonArray();
    public final List<String> notes = new ArrayList<>();

    public static void add(Map<String, Long> counts, String key, long by) {
        counts.merge(key, by, Long::sum);
    }

    /** The mod id of a registry name: what is before its colon. */
    public static String modOf(String name) {
        int colon = name.indexOf(':');
        return colon < 0 ? "minecraft" : name.substring(0, colon);
    }

    public static JsonArray chunk(int x, int z) {
        JsonArray chunk = new JsonArray();
        chunk.add(x);
        chunk.add(z);
        return chunk;
    }

    /** Adds a chunk with a note to a capped list. */
    public static void list(JsonArray into, int x, int z, @Nullable String key, @Nullable Object value) {
        if (into.size() >= MAX_LISTED) {
            return;
        }
        JsonObject item = new JsonObject();
        item.add("chunk", chunk(x, z));
        if (key != null && value instanceof String) {
            item.addProperty(key, (String) value);
        }
        else if (key != null && value instanceof Collection) {
            JsonArray names = new JsonArray();
            for (Object name : (Collection<?>) value) {
                names.add(String.valueOf(name));
            }
            item.add(key, names);
        }
        into.add(item);
    }

    /** The largest {@code limit} entries, largest first, as an object. */
    public static JsonObject top(Map<String, Long> counts, int limit) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> b.getValue().compareTo(a.getValue()) != 0 ? b.getValue().compareTo(a.getValue())
            : a.getKey().compareTo(b.getKey()));
        JsonObject json = new JsonObject();
        for (int i = 0; i < entries.size() && i < limit; i++) {
            json.addProperty(entries.get(i).getKey(), entries.get(i).getValue());
        }
        return json;
    }

    /** A dry run's report: what an apply would do. */
    public JsonObject dryRun(int[] region, int dimension, boolean biomeTable, int changedIds, long millis) {
        JsonObject json = head(region, "dryRun", dimension);
        JsonObject chunks = new JsonObject();
        chunks.addProperty("inFile", inFile);
        chunks.addProperty("selected", selected);
        chunks.addProperty("changed", changed);
        chunks.addProperty("new", created);
        chunks.addProperty("unchanged", unchanged);
        chunks.addProperty("keptNonNatural", keptNonNatural);
        chunks.addProperty("malformed", malformed);
        if (changedSinceExport > 0) {
            chunks.addProperty("changedSinceExport", changedSinceExport);
        }
        if (notGenerated > 0) {
            chunks.addProperty("notGenerated", notGenerated);
        }
        json.add("chunks", chunks);
        json.add("blocksByMod", top(blocksByMod, MAX_TOP));
        JsonObject tiles = new JsonObject();
        tiles.addProperty("lost", tileEntitiesLost);
        if (!lostIds.isEmpty()) {
            tiles.add("lostIds", top(lostIds, MAX_TOP));
        }
        tiles.addProperty("incoming", tileEntitiesIncoming);
        if (!unknownTileEntityIds.isEmpty()) {
            tiles.add("unknownIds", Json.arrayOfStrings(capped(unknownTileEntityIds)));
        }
        json.add("tileEntities", tiles);
        JsonObject remap = new JsonObject();
        remap.addProperty("changedIds", changedIds);
        remap.addProperty("biomes", biomeTable ? "table" : "asIs");
        if (badStates > 0) {
            remap.addProperty("badStates", badStates);
        }
        json.add("remap", remap);
        if (entitiesIgnored > 0) {
            json.addProperty("entitiesIgnored", entitiesIgnored);
        }
        lists(json);
        json.addProperty("ms", millis);
        return json;
    }

    /** An apply's one summary. */
    public JsonObject apply(int[] region, int dimension, @Nullable JsonObject backup, boolean verified, long millis) {
        JsonObject json = head(region, "apply", dimension);
        JsonObject chunks = new JsonObject();
        chunks.addProperty("selected", selected);
        chunks.addProperty("replaced", replaced);
        chunks.addProperty("created", created);
        chunks.addProperty("unchanged", unchanged);
        chunks.addProperty("keptNonNatural", keptNonNatural);
        chunks.addProperty("pending", pending);
        chunks.addProperty("failed", failed);
        if (malformed > 0) {
            chunks.addProperty("malformed", malformed);
        }
        if (changedSinceExport > 0) {
            chunks.addProperty("changedSinceExport", changedSinceExport);
        }
        if (notGenerated > 0) {
            chunks.addProperty("notGenerated", notGenerated);
        }
        json.add("chunks", chunks);
        if (pendingChunks.size() > 0) {
            json.add("pendingChunks", pendingChunks);
        }
        JsonObject tiles = new JsonObject();
        tiles.addProperty("removed", tileEntitiesRemoved);
        tiles.addProperty("added", tileEntitiesAdded);
        json.add("tileEntities", tiles);
        json.addProperty("entitiesIgnored", entitiesIgnored);
        if (backup != null) {
            json.add("backup", backup);
        }
        if (verified) {
            JsonObject verify = new JsonObject();
            verify.addProperty("checked", verifyChecked);
            verify.addProperty("mismatched", verifyMismatched);
            json.add("verify", verify);
        }
        lists(json);
        json.addProperty("ms", millis);
        return json;
    }

    private static JsonObject head(int[] region, String mode, int dimension) {
        JsonObject json = new JsonObject();
        if (region != null) {
            json.add("region", chunk(region[0], region[1]));
        }
        json.addProperty("mode", mode);
        json.addProperty("dimension", dimension);
        return json;
    }

    private void lists(JsonObject json) {
        if (kept.size() > 0) {
            json.add("keptChunks", kept);
            json.add("nonNaturalBlocks", top(nonNatural, MAX_TOP));
        }
        if (malformedChunks.size() > 0) {
            json.add("malformedChunks", malformedChunks);
        }
        if (changedSinceExportChunks.size() > 0) {
            json.add("changedSinceExportChunks", changedSinceExportChunks);
        }
        if (failedChunks.size() > 0) {
            json.add("failedChunks", failedChunks);
        }
        if (mismatchedChunks.size() > 0) {
            json.add("mismatchedChunks", mismatchedChunks);
        }
        if (!notes.isEmpty()) {
            json.add("notes", Json.arrayOfStrings(notes));
        }
    }

    private static List<String> capped(Collection<String> names) {
        List<String> list = new ArrayList<>();
        for (String name : names) {
            if (list.size() >= MAX_TOP) {
                break;
            }
            list.add(name);
        }
        return list;
    }
}
