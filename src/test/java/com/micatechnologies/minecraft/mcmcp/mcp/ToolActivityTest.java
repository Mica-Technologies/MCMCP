package com.micatechnologies.minecraft.mcmcp.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import org.junit.jupiter.api.Test;

/**
 * What the in-game activity line reads: the call running now, and how far through it is. Each test
 * ends every call it starts, since the registry is shared across the process.
 */
class ToolActivityTest {

    @Test
    void aCompanionPlayerCanFindAndCancelTheirOwnRunningCallAndNoOneElses() {
        java.util.Set<String> classes = java.util.Collections.singleton(Principal.CLASS_READ);
        Principal alex = Principal.companion("uuid-alex", "Alex", classes);
        Principal sam = Principal.companion("uuid-sam", "Sam", classes);
        long id = ToolActivity.callStarted(McmcpSide.SERVER, "server_plan_view");
        try {
            com.micatechnologies.minecraft.mcmcp.protocol.McpSession.CancellationToken token =
                new com.micatechnologies.minecraft.mcmcp.protocol.McpSession.CancellationToken();
            ToolActivity.own(id, alex, token);

            ToolActivity.RunningCall call = ToolActivity.byHandle("call-" + id);
            assertSame(call, ToolActivity.byHandle(call.handle()));
            assertTrue(call.visibleTo(alex));
            assertTrue(call.visibleTo(Principal.companion("uuid-alex", "Alex", classes)), "another of Alex's agents");
            assertFalse(call.visibleTo(sam));
            assertTrue(call.visibleTo(Principal.ENDPOINT), "the endpoint has the server's authority already");

            assertTrue(call.cancel("cancelled by Alex"));
            assertTrue(token.isCancelled());
            assertTrue(call.cancelRequested());
            assertNull(ToolActivity.byHandle("call-x"));
            assertNull(ToolActivity.byHandle("job-1"));
        }
        finally {
            ToolActivity.callEnded(id);
        }
    }

    @Test
    void theNewestRunningCallIsTheOneShownAndCarriesItsProgress() {
        long first = ToolActivity.callStarted(McmcpSide.CLIENT, "client_wait");
        long second = ToolActivity.callStarted(McmcpSide.SERVER, "server_set_blocks");
        ToolActivity.progress(second, 4096, 32768, "Wrote 4096 of 32768 blocks");

        ToolActivity.RunningCall shown = ToolActivity.newestRunning();
        assertEquals("server_set_blocks", shown.getTool());
        assertEquals(4096, shown.getProgress(), 0);
        assertEquals("Wrote 4096 of 32768 blocks", shown.getMessage());
        assertEquals(2, ToolActivity.runningCount());

        ToolActivity.callEnded(second);
        assertEquals("client_wait", ToolActivity.newestRunning().getTool());
        ToolActivity.callEnded(first);
        assertNull(ToolActivity.newestRunning());
    }

    @Test
    void progressForACallThatEndedChangesNothing() {
        long id = ToolActivity.callStarted(McmcpSide.CLIENT, "client_look");
        ToolActivity.callEnded(id);
        ToolActivity.progress(id, 1, 2, "late");
        assertNull(ToolActivity.newestRunning());
        assertTrue(ToolActivity.lastEndedMillis() > 0);
    }

    @Test
    void aCallWithNoProgressYetSaysSo() {
        long id = ToolActivity.callStarted(McmcpSide.CLIENT, "client_look");
        ToolActivity.RunningCall call = ToolActivity.newestRunning();
        assertTrue(call.getProgress() < 0);
        assertNull(call.getMessage());
        ToolActivity.callEnded(id);
        assertSame(null, ToolActivity.newestRunning());
    }

    @Test
    void aPipelinesCallIsToldApartFromAnotherAgentsNewerOne() {
        // #274: the line put an agent's server_set_blocks beside a pipeline that had not made it.
        long own = ToolActivity.callStarted(McmcpSide.SERVER, "server_verify");
        long other = ToolActivity.callStarted(McmcpSide.SERVER, "server_set_blocks");
        try {
            ToolActivity.calledBy(own, CallerId.stampedId(com.micatechnologies.minecraft.mcmcp.json.Json.parse(
                "{\"_meta\":{\"mcmcp/caller\":{\"id\":\"pipeline-p1\"}}}").getAsJsonObject()));
            assertEquals("server_verify", ToolActivity.newestRunning("pipeline-p1").getTool());
            assertNull(ToolActivity.newestRunning("pipeline-p2"));
            assertEquals("server_set_blocks", ToolActivity.newestRunning().getTool());
        }
        finally {
            ToolActivity.callEnded(own);
            ToolActivity.callEnded(other);
        }
        assertNull(CallerId.stampedId(null));
    }
}
