package com.micatechnologies.minecraft.mcmcp.client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The bookkeeping behind {@link RawMouse}: which buttons are held raw, which press and release events
 * are still to be queued, and what became of each. No Minecraft or LWJGL class, so it is unit-tested on
 * its own. Not thread-safe: the client thread owns it.
 */
final class RawMouseState {

    /** One event in LWJGL 2's mouse queue: button, state, dx/x, dy/y, wheel, nanos. */
    static final int EVENT_BYTES = 1 + 1 + 4 + 4 + 4 + 8;

    /** The buttons {@code rawKeys} names: left, right, middle. */
    private static final int NAMED_BUTTONS = 3;

    private static final String PREFIX = "MOUSE";

    /** One press of a button, from down to up, shared by every hold that overlaps it. */
    static final class Press {
        final int button;
        private int holders;
        private boolean seen;
        private boolean pressDelivered;
        private boolean pressCancelled;
        private boolean releaseDelivered;
        @Nullable
        private String cut;

        private Press(int button) {
            this.button = button;
        }

        /** Whether LWJGL reported the button down at least once while it was held. */
        boolean seen() {
            return seen;
        }

        /** Whether the game took the press event off its queue. */
        boolean pressDelivered() {
            return pressDelivered;
        }

        /** Whether a mod cancelled the press in Forge's MouseEvent, so vanilla never acted on it. */
        boolean pressCancelled() {
            return pressCancelled;
        }

        boolean releaseDelivered() {
            return releaseDelivered;
        }

        /** Why it was let go before its time, or null. */
        @Nullable
        String cut() {
            return cut;
        }
    }

    /** A press or release on its way through the game's own queue. */
    static final class Event {
        final Press press;
        final boolean down;
        /** Its time in the queue, by which it is told from a person's event. Always odd. */
        private long stamp;

        private Event(Press press, boolean down) {
            this.press = press;
            this.down = down;
        }

        long stamp() {
            return stamp;
        }
    }

    private final Map<Integer, Press> held = new LinkedHashMap<>();
    private final Map<Integer, Press> latest = new HashMap<>();
    private final List<Event> waiting = new ArrayList<>();
    private final List<Event> inFlight = new ArrayList<>();
    private long lastStamp;

    /** Whether a raw key name means a mouse button at all, right or wrong. */
    static boolean isMouseName(String name) {
        return name.trim().toUpperCase(Locale.ROOT).startsWith(PREFIX);
    }

    /** The button {@code MOUSE0}, {@code MOUSE1} or {@code MOUSE2} names, in any case, or -1. */
    static int parseButton(String name) {
        String upper = name.trim().toUpperCase(Locale.ROOT);
        for (int button = 0; button < NAMED_BUTTONS; button++) {
            if (upper.equals(nameOf(button))) {
                return button;
            }
        }
        return -1;
    }

    static String nameOf(int button) {
        return PREFIX + button;
    }

    /**
     * Appends one event to LWJGL's queue, which is left flipped for reading as {@code Mouse.read()}
     * leaves it. Unread events stay ahead of it.
     *
     * @return false, with the queue untouched, when there is no room
     */
    static boolean append(ByteBuffer queue, int button, boolean down, int x, int y, long nanos) {
        if (queue.capacity() - queue.remaining() < EVENT_BYTES) {
            return false;
        }
        queue.compact();
        queue.put((byte) button).put((byte) (down ? 1 : 0)).putInt(x).putInt(y).putInt(0).putLong(nanos);
        queue.flip();
        return true;
    }

    /** Starts a hold. A button already held raw is only counted: it goes up when every hold has ended. */
    Press down(int button) {
        Press press = held.get(button);
        if (press == null) {
            press = new Press(button);
            held.put(button, press);
            latest.put(button, press);
            waiting.add(new Event(press, true));
        }
        press.holders++;
        return press;
    }

    /**
     * Ends one hold. Nothing happens for a press already cut short, so a late release cannot let go of
     * a newer hold of the same button.
     *
     * @return whether the button is up now
     */
    boolean up(Press press) {
        if (press.holders == 0 || --press.holders > 0) {
            return false;
        }
        held.remove(press.button);
        waiting.add(new Event(press, false));
        return true;
    }

    Set<Integer> heldButtons() {
        return new LinkedHashSet<>(held.keySet());
    }

    boolean isIdle() {
        return held.isEmpty() && waiting.isEmpty();
    }

    void noteSeen(int button) {
        Press press = held.get(button);
        if (press != null) {
            press.seen = true;
        }
    }

    /** The events to queue now, in order, each stamped with a time no real event carries. */
    List<Event> take(long nowNanos) {
        List<Event> taken = new ArrayList<>(waiting);
        waiting.clear();
        for (Event event : taken) {
            // Odd: LWJGL's own times on Windows are whole milliseconds.
            lastStamp = Math.max(nowNanos | 1L, lastStamp + 2L);
            event.stamp = lastStamp;
            inFlight.add(event);
        }
        return taken;
    }

    /** The event of MCMCP's own that LWJGL is reporting now, or null for a person's. */
    @Nullable
    Event match(int button, boolean down, long stamp) {
        for (Event event : inFlight) {
            if (event.stamp == stamp && event.down == down && event.press.button == button) {
                return event;
            }
        }
        return null;
    }

    /** The game read the event. {@code cancelled}: a mod's MouseEvent handler has stopped it there. */
    void delivered(Event event, boolean cancelled) {
        if (event.down) {
            event.press.pressDelivered = true;
            event.press.pressCancelled = cancelled;
        }
        else {
            event.press.releaseDelivered = true;
        }
    }

    /**
     * The tick that was to read the queued events is over.
     *
     * @return buttons whose release the game never read, to be let go directly
     */
    Set<Integer> endTick() {
        Set<Integer> stuck = new LinkedHashSet<>();
        for (Event event : inFlight) {
            if (!event.down && !event.press.releaseDelivered && !held.containsKey(event.press.button)) {
                stuck.add(event.press.button);
            }
        }
        inFlight.clear();
        return stuck;
    }

    /**
     * Lets go of everything at once, with no event: a screen opened or the world went away.
     *
     * @return buttons to let go directly
     */
    Set<Integer> cut(String why) {
        Set<Integer> buttons = new LinkedHashSet<>();
        for (Event event : waiting) {
            buttons.add(event.press.button);
        }
        waiting.clear();
        for (Press press : held.values()) {
            press.cut = why;
            press.holders = 0;
            buttons.add(press.button);
        }
        held.clear();
        return buttons;
    }

    /** The latest press of a button, held or over, or null. */
    @Nullable
    Press latest(int button) {
        return latest.get(button);
    }
}
