package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.List;
import org.junit.jupiter.api.Test;

class PhysicsLedgerTest {

    /** A Cubic Chunks world's default range. */
    private static final YRange CUBIC = new YRange(-(1 << 30), (1 << 30) - 1);

    @Test
    void changed_cells_come_back_as_they_went_in_including_negative_and_far_coordinates() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 0, 0, 1, 1, 1, CUBIC);
        int[][] cells = {{0, 0, 0}, {-9, 61, 130}, {29_999_999, 255, -29_999_999}, {-1, 1, -1},
            {29_999_984, 1_000_000_000, -29_999_984}, {-29_999_984, -1_000_000_000, 29_999_984}};
        for (int[] cell : cells) {
            ledger.changed(cell[0], cell[1], cell[2]);
        }

        int[] candidates = ledger.candidates();

        assertEquals(3 * cells.length, candidates.length);
        for (int i = 0; i < cells.length; i++) {
            assertArrayEquals(cells[i], new int[] {candidates[3 * i], candidates[3 * i + 1], candidates[3 * i + 2]},
                "in the order written");
        }
    }

    @Test
    void cells_4096_apart_in_y_stay_two_cells_where_a_packed_long_made_them_one() {
        // BlockPos.toLong keeps 12 bits of y: (5, 100, 5) and (5, 4196, 5) packed to the same long (#253).
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 0, 0, 9, 9, 9, CUBIC);
        ledger.changed(5, 100, 5);
        ledger.changed(5, 100 + 4096, 5);
        ledger.changed(5, -70_000, 5);
        ledger.hold(5, 100 + 4096, 5, "minecraft:sand", 1L, 0);
        ledger.hold(5, 100, 5, "minecraft:sand", 1L, 0);

        assertEquals(9, ledger.candidates().length, "three cells, each once");
        assertEquals(2, ledger.heldCount(), "one tick at each cell, not a second for the same one");
        assertTrue(ledger.mover(PhysicsLedger.Kind.GRAVITY, 5, 100, 5, "minecraft:sand"));
        assertTrue(ledger.mover(PhysicsLedger.Kind.GRAVITY, 5, 100 + 4096, 5, "minecraft:sand"));
        assertEquals(2, ledger.movers().size());
    }

    @Test
    void the_hold_covers_the_write_and_one_cell_around_it_within_the_world_height() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 0, 0, 9, 255, 9);

        assertArrayEquals(new int[] {-1, 0, -1, 10, 255, 10}, ledger.box());
        assertTrue(ledger.inBox(-1, 0, 10));
        assertFalse(ledger.inBox(-2, 5, 5));
        assertFalse(ledger.inBox(5, 5, 11));
    }

    @Test
    void in_a_taller_world_the_hold_reaches_one_cell_past_vanilla_s_floor_and_ceiling() {
        PhysicsLedger<String> vanilla = new PhysicsLedger<>(0, 0, 0, 9, 255, 9, YRange.VANILLA);
        assertArrayEquals(new int[] {-1, 0, -1, 10, 255, 10}, vanilla.box());

        PhysicsLedger<String> tall = new PhysicsLedger<>(0, 0, 0, 9, 255, 9, CUBIC);
        assertArrayEquals(new int[] {-1, -1, -1, 10, 256, 10}, tall.box());
        assertTrue(tall.inBox(5, -1, 5));
    }

    @Test
    void a_held_tick_goes_back_with_what_was_left_of_its_delay_and_one_already_due_runs_next_tick() {
        assertEquals(3, PhysicsLedger.delayFrom(1003L, 1000L));
        assertEquals(0, PhysicsLedger.delayFrom(990L, 1000L));
        assertEquals(Integer.MAX_VALUE, PhysicsLedger.delayFrom(Long.MAX_VALUE, 0L));
    }

    @Test
    void a_second_tick_for_the_same_cell_and_block_keeps_the_first_as_the_world_queue_does() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 60, 0, 4, 64, 4);
        ledger.hold(1, 62, 1, "minecraft:sand", 1002L, 0);
        ledger.hold(1, 62, 1, "minecraft:sand", 1010L, 0);
        ledger.hold(1, 62, 1, "minecraft:flowing_water", 1005L, 0);

        List<PhysicsLedger.Held<String>> held = ledger.held();

        assertEquals(2, ledger.heldCount());
        assertEquals(1002L, held.get(0).scheduledTime);
        assertEquals("minecraft:flowing_water", held.get(1).block);
    }

    @Test
    void the_cells_looked_at_afterwards_are_every_changed_cell_and_held_tick_each_once_in_order() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 60, 0, 4, 64, 4);
        for (int i = 0; i < 1000; i++) {
            ledger.changed(i % 5, 61, 0);
        }
        ledger.hold(2, 61, 0, "minecraft:sand", 1L, 0);
        ledger.hold(3, 62, 0, "minecraft:gravel", 1L, 0);

        int[] candidates = ledger.candidates();

        // Five changed cells in the order first written, then the one held cell not among them.
        assertArrayEquals(new int[] {0, 61, 0, 1, 61, 0, 2, 61, 0, 3, 61, 0, 4, 61, 0, 3, 62, 0}, candidates);
    }

    @Test
    void a_cell_found_moving_from_several_neighbours_is_counted_and_listed_once() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 60, 0, 4, 64, 4);
        assertTrue(ledger.mover(PhysicsLedger.Kind.GRAVITY, 1, 63, 1, "minecraft:sand"));
        assertFalse(ledger.mover(PhysicsLedger.Kind.GRAVITY, 1, 63, 1, "minecraft:sand"));
        ledger.mover(PhysicsLedger.Kind.FLUID, 0, 61, 2, "minecraft:water");

        JsonObject json = ledger.toJson(0, 0, true);

        assertEquals(1, json.get("gravityUnsupported").getAsInt());
        assertEquals(1, json.get("fluidsExposed").getAsInt());
        assertEquals("[[1,63,1,\"minecraft:sand\"],[0,61,2,\"minecraft:water\"]]", Json.write(json.get("sample")));
        assertEquals(2, ledger.movers().size());
    }

    @Test
    void the_sample_is_capped_while_the_counts_keep_every_cell() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 60, 0, 100, 64, 0);
        for (int x = 0; x < 50; x++) {
            ledger.mover(PhysicsLedger.Kind.GRAVITY, x, 62, 0, "minecraft:sand");
        }

        JsonObject json = ledger.toJson(50, 0, true);

        assertEquals(50, json.get("gravityUnsupported").getAsInt());
        assertEquals(PhysicsLedger.SAMPLED, json.getAsJsonArray("sample").size());
    }

    @Test
    void a_write_that_leaves_nothing_moving_reports_counts_without_a_sample_or_note() {
        PhysicsLedger<String> ledger = new PhysicsLedger<>(0, 60, 0, 4, 64, 4);
        ledger.hold(1, 61, 1, "minecraft:sand", 1L, 0);

        JsonObject json = ledger.toJson(1, 0, false);

        assertEquals("{\"ticksHeld\":1,\"ticksRestored\":1,\"gravityUnsupported\":0,\"fluidsExposed\":0}",
            Json.write(json));
    }
}
