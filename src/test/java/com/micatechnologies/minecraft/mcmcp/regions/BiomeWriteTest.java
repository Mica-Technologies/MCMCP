package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BiomeWriteTest {

    private static JsonArray numbers(int... values) {
        JsonArray array = new JsonArray();
        for (int value : values) {
            array.add(value);
        }
        return array;
    }

    @Test
    void a_box_names_every_column_once_in_rows_along_x_from_the_lowest_z() {
        BiomeWrite.Columns columns = BiomeWrite.box(12, 7, 10, 8, 100);
        assertEquals(6, columns.size());
        assertArrayEquals(new int[] {10, 11, 12, 10, 11, 12}, columns.xs);
        assertArrayEquals(new int[] {7, 7, 7, 8, 8, 8}, columns.zs);
        assertArrayEquals(new int[6], columns.values);
        assertNull(columns.expects);
        assertArrayEquals(new int[] {10, 7, 12, 8}, columns.bounds());
    }

    @Test
    void a_box_over_the_column_limit_is_refused_before_any_column_is_made() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.box(0, 0, 29_000_000, 29_000_000, 262_144));
        assertTrue(refused.getMessage().contains("262144"), refused.getMessage());
    }

    @Test
    void a_box_corner_outside_the_world_is_refused() {
        assertThrows(IllegalArgumentException.class, () -> BiomeWrite.box(0, 0, 31_000_000, 0, 100));
    }

    @Test
    void cells_are_offsets_from_the_origin_with_their_palette_index() {
        BiomeWrite.Columns columns = BiomeWrite.cells(100, -50, numbers(0, 0, 1, 2, -3, 0), 2, -1, 10);
        assertEquals(2, columns.size());
        assertArrayEquals(new int[] {100, 102}, columns.xs);
        assertArrayEquals(new int[] {-50, -53}, columns.zs);
        assertArrayEquals(new int[] {1, 0}, columns.values);
        assertNull(columns.expects);
    }

    @Test
    void cells_with_an_expectation_palette_take_a_fourth_number_and_minus_one_is_none() {
        BiomeWrite.Columns columns = BiomeWrite.cells(0, 0, numbers(0, 0, 0, 1, 1, 0, 0, -1), 1, 2, 10);
        assertNotNull(columns.expects);
        assertArrayEquals(new int[] {1, -1}, columns.expects);
        boolean[] used = columns.usedExpectations(2);
        assertFalse(used[0]);
        assertTrue(used[1]);
    }

    @Test
    void cells_that_are_not_whole_groups_are_refused() {
        assertThrows(IllegalArgumentException.class, () -> BiomeWrite.cells(0, 0, numbers(0, 0, 0, 1), 1, -1, 10));
    }

    @Test
    void a_cell_naming_a_palette_entry_that_is_not_there_is_refused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.cells(0, 0, numbers(0, 0, 3), 2, -1, 10));
        assertTrue(refused.getMessage().contains("palette index 3"), refused.getMessage());
    }

    @Test
    void a_column_named_twice_is_refused_because_its_undo_would_put_back_the_wrong_biome() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.cells(5, 5, numbers(1, 1, 0, 1, 1, 1), 2, -1, 10));
        assertTrue(refused.getMessage().contains("named twice"), refused.getMessage());
    }

    @Test
    void a_cell_whose_offset_takes_it_past_the_end_of_int_is_refused_not_wrapped() {
        assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.cells(Integer.MAX_VALUE - 1, 0, numbers(10, 0, 0), 1, -1, 10));
    }

    @Test
    void more_cells_than_the_limit_are_refused() {
        assertThrows(IllegalArgumentException.class, () -> BiomeWrite.cells(0, 0, numbers(0, 0, 0, 1, 0, 0), 1, -1, 1));
    }

    @Test
    void a_cell_that_is_not_a_whole_number_is_refused() {
        JsonArray cells = new JsonArray();
        cells.add(0.5);
        cells.add(0);
        cells.add(0);
        assertThrows(IllegalArgumentException.class, () -> BiomeWrite.cells(0, 0, cells, 1, -1, 10));
    }

    @Test
    void a_grid_as_a_read_returns_it_places_each_index_and_leaves_minus_one_alone() {
        // 3 wide, 2 rows: a read's unknown sample (-1) is never written.
        BiomeWrite.Columns columns = BiomeWrite.grid(10, 20, 3, 2, numbers(0, -1, 1, 1, 1, -1), 2, null, 0, 100);
        assertEquals(4, columns.size());
        assertArrayEquals(new int[] {10, 12, 10, 11}, columns.xs);
        assertArrayEquals(new int[] {20, 20, 21, 21}, columns.zs);
        assertArrayEquals(new int[] {0, 1, 1, 1}, columns.values);
    }

    @Test
    void a_grid_whose_depth_does_not_match_its_indexes_is_refused() {
        assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.grid(0, 0, 2, 3, numbers(0, 0, 0, 0), 1, null, 0, 100));
        assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.grid(0, 0, 3, null, numbers(0, 0, 0, 0), 1, null, 0, 100));
    }

    @Test
    void an_expectation_grid_gives_each_column_its_expectation_by_position() {
        BiomeWrite.Columns columns = BiomeWrite.grid(0, 0, 2, null, numbers(0, -1, 0, 0), 1,
            numbers(1, 0, -1, 0), 2, 100);
        assertNotNull(columns.expects);
        // The second column is left alone, so its expectation goes with it.
        assertArrayEquals(new int[] {1, -1, 0}, columns.expects);
    }

    @Test
    void an_expectation_grid_of_another_size_is_refused() {
        assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.grid(0, 0, 2, null, numbers(0, 0), 1, numbers(0), 1, 100));
    }

    @Test
    void a_grid_whose_far_corner_is_outside_the_world_is_refused() {
        assertThrows(IllegalArgumentException.class,
            () -> BiomeWrite.grid(29_999_999, 0, 4, null, numbers(0, 0, 0, 0), 1, null, 0, 100));
    }

    @Test
    void a_grid_of_only_minus_ones_names_no_columns() {
        assertEquals(0, BiomeWrite.grid(0, 0, 2, null, numbers(-1, -1), 1, null, 0, 100).size());
    }

    @Test
    void a_palette_entry_no_column_uses_is_not_asked_for() {
        BiomeWrite.Columns columns = BiomeWrite.grid(0, 0, 2, null, numbers(1, -1), 2, null, 0, 100);
        boolean[] used = columns.used(2);
        assertFalse(used[0]);
        assertTrue(used[1]);
    }

    @Test
    void a_biome_is_named_by_number_with_or_without_a_hash_and_otherwise_by_name() {
        assertEquals(Integer.valueOf(12), BiomeWrite.numericId("#12"));
        assertEquals(Integer.valueOf(300), BiomeWrite.numericId(" 300 "));
        assertNull(BiomeWrite.numericId("minecraft:plains"));
        assertNull(BiomeWrite.numericId("#"));
        assertNull(BiomeWrite.numericId("?"));
        assertNull(BiomeWrite.numericId(null));
    }

    @Test
    void vanilla_holds_ids_up_to_254_and_an_extender_holds_any() {
        assertTrue(BiomeWrite.fits(254, false));
        assertFalse(BiomeWrite.fits(255, false));
        assertFalse(BiomeWrite.fits(300, false));
        assertTrue(BiomeWrite.fits(300, true));
        assertTrue(BiomeWrite.fits(BiomeWrite.UNSET, false));
        assertFalse(BiomeWrite.fits(-2, true));
    }

    @Test
    void a_byte_of_255_is_an_unset_column_both_ways() {
        assertEquals(BiomeWrite.UNSET, BiomeWrite.fromByte((byte) 255));
        assertEquals(200, BiomeWrite.fromByte((byte) 200));
        assertEquals((byte) 255, BiomeWrite.toByte(BiomeWrite.UNSET));
        assertEquals(200, BiomeWrite.fromByte(BiomeWrite.toByte(200)));
    }

    @Test
    void a_column_index_is_z_major_within_its_chunk_for_negative_coordinates_too() {
        assertEquals(0, BiomeWrite.index(16, 32));
        assertEquals((3 << 4) | 2, BiomeWrite.index(2, 3));
        assertEquals(255, BiomeWrite.index(-1, -1));
    }

    @Test
    void the_tally_counts_each_old_to_new_pair_and_lists_the_largest_first() {
        BiomeWrite.Tally tally = new BiomeWrite.Tally();
        tally.change(1, 12);
        tally.change(4, 12);
        tally.change(4, 12);
        tally.unchanged = 3;
        tally.conflict(5, 6, 1, 4);
        Map<Integer, String> names = new HashMap<>();
        names.put(1, "minecraft:plains");
        names.put(4, "minecraft:forest");
        names.put(12, "minecraft:ice_flats");
        JsonObject json = tally.toJson(names, false);
        assertEquals(3, json.get("changed").getAsInt());
        assertEquals(3, json.get("unchanged").getAsInt());
        assertEquals(1, json.get("conflicts").getAsInt());
        JsonArray changes = json.getAsJsonArray("changes");
        assertEquals("minecraft:forest", changes.get(0).getAsJsonObject().get("from").getAsString());
        assertEquals(2, changes.get(0).getAsJsonObject().get("columns").getAsInt());
        JsonObject conflict = json.getAsJsonArray("conflictsAt").get(0).getAsJsonObject();
        assertEquals("minecraft:plains", conflict.get("expected").getAsString());
        assertEquals("minecraft:forest", conflict.get("actual").getAsString());
        assertTrue(tally.ids().contains(12));
    }

    @Test
    void a_dry_run_says_what_would_change_and_an_unnamed_biome_reads_as_its_number() {
        BiomeWrite.Tally tally = new BiomeWrite.Tally();
        tally.change(BiomeWrite.UNSET, 40);
        JsonObject json = tally.toJson(new HashMap<>(), true);
        assertEquals(1, json.get("wouldChange").getAsInt());
        assertFalse(json.has("changed"));
        JsonObject pair = json.getAsJsonArray("changes").get(0).getAsJsonObject();
        assertEquals("unset", pair.get("from").getAsString());
        assertEquals("#40", pair.get("to").getAsString());
    }

    @Test
    void conflicts_beyond_the_listed_few_are_still_counted() {
        BiomeWrite.Tally tally = new BiomeWrite.Tally();
        for (int i = 0; i < BiomeWrite.MAX_LISTED + 5; i++) {
            tally.conflict(i, 0, 1, 2);
        }
        assertEquals(BiomeWrite.MAX_LISTED + 5, tally.conflicts);
        assertEquals(BiomeWrite.MAX_LISTED, tally.conflictsAt().size());
    }

    @Test
    void an_undo_record_keeps_each_column_with_its_biomes_before_and_after_in_order() {
        BiomeWrite.UndoRecord record = new BiomeWrite.UndoRecord();
        for (int i = 0; i < 100; i++) {
            record.record(i, -i, i % 7, 12);
        }
        assertEquals(100, record.count());
        assertEquals(99, record.x(99));
        assertEquals(-99, record.z(99));
        assertEquals(99 % 7, record.before(99));
        assertEquals(12, record.after(99));
        assertArrayEquals(new int[] {0, -99, 99, 0}, record.bounds());
        BiomeWrite.UndoRecord stored = new BiomeWrite.UndoRecord(record.columns(), record.befores(), record.afters());
        assertEquals(100, stored.count());
        assertEquals(record.before(42), stored.before(42));
    }

    @Test
    void an_empty_undo_record_has_no_bounds() {
        assertNull(new BiomeWrite.UndoRecord().bounds());
    }

    @Test
    void stored_undo_arrays_that_do_not_match_are_refused_rather_than_misread() {
        assertNotNull(BiomeWrite.UndoRecord.malformed(new int[] {1, 2}, new int[] {1}, new int[0]));
        assertNotNull(BiomeWrite.UndoRecord.malformed(new int[] {1}, new int[] {1}, new int[] {1}));
        assertNull(BiomeWrite.UndoRecord.malformed(new int[] {1, 2}, new int[] {3}, new int[] {4}));
        assertThrows(IllegalArgumentException.class,
            () -> new BiomeWrite.UndoRecord(new int[] {1}, new int[] {1}, new int[] {1}));
    }

    @Test
    void a_copy_of_an_undo_record_does_not_change_when_the_record_goes_on() {
        BiomeWrite.UndoRecord record = new BiomeWrite.UndoRecord();
        record.record(1, 1, 1, 2);
        BiomeWrite.UndoRecord copy = record.copy();
        record.record(2, 2, 1, 2);
        assertEquals(1, copy.count());
        assertEquals(2, record.count());
    }

    @Test
    void a_cell_list_reads_numbers_given_as_strings() {
        JsonArray cells = Json.parse("[\"1\", \"2\", \"0\"]").getAsJsonArray();
        BiomeWrite.Columns columns = BiomeWrite.cells(0, 0, cells, 1, -1, 10);
        assertEquals(1, columns.xs[0]);
        assertEquals(2, columns.zs[0]);
    }
}
