package com.micatechnologies.minecraft.mcmcp.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** How a paced job grows, backs off and picks its floor (#270). */
class JobPaceTest {

    private static final List<String> AGENT = Collections.singletonList("Builder");
    private static final List<String> AGENT_AND_GUEST = Arrays.asList("Builder", "Guest");

    private static JobPace pace(String json) {
        return JobPace.parse(Json.parse(json).getAsJsonObject());
    }

    @Test
    void aStepGrowsWhileTheServerKeepsUpAndNoFasterThanTheTpsCanAnswer() {
        JobPace pace = pace("{\"minTps\":19}");
        assertFalse(pace.mustWait(20.0D, AGENT, 1_000L));
        assertEquals(JobPace.FIRST_BATCH, pace.batch(100_000));
        assertFalse(pace.mustWait(20.0D, AGENT, 1_500L));
        assertEquals(JobPace.FIRST_BATCH, pace.batch(100_000), "half a second on is too soon to judge");
        assertFalse(pace.mustWait(20.0D, AGENT, 2_000L));
        assertEquals(JobPace.FIRST_BATCH * 5 / 4, pace.batch(100_000));
        long now = 2_000L;
        for (int i = 0; i < 60; i++) {
            pace.mustWait(20.0D, AGENT, now += 1_000L);
        }
        assertEquals(JobPace.MAX_BATCH, pace.batch(100_000));
        assertEquals(4_096, pace.batch(4_096), "never over what the write would do anyway");
    }

    @Test
    void aDropUnderTheFloorWaitsAndHalvesTheStepOnceHoweverLongItLasts() {
        JobPace pace = pace("{\"minTps\":19}");
        assertTrue(pace.mustWait(18.0D, AGENT, 1_000L));
        assertTrue(pace.mustWait(17.0D, AGENT, 2_000L));
        assertEquals(JobPace.FIRST_BATCH / 2, pace.batch(100_000));
        assertTrue(pace.describeWait().contains("19.0"), pace.describeWait());
        assertFalse(pace.mustWait(19.5D, AGENT, 5_000L));
        assertEquals(4_000L, pace.toJson(5_000L).get("waitedMs").getAsLong());
        for (int i = 0; i < 20; i++) {
            pace.mustWait(10.0D, AGENT, 6_000L);
            pace.mustWait(20.0D, AGENT, 6_000L);
        }
        assertEquals(JobPace.MIN_BATCH, pace.batch(100_000), "small, never nothing");
    }

    @Test
    void theLooserFloorHoldsOnlyWhileNobodyButTheIgnoredPlayersIsOnline() {
        JobPace pace = pace("{\"minTps\":19,\"aloneMinTps\":15,\"ignorePlayers\":[\"bUILDER\"]}");
        assertFalse(pace.mustWait(16.0D, AGENT, 1_000L), "alone, by any spelling of the name");
        assertTrue(pace.toJson(1_000L).get("alone").getAsBoolean());
        assertTrue(pace.mustWait(16.0D, AGENT_AND_GUEST, 2_000L), "someone joined");
        assertFalse(pace.toJson(2_000L).get("alone").getAsBoolean());
        assertFalse(pace.mustWait(16.0D, Collections.<String>emptyList(), 3_000L));
        assertTrue(pace.mustWait(14.0D, AGENT, 4_000L));
        assertEquals(15.0D, pace.lowestFloor());
    }

    @Test
    void aJobWithNoAloneFloorTreatsAnEmptyServerLikeAnyOther() {
        JobPace pace = pace("{\"minTps\":19}");
        assertTrue(pace.mustWait(18.0D, Collections.<String>emptyList(), 1_000L));
        assertFalse(pace.toJson(1_000L).get("alone").getAsBoolean());
    }

    @Test
    void aStepCutByTheClockIsShorterWhileTheStepIsSmall() {
        JobPace pace = pace("{\"minTps\":19}");
        assertEquals(25_000_000L / 8, pace.sliceNanos(25_000_000L));
        for (long now = 1_000L; now < 80_000L; now += 1_000L) {
            pace.mustWait(20.0D, AGENT, now);
        }
        assertEquals(25_000_000L, pace.sliceNanos(25_000_000L));
    }

    @Test
    void aPaceThatCannotBeMeantIsRefusedWithTheReason() {
        assertNull(JobPace.parse(null));
        for (String bad : new String[] {"{}", "{\"minTps\":20}", "{\"minTps\":0}", "{\"minTps\":\"fast\"}",
            "{\"minTps\":15,\"aloneMinTps\":18}", "{\"minTps\":19,\"ignorePlayers\":[\"Builder\"]}",
            "{\"minTps\":19,\"minTPS\":15}"}) {
            assertThrows(IllegalArgumentException.class, () -> pace(bad), bad);
        }
    }
}
