package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ClientBusyTest {

    @Test
    void anIntegratedServerThatHasNotReachedItsRunLoopIsAWorldLoading() {
        assertEquals(ClientBusy.WORLD_LOADING, ClientBusy.classify(false, false, true, true, false));
    }

    @Test
    void anIntegratedServerToldToStopIsAWorldStopping() {
        assertEquals(ClientBusy.WORLD_STOPPING, ClientBusy.classify(false, false, true, false, true));
        assertEquals(ClientBusy.WORLD_STOPPING, ClientBusy.classify(false, false, true, false, false));
    }

    @Test
    void aRunningWorldOrNoServerAtAllIsNotCalledAWorldChange() {
        assertNull(ClientBusy.classify(false, false, true, true, true));
        assertNull(ClientBusy.classify(false, false, false, false, false));
    }

    @Test
    void mcmcpsOwnLaunchAndLeaveSaySoBeforeAnyServerExists() {
        assertEquals(ClientBusy.WORLD_LOADING, ClientBusy.classify(false, true, false, false, false));
        assertEquals(ClientBusy.WORLD_STOPPING, ClientBusy.classify(true, false, false, false, false));
        // A launch leaves the world first: while it does, the world is stopping, not loading.
        assertEquals(ClientBusy.WORLD_STOPPING, ClientBusy.classify(true, true, true, true, true));
    }

    @Test
    void aClickFollowUpNamesTheWorldChangeWhenOneIsKnown() {
        assertEquals(ClientBusy.WORLD_LOADING, ClientBusy.afterClick(ClientBusy.WORLD_LOADING, true));
        assertEquals(ClientBusy.WORLD_STOPPING, ClientBusy.afterClick(ClientBusy.WORLD_STOPPING, false));
    }

    @Test
    void aClickFollowUpClaimsNoWorldLoadItCannotSee() {
        assertEquals("the click's own handler is still running", ClientBusy.afterClick(null, true));
        assertEquals("client thread busy", ClientBusy.afterClick(null, false));
    }
}
