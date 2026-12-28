package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Raw mouse buttons (#263): names, the queue's layout, and what is held, sent and let go. */
class RawMouseStateTest {

    private final RawMouseState state = new RawMouseState();

    private static ByteBuffer emptyQueue(int events) {
        ByteBuffer queue = ByteBuffer.allocate(events * RawMouseState.EVENT_BYTES).order(ByteOrder.nativeOrder());
        queue.limit(0);
        return queue;
    }

    @Test
    void theThreeButtonsAreNamedInAnyCase() {
        assertEquals(0, RawMouseState.parseButton("MOUSE0"));
        assertEquals(1, RawMouseState.parseButton(" mouse1 "));
        assertEquals(2, RawMouseState.parseButton("Mouse2"));
    }

    @Test
    void aWrongMouseNameIsKnownForOneAndNamesNoButton() {
        for (String name : new String[] {"MOUSE", "MOUSE3", "MOUSE01", "MOUSE-1", "MOUSELEFT"}) {
            assertTrue(RawMouseState.isMouseName(name), name);
            assertEquals(-1, RawMouseState.parseButton(name), name);
        }
        assertFalse(RawMouseState.isMouseName("M"));
        assertFalse(RawMouseState.isMouseName("SPACE"));
    }

    @Test
    void anAppendedEventReadsBackInTheOrderLwjglReadsIt() {
        ByteBuffer queue = emptyQueue(2);
        assertTrue(RawMouseState.append(queue, 1, true, 10, 20, 99L));
        assertEquals(RawMouseState.EVENT_BYTES, queue.remaining());
        assertEquals(1, queue.get());
        assertEquals(1, queue.get());
        assertEquals(10, queue.getInt());
        assertEquals(20, queue.getInt());
        assertEquals(0, queue.getInt());
        assertEquals(99L, queue.getLong());
        assertFalse(queue.hasRemaining());
    }

    @Test
    void unreadEventsStayAheadOfAnAppendedOne() {
        ByteBuffer queue = emptyQueue(2);
        RawMouseState.append(queue, 0, true, 0, 0, 1L);
        RawMouseState.append(queue, 1, true, 0, 0, 2L);
        assertEquals(0, queue.get(queue.position()));
        assertEquals(1, queue.get(queue.position() + RawMouseState.EVENT_BYTES));
    }

    @Test
    void aFullQueueIsLeftAsItWas() {
        ByteBuffer queue = emptyQueue(1);
        assertTrue(RawMouseState.append(queue, 0, true, 0, 0, 1L));
        assertFalse(RawMouseState.append(queue, 1, true, 0, 0, 2L));
        assertEquals(RawMouseState.EVENT_BYTES, queue.remaining());
        assertEquals(0, queue.get(queue.position()));
    }

    @Test
    void aHoldSendsOnePressAndOneRelease() {
        RawMouseState.Press press = state.down(1);
        List<RawMouseState.Event> first = state.take(1000L);
        assertEquals(1, first.size());
        assertTrue(first.get(0).down);
        state.delivered(first.get(0), false);
        assertTrue(state.endTick().isEmpty());
        assertTrue(state.take(2000L).isEmpty());

        assertTrue(state.up(press));
        List<RawMouseState.Event> second = state.take(3000L);
        assertEquals(1, second.size());
        assertFalse(second.get(0).down);
        state.delivered(second.get(0), false);
        assertTrue(state.endTick().isEmpty());
        assertTrue(press.pressDelivered());
        assertTrue(press.releaseDelivered());
        assertTrue(state.isIdle());
    }

    @Test
    void overlappingHoldsOfOneButtonReleaseItOnlyWhenBothEnd() {
        RawMouseState.Press one = state.down(0);
        RawMouseState.Press two = state.down(0);
        assertSame(one, two);
        assertFalse(state.up(one));
        assertEquals(Collections.singleton(0), state.heldButtons());
        assertTrue(state.up(two));
        assertTrue(state.heldButtons().isEmpty());
    }

    @Test
    void onlyAnEventOfItsOwnIsMatchedByItsStamp() {
        state.down(0);
        state.down(1);
        List<RawMouseState.Event> events = state.take(1000L);
        long first = events.get(0).stamp();
        long second = events.get(1).stamp();
        assertTrue(first != second);
        assertEquals(1L, first & 1L);
        assertEquals(1L, second & 1L);
        assertNotNull(state.match(0, true, first));
        assertNull(state.match(0, true, second));
        assertNull(state.match(0, false, first));
        assertNull(state.match(0, true, 1000L));
    }

    @Test
    void aReleaseTheGameNeverReadIsReportedStuck() {
        RawMouseState.Press press = state.down(1);
        state.delivered(state.take(1L).get(0), false);
        state.endTick();
        state.up(press);
        state.take(2L);
        assertEquals(Collections.singleton(1), state.endTick());
    }

    @Test
    void aCancelledPressIsDeliveredAndSaidToBeCancelled() {
        RawMouseState.Press press = state.down(0);
        state.delivered(state.take(1L).get(0), true);
        assertTrue(press.pressDelivered());
        assertTrue(press.pressCancelled());
    }

    @Test
    void cuttingLetsGoOfEveryButtonAndSendsNothingMore() {
        RawMouseState.Press press = state.down(1);
        assertEquals(Collections.singleton(1), state.cut("a screen opened"));
        assertEquals("a screen opened", press.cut());
        assertTrue(state.isIdle());
        assertTrue(state.take(1L).isEmpty());
        assertFalse(press.pressDelivered());
    }

    @Test
    void cuttingLetsGoOfAButtonWhoseReleaseWasStillWaiting() {
        RawMouseState.Press press = state.down(1);
        state.delivered(state.take(1L).get(0), false);
        state.up(press);
        assertEquals(Collections.singleton(1), state.cut("the world was left"));
        assertNull(press.cut());
    }

    @Test
    void aLateReleaseOfACutPressLeavesANewerHoldDown() {
        RawMouseState.Press old = state.down(1);
        state.cut("a screen opened");
        RawMouseState.Press fresh = state.down(1);
        assertFalse(state.up(old));
        assertEquals(Collections.singleton(1), state.heldButtons());
        assertSame(fresh, state.latest(1));
    }

    @Test
    void aButtonIsSeenOnlyWhileItIsHeld() {
        RawMouseState.Press press = state.down(2);
        assertFalse(press.seen());
        state.noteSeen(2);
        assertTrue(press.seen());
        state.up(press);
        RawMouseState.Press next = state.down(2);
        assertFalse(next.seen());
    }
}
