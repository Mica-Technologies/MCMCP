package com.micatechnologies.minecraft.mcmcp.jobs;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * How gently a job asked to run (#270): the TPS below which it waits, and how much it writes a step.
 *
 * <p>Builders paced large writes by hand: a few thousand cells, twenty seconds of watching the TPS, and on.
 * This is that loop. A step's size grows while the server stays at or above the floor, and is halved each
 * time it falls below, when the job also waits for it to come back.
 *
 * <p>A second, lower floor may apply while nobody who counts is online. The agent doing the building is
 * itself a player on the server, so "nobody online" never happens: the job names the players to leave out.
 *
 * <p>The server's own health limits apply on top, elsewhere: this can only make a job gentler than those.
 *
 * <p>Pure: it is told the TPS, who is online and the time.
 */
public final class JobPace {

    /** The highest floor: a healthy server reads a hair under 20, so a floor of 20 would never be met. */
    public static final double MAX_FLOOR = 19.5D;

    static final int MIN_BATCH = 64;
    static final int FIRST_BATCH = 512;
    static final int MAX_BATCH = 32_768;

    /** The batch at which a step timed by the clock runs its full time. */
    private static final int FULL_SLICE_BATCH = 4_096;
    private static final long MIN_SLICE_NANOS = 1_000_000L;

    /** How often a step may grow, by a quarter: as fast as the TPS, taken over five seconds, can answer. */
    static final long GROW_MILLIS = 1_000L;

    private final double minTps;
    /** The floor while nobody who counts is online, or a negative number for none of its own. */
    private final double aloneMinTps;
    private final Set<String> ignored = new HashSet<>();

    private int batch = FIRST_BATCH;
    private long grownMillis;
    private boolean waiting;
    private double tps = -1.0D;
    private double floor;
    private boolean alone;
    private long waitedMillis;
    private long waitingSince;

    JobPace(double minTps, double aloneMinTps, Collection<String> ignorePlayers) {
        this.minTps = minTps;
        this.aloneMinTps = aloneMinTps;
        this.floor = minTps;
        for (String name : ignorePlayers) {
            ignored.add(name.trim().toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Reads {@code pace: {minTps, aloneMinTps?, ignorePlayers?}}.
     *
     * @throws IllegalArgumentException with a message for the caller
     */
    @Nullable
    public static JobPace parse(@Nullable JsonObject pace) {
        if (pace == null) {
            return null;
        }
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : pace.entrySet()) {
            String key = entry.getKey();
            if (!"minTps".equals(key) && !"aloneMinTps".equals(key) && !"ignorePlayers".equals(key)) {
                throw new IllegalArgumentException("'pace' has no '" + key + "': it is {minTps, aloneMinTps, "
                    + "ignorePlayers}.");
            }
        }
        if (!pace.has("minTps")) {
            throw new IllegalArgumentException("'pace' needs minTps, the TPS below which the job waits.");
        }
        double minTps = floor(pace, "minTps");
        double alone = pace.has("aloneMinTps") ? floor(pace, "aloneMinTps") : -1.0D;
        List<String> ignore = Json.getStringList(pace, "ignorePlayers");
        if (alone > minTps) {
            throw new IllegalArgumentException("pace.aloneMinTps (" + alone + ") is over minTps (" + minTps
                + "): it is the looser floor, for while only ignorePlayers are online.");
        }
        if (!ignore.isEmpty() && alone < 0.0D) {
            throw new IllegalArgumentException("pace.ignorePlayers only matters with aloneMinTps, the floor while "
                + "nobody else is online. Give it too.");
        }
        return new JobPace(minTps, alone, ignore);
    }

    private static double floor(JsonObject pace, String key) {
        double value = Json.getDouble(pace, key, Double.NaN);
        if (!(value >= 1.0D && value <= MAX_FLOOR)) {
            throw new IllegalArgumentException("pace." + key + " is a TPS from 1 to " + MAX_FLOOR + ".");
        }
        return value;
    }

    /** The lowest floor this pace can apply. */
    public double lowestFloor() {
        return aloneMinTps >= 0.0D ? aloneMinTps : minTps;
    }

    /**
     * Before each step: whether the job must wait, given the server's TPS now and who is online.
     */
    synchronized boolean mustWait(double nowTps, Collection<String> online, long nowMillis) {
        tps = nowTps;
        alone = aloneMinTps >= 0.0D;
        for (String name : online) {
            if (!ignored.contains(name.toLowerCase(Locale.ROOT))) {
                alone = false;
                break;
            }
        }
        floor = alone ? aloneMinTps : minTps;
        if (nowTps < floor) {
            if (!waiting) {
                waiting = true;
                waitingSince = nowMillis;
                batch = Math.max(MIN_BATCH, batch / 2);
            }
            return true;
        }
        if (waiting) {
            waiting = false;
            waitedMillis += Math.max(0L, nowMillis - waitingSince);
            grownMillis = nowMillis;
        }
        else if (grownMillis == 0L) {
            grownMillis = nowMillis;
        }
        else if (nowMillis - grownMillis >= GROW_MILLIS) {
            batch = Math.min(MAX_BATCH, batch + Math.max(1, batch / 4));
            grownMillis = nowMillis;
        }
        return false;
    }

    /** Cells to write in the next step, at most {@code most}. */
    synchronized int batch(int most) {
        return Math.max(1, Math.min(most, batch));
    }

    /** How long the next step may run, for one that is cut by the clock and not by a count. */
    synchronized long sliceNanos(long most) {
        return Math.max(Math.min(MIN_SLICE_NANOS, most), (long) (most * Math.min(1.0D, batch / (double) FULL_SLICE_BATCH)));
    }

    /** What the job waits for, for its status message. */
    synchronized String describeWait() {
        return "TPS is " + round(tps) + ", under this job's floor of " + round(floor)
            + (alone || aloneMinTps < 0.0D ? "" : " while other players are online");
    }

    synchronized JsonObject toJson(long nowMillis) {
        JsonObject json = new JsonObject();
        json.addProperty("floorTps", floor);
        json.addProperty("alone", alone);
        json.addProperty("waiting", waiting);
        json.addProperty("cellsPerStep", batch);
        long waited = waitedMillis + (waiting ? Math.max(0L, nowMillis - waitingSince) : 0L);
        if (waited > 0L) {
            json.addProperty("waitedMs", waited);
        }
        return json;
    }

    private static double round(double value) {
        return Math.round(value * 10.0D) / 10.0D;
    }
}
