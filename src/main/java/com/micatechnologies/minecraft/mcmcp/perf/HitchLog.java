package com.micatechnologies.minecraft.mcmcp.perf;

import com.google.gson.JsonObject;
import javax.annotation.Nullable;

/**
 * The server's recent long ticks and what was seen happening in them (#269).
 *
 * <p>Two uses. A health report can name a cause: "saving the world", "214 chunks loaded", rather than
 * whichever MCMCP call happened to be open. And the overload guard can tell one hitch with a healthy
 * server on both sides of it from a server in trouble: a lone long tick is left out of what the guard
 * measures, so an autosave no longer refuses writes for the half minute it takes a five-second average
 * and a recovery window to forget it. A second long tick within {@link #LONE_WINDOW_NANOS} is a
 * pattern, not an accident, and counts in full, as does a tick too long to excuse.
 *
 * <p>Pure: fed ticks and times. Written by the server thread; the summaries may be read from any thread.
 */
public final class HitchLog {

    public static final HitchLog SERVER = new HitchLog();

    /** A tick this long is a hitch: ten ticks' worth. Shorter ones cannot trip the guard alone. */
    public static final long HITCH_NANOS = 500_000_000L;

    /** Two hitches closer together than this are both counted. */
    public static final long LONE_WINDOW_NANOS = 30_000_000_000L;

    /** A tick longer than this is never excused, however alone it was. */
    static final long INEXCUSABLE_NANOS = 5_000_000_000L;

    /** Share of a tick the save must take to be named as what made it long. */
    private static final double MAIN_SHARE = 0.5D;

    /** Chunk loads in one tick worth naming. */
    static final int MANY_LOADS = 20;

    /** One hitch. */
    public static final class Hitch {
        public final long endedNanos;
        public final long tookNanos;
        public final long saveNanos;
        public final int chunkLoads;
        public final int pendingTileEntities;

        Hitch(long endedNanos, long tookNanos, long saveNanos, int chunkLoads, int pendingTileEntities) {
            this.endedNanos = endedNanos;
            this.tookNanos = tookNanos;
            this.saveNanos = saveNanos;
            this.chunkLoads = chunkLoads;
            this.pendingTileEntities = pendingTileEntities;
        }

        /** "autosave", "chunkLoading" or "unknown". */
        public String cause() {
            if (saveNanos >= tookNanos * MAIN_SHARE) {
                return "autosave";
            }
            return chunkLoads >= MANY_LOADS ? "chunkLoading" : "unknown";
        }

        /** "a 2.1 s tick, 1.9 s of it saving the world". */
        public String describe() {
            StringBuilder text = new StringBuilder("a ").append(seconds(tookNanos)).append(" s tick");
            String cause = cause();
            if ("autosave".equals(cause)) {
                text.append(", ").append(seconds(saveNanos)).append(" s of it saving the world");
            }
            else if ("chunkLoading".equals(cause)) {
                text.append(" in which ").append(chunkLoads).append(" chunks loaded");
            }
            else {
                text.append(", cause not seen (game_cpu_sample with only_over_ms finds it)");
            }
            return text.toString();
        }

        JsonObject toJson(long nowNanos) {
            JsonObject json = new JsonObject();
            json.addProperty("ms", tookNanos / 1_000_000L);
            json.addProperty("secondsAgo", Math.max(0L, (nowNanos - endedNanos) / 1_000_000_000L));
            json.addProperty("cause", cause());
            if (saveNanos > 0L) {
                json.addProperty("saveMs", saveNanos / 1_000_000L);
            }
            json.addProperty("chunkLoads", chunkLoads);
            if (pendingTileEntities > 0) {
                json.addProperty("pendingTileEntities", pendingTileEntities);
            }
            return json;
        }

        private static double seconds(long nanos) {
            return Math.round(nanos / 1.0e8D) / 10.0D;
        }
    }

    @Nullable
    private volatile Hitch last;
    @Nullable
    private volatile Hitch previous;

    /** One finished tick. The server thread, once a tick; does nothing for one that was not long. */
    public synchronized void tick(long tookNanos, long endedNanos, long saveNanos, int chunkLoads,
                                  int pendingTileEntities) {
        if (tookNanos < HITCH_NANOS) {
            return;
        }
        previous = last;
        last = new Hitch(endedNanos, tookNanos, Math.min(saveNanos, tookNanos), chunkLoads, pendingTileEntities);
    }

    /** The latest hitch, when it ended within {@code withinNanos}; null otherwise. */
    @Nullable
    public Hitch recent(long nowNanos, long withinNanos) {
        Hitch hitch = last;
        return hitch != null && nowNanos - hitch.endedNanos <= withinNanos ? hitch : null;
    }

    /**
     * The hitch the guard should leave out of its measurements now: the latest one, if it stands alone
     * and is not too long to excuse. Null when there is none, or it counts.
     */
    @Nullable
    public synchronized Hitch excused(long nowNanos) {
        Hitch hitch = recent(nowNanos, LONE_WINDOW_NANOS);
        if (hitch == null || hitch.tookNanos > INEXCUSABLE_NANOS) {
            return null;
        }
        Hitch before = previous;
        return before != null && hitch.endedNanos - before.endedNanos <= LONE_WINDOW_NANOS ? null : hitch;
    }

    /**
     * The mean of {@code tickNanos} in milliseconds, leaving out the one that is {@code excused}: the
     * longest, when it is about as long. Another as long as a hitch still counts.
     */
    public static double meanMillis(long[] tickNanos, @Nullable Hitch excused) {
        long total = 0L;
        long longest = 0L;
        for (long nanos : tickNanos) {
            total += nanos;
            longest = Math.max(longest, nanos);
        }
        int count = tickNanos.length;
        // Vanilla's figure for a tick is a hair off the recorder's, so it is matched by size.
        if (excused != null && count > 1 && longest >= HITCH_NANOS * 9L / 10L) {
            total -= longest;
            count--;
        }
        return count == 0 ? 0.0D : total / (double) count / 1.0e6D;
    }

    /**
     * {@code tps} with the time an excused hitch took out of the window it was measured over, beyond
     * the 50 ms a tick is owed.
     *
     * @param windowNanos the span the rate was taken over, ending now
     */
    public static double tpsWithout(double tps, long windowNanos, long nowNanos, @Nullable Hitch excused) {
        if (excused == null || tps < 0.0D || windowNanos <= 0L) {
            return tps;
        }
        long endedAgo = nowNanos - excused.endedNanos;
        if (endedAgo >= windowNanos) {
            return tps;
        }
        long inside = Math.min(excused.tookNanos, windowNanos - endedAgo) - 50_000_000L;
        long left = windowNanos - Math.max(0L, inside);
        if (left < 250_000_000L) {
            // The hitch is nearly all there is to see: no evidence yet that the server is slow.
            return 20.0D;
        }
        return Math.min(20.0D, tps * windowNanos / left);
    }

    /** For {@code server_tick_stats}: the last hitch, and whether the guard left it out. Null when none is recent. */
    @Nullable
    public synchronized JsonObject toJson(long nowNanos, long withinNanos) {
        Hitch hitch = recent(nowNanos, withinNanos);
        if (hitch == null) {
            return null;
        }
        JsonObject json = hitch.toJson(nowNanos);
        Hitch before = previous;
        if (before != null && nowNanos - before.endedNanos <= withinNanos) {
            json.add("before", before.toJson(nowNanos));
        }
        return json;
    }

    public synchronized void reset() {
        last = null;
        previous = null;
    }
}
