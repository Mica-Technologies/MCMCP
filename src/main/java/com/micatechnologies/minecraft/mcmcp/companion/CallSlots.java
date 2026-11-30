package com.micatechnologies.minecraft.mcmcp.companion;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * One companion player's call slots ({@code companion.maxConcurrentCalls}), shared fairly between the
 * agents and scripts driving that player (#234).
 *
 * <p>The slots were first come, first served, and a full set was refused. Six agents running worker
 * pools refilled every slot the moment one freed, and a script retrying once a second almost never
 * landed: a long job that was the user's first priority made 4% in hours. Now a call that finds the
 * slots full waits its turn (up to its wait, {@code companion.slotWaitSeconds} by default), and a slot
 * that frees goes to the waiting call with the highest priority, then to the caller with the fewest
 * calls running, then to whoever has waited longest. A call that arrives while others wait queues
 * behind them rather than taking a slot they were waiting for.
 *
 * <p>Pure: it decides, and the caller starts and refuses calls outside its lock.
 */
public final class CallSlots {

    /** How urgent a caller says its call is: in {@code _meta}, {@code "mcmcp/priority"}. */
    public enum Priority {
        LOW, NORMAL, HIGH;

        public static Priority parse(@Nullable String text) {
            if (text != null) {
                for (Priority priority : values()) {
                    if (priority.name().equalsIgnoreCase(text.trim())) {
                        return priority;
                    }
                }
            }
            return NORMAL;
        }

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** One call, waiting or running. */
    public static final class Ticket {
        public final String caller;
        public final String label;
        public final String tool;
        public final Priority priority;
        public final long arrivedMillis;
        final long deadlineMillis;
        final long seq;
        /** When it started, or 0 while it waits. */
        public long startedMillis;
        /** Runs the call, once it has a slot. */
        public final Runnable start;
        /** Answers the call as refused, when its wait ends without a slot. Set by whoever made it. */
        @Nullable
        public volatile Runnable refused;
        /** The session it came on and its request id, so a cancel or a closed session can find it. */
        @Nullable
        public volatile String sessionKey;
        @Nullable
        public volatile String requestId;

        public Ticket(String caller, String label, String tool, Priority priority, long arrivedMillis,
                      long waitMillis, Runnable start) {
            this.caller = caller;
            this.label = label;
            this.tool = tool;
            this.priority = priority;
            this.arrivedMillis = arrivedMillis;
            this.deadlineMillis = arrivedMillis + Math.max(0L, waitMillis);
            this.seq = SEQ.incrementAndGet();
            this.start = start;
        }

        /** How long it waited for its slot, or has waited so far. */
        public long waitedMillis(long nowMillis) {
            return (startedMillis > 0L ? startedMillis : nowMillis) - arrivedMillis;
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong SEQ = new java.util.concurrent.atomic.AtomicLong();

    private final List<Ticket> running = new ArrayList<>();
    private final List<Ticket> waiting = new ArrayList<>();

    /**
     * A call asks for a slot.
     *
     * @return the calls to start now, perhaps this one; empty and this one not waiting when it is refused
     *     (no slot, and no wait), which {@link #isWaiting} tells apart from queued
     */
    public synchronized List<Ticket> offer(Ticket ticket, int capacity, long nowMillis) {
        waiting.add(ticket);
        List<Ticket> start = drain(capacity, nowMillis);
        if (!start.contains(ticket) && ticket.deadlineMillis <= nowMillis) {
            waiting.remove(ticket);
        }
        return start;
    }

    public synchronized boolean isWaiting(Ticket ticket) {
        return waiting.contains(ticket);
    }

    /** A call ended: its slot goes to the next waiting call. @return the calls to start now */
    public synchronized List<Ticket> finished(Ticket ticket, int capacity, long nowMillis) {
        running.remove(ticket);
        return drain(capacity, nowMillis);
    }

    /** The waiting calls whose wait is over, removed: the caller refuses them. */
    public synchronized List<Ticket> expire(long nowMillis) {
        List<Ticket> over = new ArrayList<>();
        for (Iterator<Ticket> it = waiting.iterator(); it.hasNext(); ) {
            Ticket ticket = it.next();
            if (ticket.deadlineMillis <= nowMillis) {
                it.remove();
                over.add(ticket);
            }
        }
        return over;
    }

    /**
     * The waiting calls of one session, removed: all of them, or only the request {@code requestId}.
     * A call cancelled or whose session closed before its turn must never run later, with nobody
     * waiting for it (#229's lesson).
     */
    public synchronized List<Ticket> removeWaiting(String sessionKey, @Nullable String requestId) {
        List<Ticket> removed = new ArrayList<>();
        for (Iterator<Ticket> it = waiting.iterator(); it.hasNext(); ) {
            Ticket ticket = it.next();
            if (sessionKey.equals(ticket.sessionKey) && (requestId == null || requestId.equals(ticket.requestId))) {
                it.remove();
                removed.add(ticket);
            }
        }
        return removed;
    }

    /** Whether a session has a call waiting for a slot: it is not idle, though nothing of it runs. */
    public synchronized boolean hasWaiting(String sessionKey) {
        for (Ticket ticket : waiting) {
            if (sessionKey.equals(ticket.sessionKey)) {
                return true;
            }
        }
        return false;
    }

    /** Every waiting call, removed: the player left. */
    public synchronized List<Ticket> clearWaiting() {
        List<Ticket> all = new ArrayList<>(waiting);
        waiting.clear();
        return all;
    }

    public synchronized int runningCount() {
        return running.size();
    }

    public synchronized int waitingCount() {
        return waiting.size();
    }

    private List<Ticket> drain(int capacity, long nowMillis) {
        List<Ticket> start = new ArrayList<>();
        while (running.size() < capacity && !waiting.isEmpty()) {
            Ticket next = best();
            waiting.remove(next);
            next.startedMillis = Math.max(1L, nowMillis);
            running.add(next);
            start.add(next);
        }
        return start;
    }

    /** Highest priority, then the caller with fewest calls running, then the longest waiting. */
    private Ticket best() {
        Map<String, Integer> byCaller = new HashMap<>();
        for (Ticket ticket : running) {
            byCaller.merge(ticket.caller, 1, Integer::sum);
        }
        Ticket best = null;
        for (Ticket ticket : waiting) {
            if (best == null) {
                best = ticket;
                continue;
            }
            int byPriority = ticket.priority.compareTo(best.priority);
            if (byPriority != 0) {
                best = byPriority > 0 ? ticket : best;
                continue;
            }
            int mine = byCaller.getOrDefault(ticket.caller, 0);
            int theirs = byCaller.getOrDefault(best.caller, 0);
            if (mine != theirs) {
                best = mine < theirs ? ticket : best;
                continue;
            }
            best = ticket.seq < best.seq ? ticket : best;
        }
        return best;
    }

    /** Who holds the slots and who waits, for people to read (#234). */
    public synchronized JsonObject toJson(long nowMillis) {
        JsonObject json = new JsonObject();
        json.add("running", list(running, nowMillis, true));
        if (!waiting.isEmpty()) {
            json.add("waiting", list(waiting, nowMillis, false));
        }
        return json;
    }

    private static JsonArray list(List<Ticket> tickets, long nowMillis, boolean running) {
        JsonArray array = new JsonArray();
        for (Ticket ticket : tickets) {
            JsonObject item = new JsonObject();
            item.addProperty("caller", ticket.label);
            item.addProperty("tool", ticket.tool);
            if (ticket.priority != Priority.NORMAL) {
                item.addProperty("priority", ticket.priority.id());
            }
            item.addProperty(running ? "runningSeconds" : "waitingSeconds",
                Math.max(0L, (nowMillis - (running ? ticket.startedMillis : ticket.arrivedMillis)) / 1000L));
            array.add(item);
        }
        return array;
    }
}
