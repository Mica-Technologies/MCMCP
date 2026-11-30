package com.micatechnologies.minecraft.mcmcp.jobs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.regions.PackedIndices;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stitches a surface job's pages, one surface read per tile, into one surface over the whole box
 * (#230): a district-sized survey as one file, with one palette, rather than 240 calls' worth of
 * replies to fit back together.
 *
 * <p>Pure: pages in, the merged surface out, in the shape a single surface read returns.
 */
public final class SurfaceMerge {

    private SurfaceMerge() {
    }

    /**
     * @param pages each {@code {region: {x, z, toX, toZ}, result: <a surface read>}}
     * @throws IllegalArgumentException when a page is not a surface read
     */
    public static JsonObject merge(List<JsonObject> pages) {
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        if (pages.isEmpty()) {
            throw new IllegalArgumentException("no pages to merge");
        }
        for (JsonObject page : pages) {
            JsonObject result = Json.getObjectOrEmpty(page, "result");
            JsonObject origin = Json.getObjectOrEmpty(result, "origin");
            int x = Json.getInt(origin, "x", 0);
            int z = Json.getInt(origin, "z", 0);
            minX = Math.min(minX, x);
            minZ = Math.min(minZ, z);
            maxX = Math.max(maxX, x + Json.getInt(result, "sizeX", 0) - 1);
            maxZ = Math.max(maxZ, z + Json.getInt(result, "sizeZ", 0) - 1);
        }
        int sizeX = maxX - minX + 1;
        int sizeZ = maxZ - minZ + 1;
        long columns = (long) sizeX * sizeZ;
        if (columns > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("the pages cover too many columns to merge");
        }
        int[] indices = new int[(int) columns];
        int[] heights = new int[(int) columns];
        // A column no page covered: none in range, as a read reports it.
        Arrays.fill(heights, -1);
        Map<String, Integer> palette = new LinkedHashMap<>();
        Arrays.fill(indices, indexOf(palette, "minecraft:air"));
        int y = Integer.MAX_VALUE;
        for (JsonObject page : pages) {
            JsonObject result = Json.getObjectOrEmpty(page, "result");
            if (!"surface".equals(Json.getString(result, "mode", null))) {
                throw new IllegalArgumentException("a page is not a surface read");
            }
            JsonObject origin = Json.getObjectOrEmpty(result, "origin");
            int ox = Json.getInt(origin, "x", 0);
            int oz = Json.getInt(origin, "z", 0);
            y = Math.min(y, Json.getInt(origin, "y", 0));
            int px = Json.getInt(result, "sizeX", 0);
            int pz = Json.getInt(result, "sizeZ", 0);
            int count = px * pz;
            int[] pageIndices = PackedIndices.decode(Json.getString(result, "indices", ""), count);
            int[] pageHeights = PackedIndices.decode(Json.getString(result, "heights", ""), count);
            JsonArray pagePalette = Json.getArray(result, "palette");
            String[] names = new String[pagePalette == null ? 0 : pagePalette.size()];
            if (pagePalette != null) {
                for (JsonElement element : pagePalette) {
                    JsonObject entry = element.getAsJsonObject();
                    int index = Json.getInt(entry, "index", 0);
                    if (index >= 0 && index < names.length) {
                        names[index] = Json.getString(entry, "block", "unknown");
                    }
                }
            }
            for (int dz = 0; dz < pz; dz++) {
                for (int dx = 0; dx < px; dx++) {
                    int from = dx + px * dz;
                    int to = (ox - minX + dx) + sizeX * (oz - minZ + dz);
                    int local = pageIndices[from];
                    String name = local >= 0 && local < names.length && names[local] != null ? names[local] : "unknown";
                    indices[to] = indexOf(palette, name);
                    heights[to] = pageHeights[from];
                }
            }
        }
        int[] counts = new int[palette.size()];
        for (int index : indices) {
            counts[index]++;
        }
        JsonArray paletteJson = new JsonArray();
        for (Map.Entry<String, Integer> entry : palette.entrySet()) {
            int count = counts[entry.getValue()];
            if (count == 0) {
                // Air that every column had something over: listed by nobody, so left out.
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("index", entry.getValue());
            item.addProperty("block", entry.getKey());
            item.addProperty("count", count);
            paletteJson.add(item);
        }
        JsonObject json = new JsonObject();
        json.addProperty("mode", "surface");
        JsonObject origin = new JsonObject();
        origin.addProperty("x", minX);
        origin.addProperty("y", y == Integer.MAX_VALUE ? 0 : y);
        origin.addProperty("z", minZ);
        json.add("origin", origin);
        json.addProperty("sizeX", sizeX);
        json.addProperty("sizeZ", sizeZ);
        json.add("palette", paletteJson);
        json.addProperty("encoding", PackedIndices.ENCODING);
        json.addProperty("count", indices.length);
        json.addProperty("indexOrder", "index = dx + sizeX * dz; one entry per column");
        json.addProperty("indices", PackedIndices.encode(indices));
        json.addProperty("heights", PackedIndices.encode(heights));
        json.addProperty("heightsNote", "the y of each column's top block; -1 when the column has none in range, "
            + "-2 when its chunk is not loaded");
        return json;
    }

    private static int indexOf(Map<String, Integer> palette, String name) {
        Integer index = palette.get(name);
        if (index == null) {
            index = palette.size();
            palette.put(name, index);
        }
        return index;
    }

}
