package com.micatechnologies.minecraft.mcmcp.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HumanPresenceTest {

    @Test
    void aPlayerNobodyTouchedMayBeMovedAtOnce() {
        HumanPresence presence = new HumanPresence();

        assertEquals(0L, presence.millisUntilQuiet("MicaAlex", 50_000L));
        assertNull(presence.refusal("MicaAlex", 50_000L));
    }

    @Test
    void aPlayerAPersonJustTouchedIsNotMovedUntilTenQuietSeconds() {
        HumanPresence presence = new HumanPresence();
        presence.note("MicaAlex", 100_000L);

        String refusal = presence.refusal("micaalex", 103_000L);

        assertNotNull(refusal, "names are matched without case");
        assertTrue(refusal.contains("3 s ago") && refusal.contains("in 7 s"), refusal);
        assertEquals(7_000L, presence.millisUntilQuiet("MicaAlex", 103_000L));
        assertNull(presence.refusal("MicaAlex", 110_000L), "ten seconds on, they may be moved");
    }

    @Test
    void inputDuringATripIsSeenSoThePlayerIsNotPutBackOverThePerson() {
        HumanPresence presence = new HumanPresence();
        presence.note("MicaAlex", 1_000L);
        long tripBegan = 20_000L;

        assertFalse(presence.touchedSince("MicaAlex", tripBegan));
        presence.note("MicaAlex", 25_000L);
        assertTrue(presence.touchedSince("MicaAlex", tripBegan));
    }
}
