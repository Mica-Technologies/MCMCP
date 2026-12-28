package com.micatechnologies.minecraft.mcmcp.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Which long ticks the overload guard excuses, and what a report says caused one (#269). */
class HitchLogTest {

    private static final long MS = 1_000_000L;
    private static final long S = 1_000_000_000L;

    @Test
    void one_long_tick_alone_is_excused_and_a_second_within_half_a_minute_counts() {
        HitchLog log = new HitchLog();
        log.tick(2_100 * MS, 100 * S, 0L, 0, 0);
        assertNotNull(log.excused(101 * S));
        log.tick(900 * MS, 118 * S, 0L, 0, 0);
        assertNull(log.excused(119 * S), "18 s apart is a pattern");
        log.tick(900 * MS, 160 * S, 0L, 0, 0);
        assertNotNull(log.excused(161 * S), "alone again");
    }

    @Test
    void an_ordinary_slow_tick_is_no_hitch_and_a_very_long_one_is_never_excused() {
        HitchLog log = new HitchLog();
        log.tick(300 * MS, 10 * S, 0L, 0, 0);
        assertNull(log.recent(10 * S, S));
        log.tick(6 * S, 100 * S, 0L, 0, 0);
        assertNull(log.excused(101 * S));
    }

    @Test
    void the_mean_leaves_out_the_excused_tick_and_nothing_else() {
        HitchLog log = new HitchLog();
        log.tick(2_500 * MS, 100 * S, 0L, 0, 0);
        long[] ticks = new long[100];
        Arrays.fill(ticks, 20 * MS);
        ticks[40] = 2_499 * MS;
        assertEquals(20.0D, HitchLog.meanMillis(ticks, log.excused(101 * S)), 0.01D);
        assertEquals(44.79D, HitchLog.meanMillis(ticks, null), 0.01D);
        long[] slow = new long[100];
        Arrays.fill(slow, 120 * MS);
        assertEquals(120.0D, HitchLog.meanMillis(slow, log.excused(101 * S)), 0.01D, "a slow server stays slow");
    }

    @Test
    void the_real_tps_is_measured_over_the_time_the_hitch_did_not_take() {
        HitchLog log = new HitchLog();
        log.tick(2_550 * MS, 100 * S, 0L, 0, 0);
        // 50 ticks in 5 s, 2.5 s of it lost to one tick: the rest ran at 20.
        assertEquals(20.0D, HitchLog.tpsWithout(10.0D, 5 * S, 101 * S, log.excused(101 * S)), 0.01D);
        // A server doing 4 a second outside the hitch is still in trouble.
        assertEquals(4.0D, HitchLog.tpsWithout(2.0D, 5 * S, 101 * S, log.excused(101 * S)), 0.01D);
        assertEquals(10.0D, HitchLog.tpsWithout(10.0D, 5 * S, 106 * S, log.excused(106 * S)), 0.01D,
            "out of the window, it explains nothing");
        assertEquals(-1.0D, HitchLog.tpsWithout(-1.0D, 5 * S, 101 * S, log.excused(101 * S)), 0.0D);
    }

    @Test
    void a_hitch_names_the_save_or_the_chunk_loads_when_those_were_seen_in_it() {
        HitchLog log = new HitchLog();
        log.tick(2_100 * MS, 100 * S, 1_900 * MS, 3, 0);
        assertTrue(log.recent(101 * S, 5 * S).describe().contains("1.9 s of it saving the world"));
        log.tick(1_000 * MS, 200 * S, 100 * MS, 214, 5_000);
        assertEquals("chunkLoading", log.recent(201 * S, 5 * S).cause());
        assertEquals(5_000, log.toJson(201 * S, 5 * S).get("pendingTileEntities").getAsInt());
        log.tick(1_000 * MS, 300 * S, 0L, 2, 0);
        assertEquals("unknown", log.recent(301 * S, 5 * S).cause());
    }
}
