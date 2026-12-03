package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BiomeChunksTest {

    @Test
    void a_chunk_of_one_biome_is_not_mixed_and_its_unset_columns_do_not_count() {
        int[] ids = new int[256];
        Arrays.fill(ids, 3);
        ids[0] = -1;
        BiomeChunks.Dominant found = BiomeChunks.dominant(ids, 0, 15, 0, 15);
        assertEquals(3, found.id);
        assertFalse(found.mixed);
        assertEquals(255, found.known);
    }

    @Test
    void only_the_columns_inside_the_box_decide_a_chunk_on_its_edge() {
        int[] ids = new int[256];
        Arrays.fill(ids, 1);
        // Column x 15 (the box's edge column) is ocean; the rest of the chunk is outside the box.
        for (int z = 0; z < 16; z++) {
            ids[(z << 4) | 15] = 0;
        }
        BiomeChunks.Dominant edge = BiomeChunks.dominant(ids, 15, 15, 0, 15);
        assertEquals(0, edge.id);
        assertFalse(edge.mixed);
        BiomeChunks.Dominant whole = BiomeChunks.dominant(ids, 0, 15, 0, 15);
        assertEquals(1, whole.id);
        assertTrue(whole.mixed);
    }

    @Test
    void a_tie_goes_to_the_lower_id_so_the_answer_never_depends_on_order() {
        int[] ids = new int[256];
        for (int i = 0; i < 256; i++) {
            ids[i] = i < 128 ? 9 : 2;
        }
        assertEquals(2, BiomeChunks.dominant(ids, 0, 15, 0, 15).id);
    }

    @Test
    void the_json_is_a_palette_a_dominant_index_per_chunk_and_the_mixed_ones() {
        BiomeChunks chunks = new BiomeChunks(-1, 4, 2, 2);
        int[] plains = new int[256];
        Arrays.fill(plains, 1);
        int[] mixed = plains.clone();
        mixed[7] = 24;
        chunks.set(chunks.index(-1, 4), BiomeChunks.dominant(plains, 0, 15, 0, 15), BiomeSurvey.LOADED);
        chunks.set(chunks.index(0, 4), BiomeChunks.dominant(mixed, 0, 15, 0, 15), BiomeSurvey.SAVED);
        chunks.set(chunks.index(0, 5), BiomeChunks.dominant(new int[] {24}, 0, 0, 0, 0), BiomeSurvey.UNSAVED);
        Map<Integer, String> names = new HashMap<>();
        names.put(1, "minecraft:plains");
        names.put(24, "minecraft:deep_ocean");
        JsonObject json = chunks.toJson(names);
        assertEquals("[\"minecraft:plains\",\"minecraft:deep_ocean\"]", json.get("palette").toString());
        assertEquals("[0,0,-1,1]", json.get("dominant").toString());
        assertEquals("[1]", json.get("mixed").toString());
        assertEquals("LS-U", json.get("source").getAsString());
        assertEquals(1, chunks.sources().get("unsaved").getAsInt());
        assertEquals("[0,0]", chunks.firstRows(1).toJson(names).get("dominant").toString());
    }

    @Test
    void a_page_never_splits_the_sample_rows_of_one_row_of_chunks() {
        int[] rows = BiomeSurvey.axis(0, 63, 4);
        assertEquals(4, BiomeSurvey.groupEnd(rows, 0));
        assertTrue(BiomeSurvey.isGroupStart(rows, 4));
        assertFalse(BiomeSurvey.isGroupStart(rows, 5));
        assertFalse(BiomeSurvey.isGroupStart(rows, rows.length));
        int[] wide = BiomeSurvey.axis(-40, 40, 32);
        assertArrayEquals(new int[] {-40, -8, 24}, wide);
        assertEquals(1, BiomeSurvey.groupEnd(wide, 0));
    }

    @Test
    void a_survey_page_keeps_the_samples_of_its_rows() {
        BiomeSurvey survey = new BiomeSurvey(new int[] {0, 1}, new int[] {0, 16, 32});
        survey.set(survey.index(1, 1), 5, BiomeSurvey.UNSAVED);
        BiomeSurvey page = survey.rows(1, 2);
        assertEquals(2, page.size());
        assertEquals(5, page.id(1));
        assertEquals(16, page.z(0));
        assertEquals(1, page.sources().get("unsaved").getAsInt());
    }
}
