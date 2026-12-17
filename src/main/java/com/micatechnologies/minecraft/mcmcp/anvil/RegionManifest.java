package com.micatechnologies.minecraft.mcmcp.anvil;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.Nullable;

/**
 * {@code manifest.json} beside a set of region files (#260): an export's, or an import's backup.
 *
 * <pre>{"dimension": 0, "chunks": {"x,z": {"digest": "...", "inhabitedTime": 0, "lastUpdate": 0}}}</pre>
 *
 * A backup adds who made it and when, and lists in {@code created} the chunks the import made where
 * there were none: a restore cannot take those away, and says so.
 *
 * <p>Pure: JSON in and out.
 */
public final class RegionManifest {

    /** One chunk's line. */
    public static final class Entry {
        @Nullable
        public final String digest;
        public final long inhabitedTime;
        public final long lastUpdate;

        public Entry(@Nullable String digest, long inhabitedTime, long lastUpdate) {
            this.digest = digest;
            this.inhabitedTime = inhabitedTime;
            this.lastUpdate = lastUpdate;
        }
    }

    public int dimension;
    /** By {@link #key}. */
    public final Map<String, Entry> chunks = new TreeMap<>();
    /** For a backup: chunks the import created, by {@link #key}. */
    public final java.util.Set<String> created = new java.util.TreeSet<>();
    /** Anything else the file carries (a backup's id, by, at), kept as it is. */
    public final JsonObject meta = new JsonObject();

    /** A chunk's key: {@code "x,z"}. */
    public static String key(int x, int z) {
        return x + "," + z;
    }

    /** A key's chunk, or null when it is not one. */
    @Nullable
    public static int[] parseKey(String key) {
        int comma = key.indexOf(',');
        if (comma <= 0 || comma == key.length() - 1) {
            return null;
        }
        try {
            return new int[] {Integer.parseInt(key.substring(0, comma).trim()),
                Integer.parseInt(key.substring(comma + 1).trim())};
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Reads a manifest.
     *
     * @throws IllegalArgumentException when it is not one
     */
    public static RegionManifest parse(JsonObject json) {
        RegionManifest manifest = new RegionManifest();
        manifest.dimension = Json.getInt(json, "dimension", 0);
        JsonObject chunks = Json.getObject(json, "chunks");
        if (chunks == null) {
            throw new IllegalArgumentException("A region manifest has a 'chunks' object of \"x,z\" to its digest.");
        }
        for (Map.Entry<String, JsonElement> entry : chunks.entrySet()) {
            if (parseKey(entry.getKey()) == null || !entry.getValue().isJsonObject()) {
                throw new IllegalArgumentException("In the manifest's chunks, '" + entry.getKey() + "' is not \"x,z\" "
                    + "with an object.");
            }
            JsonObject line = entry.getValue().getAsJsonObject();
            manifest.chunks.put(entry.getKey(), new Entry(Json.getString(line, "digest", null),
                Json.getLong(line, "inhabitedTime", 0L), Json.getLong(line, "lastUpdate", 0L)));
        }
        JsonArray created = Json.getArray(json, "created");
        if (created != null) {
            for (JsonElement element : created) {
                if (element.isJsonPrimitive() && parseKey(element.getAsString()) != null) {
                    manifest.created.add(element.getAsString());
                }
            }
        }
        for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
            if (!"chunks".equals(entry.getKey()) && !"created".equals(entry.getKey())
                && !"dimension".equals(entry.getKey())) {
                manifest.meta.add(entry.getKey(), entry.getValue());
            }
        }
        return manifest;
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : meta.entrySet()) {
            json.add(entry.getKey(), entry.getValue());
        }
        json.addProperty("dimension", dimension);
        JsonObject lines = new JsonObject();
        for (Map.Entry<String, Entry> entry : chunks.entrySet()) {
            JsonObject line = new JsonObject();
            if (entry.getValue().digest != null) {
                line.addProperty("digest", entry.getValue().digest);
            }
            line.addProperty("inhabitedTime", entry.getValue().inhabitedTime);
            line.addProperty("lastUpdate", entry.getValue().lastUpdate);
            lines.add(entry.getKey(), line);
        }
        json.add("chunks", lines);
        if (!created.isEmpty()) {
            json.add("created", Json.arrayOfStrings(created));
        }
        return json;
    }

    /**
     * The block bounds of every chunk listed, {@code {minX, minZ, maxX, maxZ}}, or null when none is.
     */
    @Nullable
    public int[] blockBounds() {
        int[] bounds = null;
        for (String key : chunks.keySet()) {
            int[] chunk = parseKey(key);
            if (chunk == null) {
                continue;
            }
            if (bounds == null) {
                bounds = new int[] {chunk[0], chunk[1], chunk[0], chunk[1]};
            }
            bounds[0] = Math.min(bounds[0], chunk[0]);
            bounds[1] = Math.min(bounds[1], chunk[1]);
            bounds[2] = Math.max(bounds[2], chunk[0]);
            bounds[3] = Math.max(bounds[3], chunk[1]);
        }
        if (bounds == null) {
            return null;
        }
        return new int[] {bounds[0] * 16, bounds[1] * 16, bounds[2] * 16 + 15, bounds[3] * 16 + 15};
    }
}
