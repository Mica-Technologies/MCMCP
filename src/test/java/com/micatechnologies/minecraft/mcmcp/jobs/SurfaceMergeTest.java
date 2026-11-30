package com.micatechnologies.minecraft.mcmcp.jobs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.regions.PackedIndices;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A surface job's tiles stitched into one surface over the whole box (#230). */
class SurfaceMergeTest {

    /** A page as a surface read returns it: a 2 x 2 tile at (x, z), with its own palette order. */
    private static JsonObject page(int x, int z, String[] palette, int[] indices, int[] heights) {
        JsonObject result = new JsonObject();
        result.addProperty("mode", "surface");
        JsonObject origin = new JsonObject();
        origin.addProperty("x", x);
        origin.addProperty("y", 40);
        origin.addProperty("z", z);
        result.add("origin", origin);
        result.addProperty("sizeX", 2);
        result.addProperty("sizeZ", 2);
        JsonArray entries = new JsonArray();
        for (int i = 0; i < palette.length; i++) {
            JsonObject entry = new JsonObject();
            entry.addProperty("index", i);
            entry.addProperty("block", palette[i]);
            entries.add(entry);
        }
        result.add("palette", entries);
        result.addProperty("indices", PackedIndices.encode(indices));
        result.addProperty("heights", PackedIndices.encode(heights));
        JsonObject page = new JsonObject();
        page.add("result", result);
        return page;
    }

    @Test
    void tilesWithTheirOwnPalettesBecomeOneSurfaceWithOnePalette() {
        List<JsonObject> pages = Arrays.asList(
            page(100, 200, new String[] {"minecraft:grass", "minecraft:stone"}, new int[] {0, 0, 1, 0},
                new int[] {64, 64, 70, 65}),
            // The next tile east, whose palette lists the same blocks the other way round.
            page(102, 200, new String[] {"minecraft:stone", "minecraft:grass"}, new int[] {0, 1, 1, 1},
                new int[] {71, 66, 66, 67}));
        JsonObject merged = SurfaceMerge.merge(pages);

        assertEquals(4, merged.get("sizeX").getAsInt());
        assertEquals(2, merged.get("sizeZ").getAsInt());
        assertEquals(100, merged.getAsJsonObject("origin").get("x").getAsInt());
        Map<Integer, String> names = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (com.google.gson.JsonElement element : merged.getAsJsonArray("palette")) {
            JsonObject entry = element.getAsJsonObject();
            names.put(entry.get("index").getAsInt(), entry.get("block").getAsString());
            counts.put(entry.get("block").getAsString(), entry.get("count").getAsInt());
        }
        int[] indices = PackedIndices.decode(merged.get("indices").getAsString(), 8);
        String[] blocks = new String[8];
        for (int i = 0; i < 8; i++) {
            blocks[i] = names.get(indices[i]);
        }
        assertArrayEquals(new String[] {"minecraft:grass", "minecraft:grass", "minecraft:stone", "minecraft:grass",
            "minecraft:stone", "minecraft:grass", "minecraft:grass", "minecraft:grass"}, blocks);
        assertArrayEquals(new int[] {64, 64, 71, 66, 70, 65, 66, 67},
            PackedIndices.decode(merged.get("heights").getAsString(), 8));
        assertEquals(6, (int) counts.get("minecraft:grass"));
        assertEquals(2, (int) counts.get("minecraft:stone"));
        assertEquals(null, counts.get("minecraft:air"), "air no column showed is not listed");
    }

    @Test
    void aPageThatIsNotASurfaceReadIsRefused() {
        JsonObject blocks = page(0, 0, new String[] {"minecraft:air"}, new int[4], new int[4]);
        blocks.getAsJsonObject("result").addProperty("mode", "blocks");
        assertThrows(IllegalArgumentException.class, () -> SurfaceMerge.merge(Arrays.asList(blocks)));
    }
}
