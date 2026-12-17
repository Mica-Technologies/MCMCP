package com.micatechnologies.minecraft.mcmcp.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What a world's undo folder holds, kept in memory: each point's number, who made it and its size.
 *
 * <h2>Why</h2>
 *
 * Deciding what to prune used to read the folder on every write: a directory listing, four file
 * sizes and one parsed listing file for each point there was (#254, #256). With 8,900 points that
 * was 5 to 11 seconds added to every write that left an undo point, on the caller's thread, and
 * most of the CPU of a long job. The decision needs three facts a point, none of which change once
 * it is saved, so they are read once and kept here.
 *
 * <p>No Minecraft class and no file is touched here: {@link UndoPoints} loads it, tells it of each
 * save and delete, and deletes the files of what {@link #prune} names.
 */
final class UndoIndex {

    /** The limits one prune keeps to. A count of 0 is no limit, as is {@code maxBytes} 0. */
    static final class Limits {

        /** Each owner's newest points kept ({@code undo.maxUndoPoints}). */
        final int perOwner;
        /** The newest points kept across every owner with one client name ({@code undo.maxUndoPointsPerClient}). */
        final int perClient;
        /** The newest points kept in the world ({@code undo.maxUndoPointsTotal}). */
        final int total;
        /** The bytes the world's points may take ({@code undo.maxUndoMegabytes}). */
        final long maxBytes;

        Limits(int perOwner, int perClient, int total, long maxBytes) {
            this.perOwner = perOwner;
            this.perClient = perClient;
            this.total = total;
            this.maxBytes = maxBytes;
        }
    }

    /** One undo point. */
    static final class Entry {

        final long number;
        final String owner;
        final String client;
        final long bytes;

        Entry(long number, String owner, String client, long bytes) {
            this.number = number;
            this.owner = owner == null ? "" : owner;
            this.client = client == null ? "" : client;
            this.bytes = bytes;
        }
    }

    /** What one prune decided: the points to delete, already taken out of the index. */
    static final class Plan {

        final List<Long> delete = new ArrayList<>();
        int bySize;
        int byOwner;
        int byClient;
        int byTotal;
        long newestBytes;
        boolean newestOverLimit;
    }

    /** Newest first: a point's number is the time it was made. */
    private final TreeMap<Long, Entry> entries = new TreeMap<>(Collections.<Long>reverseOrder());

    synchronized void put(Entry entry) {
        entries.put(entry.number, entry);
    }

    synchronized void remove(long number) {
        entries.remove(number);
    }

    synchronized boolean contains(long number) {
        return entries.containsKey(number);
    }

    synchronized int size() {
        return entries.size();
    }

    /** The numbers held, for comparing with what is on disk. */
    synchronized Set<Long> numbers() {
        return new HashSet<>(entries.keySet());
    }

    /**
     * Decides what goes, newest first, and forgets it.
     *
     * <p>Once one point does not fit in the size limit, every older one goes too, small or not: what
     * is kept is always an unbroken run of the newest writes, never a history with holes in it. The
     * newest point is kept whatever its size: dropping the write that was just made would leave
     * nothing to undo it with. Each count is over the points kept, so a point deleted for one limit
     * does not use up room in another.
     */
    synchronized Plan prune(Limits limits) {
        Plan plan = new Plan();
        long bytes = 0;
        boolean full = false;
        int kept = 0;
        Map<String, Integer> byOwner = new HashMap<>();
        Map<String, Integer> byClient = new HashMap<>();
        boolean first = true;
        for (Entry entry : entries.values()) {
            if (first) {
                plan.newestBytes = entry.bytes;
                plan.newestOverLimit = limits.maxBytes > 0 && entry.bytes > limits.maxBytes;
            }
            full = full || !first && limits.maxBytes > 0 && bytes + entry.bytes > limits.maxBytes;
            int ownerKept = byOwner.getOrDefault(entry.owner, 0);
            int clientKept = byClient.getOrDefault(entry.client, 0);
            if (full) {
                plan.bySize++;
                plan.delete.add(entry.number);
            }
            else if (limits.perOwner > 0 && ownerKept >= limits.perOwner) {
                plan.byOwner++;
                plan.delete.add(entry.number);
            }
            else if (limits.perClient > 0 && clientKept >= limits.perClient) {
                plan.byClient++;
                plan.delete.add(entry.number);
            }
            else if (limits.total > 0 && kept >= limits.total) {
                plan.byTotal++;
                plan.delete.add(entry.number);
            }
            else {
                bytes += entry.bytes;
                kept++;
                byOwner.put(entry.owner, ownerKept + 1);
                byClient.put(entry.client, clientKept + 1);
            }
            first = false;
        }
        for (Long number : plan.delete) {
            entries.remove(number);
        }
        return plan;
    }

    /**
     * The client name a point counts under, from its listing: the name recorded with it; for a point
     * from before names were recorded, its {@code by} label without the connection in brackets
     * ({@code "claude-code (c3)"} is {@code "claude-code"}); a companion player's points are the
     * player's. So the points short-lived connections left behind count together too.
     */
    static String clientOf(String ownerName, String owner, String by) {
        if (ownerName != null && !ownerName.isEmpty()) {
            return ownerName;
        }
        if (owner != null && owner.startsWith("player:")) {
            return owner;
        }
        if (by == null) {
            return "";
        }
        String label = by.trim();
        int via = label.lastIndexOf(" via ");
        if (via >= 0) {
            label = label.substring(via + 5);
        }
        int bracket = label.lastIndexOf(" (");
        return bracket > 0 && label.endsWith(")") ? label.substring(0, bracket) : label;
    }
}
