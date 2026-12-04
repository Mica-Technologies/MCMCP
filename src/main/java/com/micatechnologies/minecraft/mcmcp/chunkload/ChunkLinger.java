package com.micatechnologies.minecraft.mcmcp.chunkload;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chunks MCMCP loaded for a screenshot's camera, left in memory for a short while after the call that
 * loaded them gives them back, instead of being unloaded at once.
 *
 * <p>A contact sheet goes back to the places it has drawn: a view facing the other way from the same
 * spot, the same views again in the next sheet a few seconds later. Each view's chunks were loaded
 * from disk, sent, given back and unloaded within the second, so every return loaded them all again,
 * and each load counts against the caller's per-minute budget (chunks.loadsPerMinutePerCaller). A
 * sheet of three remote views cost about 250 loads; the second or third sheet in a minute ran out of
 * budget and waited, for 25 to 45 s, for the oldest loads to age out of the minute, with every frame
 * still coming out right. Lingering here, a return finds its chunks in memory, which costs no load.
 *
 * <p>Bounded both ways: a chunk lingers for {@link #LINGER_MILLIS} at most (vanilla's autosave unloads
 * it sooner, as it does any chunk no player can see), and at most {@link #MAX_CHUNKS} linger at once,
 * the oldest going first. The governor unloads them all when the server is in trouble. A chunk a hold
 * takes again stops lingering and is the hold's to give back, as one it loaded.
 *
 * <p>No Minecraft class, so it is unit-tested on its own. Server thread only.
 */
public final class ChunkLinger {

    /** How long a camera's chunk stays loaded after it is given back: the budget's own window. */
    public static final long LINGER_MILLIS = 60_000L;

    /** Most chunks lingering at once: two sheets of a few remote views each. */
    public static final int MAX_CHUNKS = 512;

    private final long lingerMillis;
    private int maxChunks;
    /** Each place's expiry, oldest given back first. */
    private final LinkedHashMap<HoldLedger.Place, Long> until = new LinkedHashMap<>();

    public ChunkLinger() {
        this(LINGER_MILLIS, MAX_CHUNKS);
    }

    ChunkLinger(long lingerMillis, int maxChunks) {
        this.lingerMillis = lingerMillis;
        this.maxChunks = Math.max(0, maxChunks);
    }

    /**
     * Lets a chunk linger from now. One already lingering starts its time again, at the back of the line.
     *
     * @return chunks pushed out to make room, oldest first: the caller unloads them now
     */
    public List<HoldLedger.Place> add(HoldLedger.Place place, long nowMillis) {
        until.remove(place);
        List<HoldLedger.Place> pushedOut = new ArrayList<>();
        if (maxChunks == 0) {
            pushedOut.add(place);
            return pushedOut;
        }
        while (until.size() >= maxChunks) {
            Iterator<HoldLedger.Place> oldest = until.keySet().iterator();
            pushedOut.add(oldest.next());
            oldest.remove();
        }
        until.put(place, nowMillis + lingerMillis);
        return pushedOut;
    }

    /** Takes a chunk out of the line, when a hold takes it again. @return whether it was lingering */
    public boolean take(HoldLedger.Place place) {
        return until.remove(place) != null;
    }

    /** Whether a chunk is lingering. */
    public boolean contains(HoldLedger.Place place) {
        return until.containsKey(place);
    }

    /** The chunks whose time is up, taken out of the line: the caller unloads them. */
    public List<HoldLedger.Place> due(long nowMillis) {
        List<HoldLedger.Place> out = new ArrayList<>();
        for (Iterator<Map.Entry<HoldLedger.Place, Long>> it = until.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<HoldLedger.Place, Long> entry = it.next();
            if (entry.getValue() <= nowMillis) {
                out.add(entry.getKey());
                it.remove();
            }
        }
        return out;
    }

    /** Every lingering chunk, taken out of the line: the server is in trouble or stopping. */
    public List<HoldLedger.Place> drain() {
        List<HoldLedger.Place> out = new ArrayList<>(until.keySet());
        until.clear();
        return out;
    }

    public int size() {
        return until.size();
    }

    /** The cap now, read from the config on each add so a change takes effect without a restart. */
    public int maxChunks() {
        return maxChunks;
    }

    /**
     * Changes the cap. Lowering it pushes the oldest out at once.
     *
     * @return chunks pushed out, oldest first: the caller unloads them now
     */
    public List<HoldLedger.Place> setMaxChunks(int max) {
        maxChunks = Math.max(0, max);
        List<HoldLedger.Place> pushedOut = new ArrayList<>();
        Iterator<HoldLedger.Place> oldest = until.keySet().iterator();
        while (until.size() > maxChunks && oldest.hasNext()) {
            pushedOut.add(oldest.next());
            oldest.remove();
        }
        return pushedOut;
    }

    /** Seconds until the last lingering chunk's time is up; 0 when none linger. */
    public long secondsLeft(long nowMillis) {
        long last = 0;
        for (long expiry : until.values()) {
            last = Math.max(last, expiry);
        }
        return last <= nowMillis ? 0 : (last - nowMillis + 999) / 1000;
    }
}
