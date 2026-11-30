package com.micatechnologies.minecraft.mcmcp.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** One companion player's call slots, shared between their agents and scripts (#234). */
class CallSlotsTest {

    private static CallSlots.Ticket call(String caller, CallSlots.Priority priority, long at, long waitMillis) {
        return new CallSlots.Ticket(caller, caller, "server_set_blocks", priority, at, waitMillis, () -> { });
    }

    @Test
    void aScriptBehindAgentsThatRefillEverySlotGetsTheNextOneFree() {
        CallSlots slots = new CallSlots();
        CallSlots.Ticket[] agents = new CallSlots.Ticket[4];
        for (int i = 0; i < 4; i++) {
            agents[i] = call("agent", CallSlots.Priority.NORMAL, i, 30_000L);
            assertEquals(Collections.singletonList(agents[i]), slots.offer(agents[i], 4, i));
        }
        CallSlots.Ticket script = call("script", CallSlots.Priority.NORMAL, 10, 30_000L);
        assertTrue(slots.offer(script, 4, 10).isEmpty());
        assertTrue(slots.isWaiting(script), "it waits rather than being refused");
        // The agent asks again before a slot frees, and again after: it queues behind the script.
        CallSlots.Ticket again = call("agent", CallSlots.Priority.NORMAL, 11, 30_000L);
        assertTrue(slots.offer(again, 4, 11).isEmpty());
        List<CallSlots.Ticket> next = slots.finished(agents[0], 4, 20);
        assertEquals(Collections.singletonList(script), next);
        assertEquals(10L, script.waitedMillis(30));
    }

    @Test
    void aFreedSlotGoesToTheCallerWithFewestRunningEvenIfItCameLater() {
        CallSlots slots = new CallSlots();
        CallSlots.Ticket a1 = call("a", CallSlots.Priority.NORMAL, 0, 30_000L);
        CallSlots.Ticket a2 = call("a", CallSlots.Priority.NORMAL, 1, 30_000L);
        slots.offer(a1, 2, 0);
        slots.offer(a2, 2, 1);
        CallSlots.Ticket a3 = call("a", CallSlots.Priority.NORMAL, 2, 30_000L);
        CallSlots.Ticket b1 = call("b", CallSlots.Priority.NORMAL, 3, 30_000L);
        slots.offer(a3, 2, 2);
        slots.offer(b1, 2, 3);
        assertEquals(Collections.singletonList(b1), slots.finished(a1, 2, 4),
            "a still runs one; b runs none, so b's call goes first though a's waited longer");
        assertEquals(Collections.singletonList(a3), slots.finished(a2, 2, 5));
    }

    @Test
    void aHighPriorityCallTakesTheNextSlotAheadOfEveryone() {
        CallSlots slots = new CallSlots();
        CallSlots.Ticket running = call("agent", CallSlots.Priority.NORMAL, 0, 30_000L);
        slots.offer(running, 1, 0);
        CallSlots.Ticket low = call("other", CallSlots.Priority.LOW, 1, 30_000L);
        CallSlots.Ticket normal = call("third", CallSlots.Priority.NORMAL, 2, 30_000L);
        CallSlots.Ticket high = call("agent", CallSlots.Priority.HIGH, 3, 30_000L);
        slots.offer(low, 1, 1);
        slots.offer(normal, 1, 2);
        slots.offer(high, 1, 3);
        assertEquals(Collections.singletonList(high), slots.finished(running, 1, 4));
        assertEquals(Collections.singletonList(normal), slots.finished(high, 1, 5));
        assertEquals(Collections.singletonList(low), slots.finished(normal, 1, 6));
        assertEquals(CallSlots.Priority.HIGH, CallSlots.Priority.parse(" High "));
        assertEquals(CallSlots.Priority.NORMAL, CallSlots.Priority.parse("urgent"));
    }

    @Test
    void aWaitingCallThatIsCancelledOrWhoseSessionClosesNeverRunsLater() {
        CallSlots slots = new CallSlots();
        CallSlots.Ticket running = call("agent", CallSlots.Priority.NORMAL, 0, 30_000L);
        slots.offer(running, 1, 0);
        CallSlots.Ticket cancelled = call("script", CallSlots.Priority.NORMAL, 1, 30_000L);
        cancelled.sessionKey = "s1";
        cancelled.requestId = "7";
        CallSlots.Ticket other = call("script", CallSlots.Priority.NORMAL, 2, 30_000L);
        other.sessionKey = "s1";
        other.requestId = "8";
        CallSlots.Ticket elsewhere = call("agent", CallSlots.Priority.NORMAL, 3, 30_000L);
        elsewhere.sessionKey = "s2";
        slots.offer(cancelled, 1, 1);
        slots.offer(other, 1, 2);
        slots.offer(elsewhere, 1, 3);
        assertTrue(slots.hasWaiting("s1"), "a session with a call waiting is not idle");

        assertEquals(Collections.singletonList(cancelled), slots.removeWaiting("s1", "7"));
        assertEquals(Collections.singletonList(other), slots.removeWaiting("s1", null), "the session closed");
        assertFalse(slots.hasWaiting("s1"));
        assertEquals(Collections.singletonList(elsewhere), slots.finished(running, 1, 4),
            "the freed slot goes to what is still waiting");
    }

    @Test
    void aCallWithNoWaitIsRefusedAtOnceAndOneWhoseWaitEndsIsHandedBack() {
        CallSlots slots = new CallSlots();
        slots.offer(call("agent", CallSlots.Priority.NORMAL, 0, 0L), 1, 0);
        CallSlots.Ticket impatient = call("script", CallSlots.Priority.NORMAL, 1, 0L);
        assertTrue(slots.offer(impatient, 1, 1).isEmpty());
        assertFalse(slots.isWaiting(impatient), "refused, as before slots could be waited for");

        CallSlots.Ticket patient = call("script", CallSlots.Priority.NORMAL, 2, 1_000L);
        slots.offer(patient, 1, 2);
        assertTrue(slots.expire(500).isEmpty());
        assertEquals(Collections.singletonList(patient), slots.expire(1_002));
        assertEquals(0, slots.waitingCount());
        assertEquals(1, slots.runningCount());
    }
}
