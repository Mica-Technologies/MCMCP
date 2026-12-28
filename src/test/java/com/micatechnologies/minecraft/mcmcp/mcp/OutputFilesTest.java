package com.micatechnologies.minecraft.mcmcp.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OutputFilesTest {

    @BeforeEach
    void forget() {
        OutputFiles.clear();
    }

    @Test
    void only_a_file_that_was_handed_out_can_be_read_back() {
        OutputFiles.issue("/game/mcmcp-plans/plan-1.png", null);
        assertTrue(OutputFiles.mayRead("/game/mcmcp-plans/plan-1.png", null));
        assertFalse(OutputFiles.mayRead("/game/server.properties", null));
    }

    @Test
    void a_companion_player_reads_back_its_own_files_and_no_one_elses() {
        OutputFiles.issue("/game/mcmcp-plans/a.png", "player:aaa");
        OutputFiles.issue("/game/mcmcp-plans/e.png", null);
        assertTrue(OutputFiles.mayRead("/game/mcmcp-plans/a.png", "player:aaa"));
        assertFalse(OutputFiles.mayRead("/game/mcmcp-plans/a.png", "player:bbb"));
        assertFalse(OutputFiles.mayRead("/game/mcmcp-plans/e.png", "player:aaa"));
        // The operator's own endpoint may read anything handed out.
        assertTrue(OutputFiles.mayRead("/game/mcmcp-plans/a.png", null));
    }

    @Test
    void a_deleted_folders_files_are_forgotten_and_its_neighbours_are_not() {
        String sep = java.io.File.separator;
        OutputFiles.issue("/export/a" + sep + "manifest.json", "player:aaa");
        OutputFiles.issue("/export/ab" + sep + "manifest.json", "player:aaa");
        OutputFiles.forgetUnder("/export/a");
        assertFalse(OutputFiles.mayRead("/export/a" + sep + "manifest.json", "player:aaa"));
        assertTrue(OutputFiles.mayRead("/export/ab" + sep + "manifest.json", "player:aaa"));
    }

    @Test
    void the_oldest_files_are_forgotten_past_the_limit() {
        for (int i = 0; i <= OutputFiles.MAX_FILES; i++) {
            OutputFiles.issue("/f/" + i, null);
        }
        assertFalse(OutputFiles.mayRead("/f/0", null));
        assertTrue(OutputFiles.mayRead("/f/" + OutputFiles.MAX_FILES, null));
    }

    @Test
    void a_piece_is_clamped_to_the_file_and_the_largest_piece() {
        assertArrayEquals(new long[] {0, 100}, OutputFiles.piece(100, 0, 0));
        assertArrayEquals(new long[] {0, OutputFiles.MAX_PIECE}, OutputFiles.piece(5_000_000, 0, 9_000_000));
        assertArrayEquals(new long[] {90, 10}, OutputFiles.piece(100, 90, 50));
        assertArrayEquals(new long[] {0, 0}, OutputFiles.piece(0, 0, 10));
        assertNull(OutputFiles.piece(100, 100, 10));
        assertNull(OutputFiles.piece(100, -1, 10));
    }
}
