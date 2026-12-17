package com.micatechnologies.minecraft.mcmcp.anvil;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The numeric ids a save gives its blocks and biomes, by registry name (#260).
 *
 * <p>A region file names nothing: a cell is a number, and which block that number is depends on the
 * mods and the order they registered in when the save was made. Two copies of one pack on different
 * mod builds disagree, and a file written for one and read by the other silently turns one block
 * into another. So a region file travels with the table it was written against, and an import maps
 * every id through names.
 *
 * <p>Pure: no Minecraft class.
 */
public final class IdTable {

    /** The most ids one table may hold: more than any pack has, and a bound on what a file can make us keep. */
    public static final int MAX_ENTRIES = 1 << 20;

    /** The largest id a table may name. An id extender allows block ids well past vanilla's 4,095. */
    public static final int MAX_ID = (1 << 24) - 1;

    private final Map<String, Integer> blocks;
    private final Map<String, Integer> biomes;

    public IdTable(Map<String, Integer> blocks, Map<String, Integer> biomes) {
        this.blocks = Collections.unmodifiableMap(new LinkedHashMap<>(blocks));
        this.biomes = Collections.unmodifiableMap(new LinkedHashMap<>(biomes));
    }

    /** Block ids by registry name. */
    public Map<String, Integer> blocks() {
        return blocks;
    }

    /** Biome ids by registry name; empty when the table has none, and biome ids are then taken as they are. */
    public Map<String, Integer> biomes() {
        return biomes;
    }

    /**
     * Reads a table from JSON: {@code {"blocks": {"mod:name": id}, "biomes": {"mod:name": id}}}, or
     * the flat {@code {"mod:name": id}} of blocks alone.
     *
     * @throws IllegalArgumentException with a message for the caller when it is neither
     */
    public static IdTable parse(JsonObject json) {
        boolean sectioned = isObject(json.get("blocks"));
        if (!sectioned && (json.has("blocks") || json.has("biomes"))) {
            throw new IllegalArgumentException("A registry table's 'blocks' is an object of name to numeric id.");
        }
        Map<String, Integer> blocks = ids(sectioned ? json.getAsJsonObject("blocks") : json, "blocks");
        Map<String, Integer> biomes = sectioned && isObject(json.get("biomes"))
            ? ids(json.getAsJsonObject("biomes"), "biomes") : new HashMap<String, Integer>();
        if (blocks.isEmpty()) {
            throw new IllegalArgumentException("The registry table names no blocks.");
        }
        return new IdTable(blocks, biomes);
    }

    private static boolean isObject(@Nullable JsonElement element) {
        return element != null && element.isJsonObject();
    }

    private static Map<String, Integer> ids(JsonObject json, String what) {
        Map<String, Integer> ids = new LinkedHashMap<>();
        Map<Integer, String> seen = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
            JsonElement value = entry.getValue();
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("In the registry table's " + what + ", '" + entry.getKey()
                    + "' is not a numeric id.");
            }
            double number = value.getAsDouble();
            if (number < 0 || number > MAX_ID || number != Math.rint(number)) {
                throw new IllegalArgumentException("In the registry table's " + what + ", '" + entry.getKey()
                    + "' has the id " + value + ", which is not a whole number from 0 to " + MAX_ID + ".");
            }
            if (ids.size() >= MAX_ENTRIES) {
                throw new IllegalArgumentException("The registry table names more than " + MAX_ENTRIES + " "
                    + what + ".");
            }
            int id = (int) number;
            String other = seen.put(id, entry.getKey());
            if (other != null) {
                // Two names for one number: whichever was meant, half the cells with it would be wrong.
                throw new IllegalArgumentException("In the registry table's " + what + ", '" + other + "' and '"
                    + entry.getKey() + "' both have the id " + id + ".");
            }
            ids.put(entry.getKey(), id);
        }
        return ids;
    }
}
