package com.micatechnologies.minecraft.mcmcp.game;

import java.util.EnumMap;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * When to tell people the server's health changed, and what to say (#133).
 *
 * <p>The rule: announce the level the server is at whenever it is not the one last announced, but
 * never the same level twice within the interval. Asked again later — the watchdog asks every second —
 * a level held back by the interval is announced once the interval is over, if the server is still at
 * it. So a server hovering at a threshold costs one line per level per interval, and ops are never left
 * believing an old announcement after the server settles somewhere else. Nothing is said while the
 * server stays healthy: OK is announced only after trouble was.
 *
 * <p>Pure: fed levels and times, it answers.
 */
public final class HealthAlerts {

    private final Map<ServerLoad.Level, Long> lastSent = new EnumMap<>(ServerLoad.Level.class);
    private ServerLoad.Level announced = ServerLoad.Level.OK;

    /**
     * @return the level to announce now, or null for nothing
     */
    @Nullable
    public synchronized ServerLoad.Level poll(ServerLoad.Level current, long nowMillis, long intervalMillis) {
        // A server paused on purpose is not news, and it pauses every time the last player leaves (#158).
        if (current == announced || current == ServerLoad.Level.IDLE) {
            return null;
        }
        Long last = lastSent.get(current);
        if (last != null && nowMillis - last < intervalMillis) {
            return null;
        }
        lastSent.put(current, nowMillis);
        announced = current;
        return current;
    }

    /** The server stopped: the next one starts with nothing announced. */
    public synchronized void reset() {
        lastSent.clear();
        announced = ServerLoad.Level.OK;
        chattedTrouble = false;
    }

    /** Whether a trouble line went to chat and its "back to OK" has not yet. */
    private boolean chattedTrouble;

    /**
     * Whether an announcement goes to operators' chat as well as to MCP sessions (#222).
     *
     * <p>A busy server that MCMCP has nothing running on is the players' and the mods' business, and a
     * line about it every interval was noise to the people on it. So trouble is said in chat only while
     * MCMCP has something going ({@code mcmcpActive}), except a stall, which is worth saying whoever
     * caused it; and "back to OK" only after a trouble line that chat was shown. MCP sessions are told
     * every change either way.
     */
    public synchronized boolean toChat(ServerLoad.Level level, boolean mcmcpActive) {
        if (level == ServerLoad.Level.OK) {
            boolean show = chattedTrouble;
            chattedTrouble = false;
            return show;
        }
        if (level == ServerLoad.Level.STALLED || mcmcpActive) {
            chattedTrouble = true;
            return true;
        }
        return false;
    }

    /**
     * The chat line for {@code level}, without colour.
     *
     * @param realTps   ticks finished a second by the wall clock, or negative when not known
     * @param topCaller the MCMCP call that has run longest, as "who: tool (N s)", or null
     * @param dumpPath  where the stall's stacks went, or null
     */
    public static String message(ServerLoad.Level level, double mspt, double realTps, double heapPercent,
                                 long stalledSeconds, @Nullable String topCaller, @Nullable String dumpPath) {
        return message(level, mspt, realTps, heapPercent, stalledSeconds, null, topCaller, dumpPath);
    }

    /**
     * As above, with {@code hitch}: the long tick just behind the change, as "a 2.1 s tick, 1.9 s of it
     * saving the world", or null when there was none.
     */
    public static String message(ServerLoad.Level level, double mspt, double realTps, double heapPercent,
                                 long stalledSeconds, @Nullable String hitch, @Nullable String topCaller,
                                 @Nullable String dumpPath) {
        // The real TPS when it is known: a server that stops between quick ticks has a short mean tick,
        // and the TPS that implies is not the one players see.
        String numbers = "mean tick " + ServerLoad.round1(mspt) + " ms"
            + (realTps >= 0.0D ? ", real TPS " + ServerLoad.round1(realTps)
                : " (" + ServerLoad.round1(ServerLoad.tps(mspt)) + " TPS)")
            + ", heap " + Math.round(heapPercent) + "%";
        StringBuilder text = new StringBuilder("[MCMCP] ");
        switch (level) {
            case OK:
                return text.append("Server health is back to OK: ").append(numbers).append('.').toString();
            case THROTTLED:
                text.append("Server is slow: ").append(numbers)
                    .append(". MCMCP holds back background jobs until it recovers.");
                break;
            case PAUSED:
                text.append("Server is overloaded: ").append(numbers)
                    .append(". MCMCP refuses calls that change the world and holds back jobs until it recovers.");
                break;
            case IDLE:
                text.append("Server is paused on purpose; MCMCP refuses calls that change the world until it ticks.");
                break;
            default:
                text.append("Server thread stalled: no tick in ").append(stalledSeconds).append(" s.");
                if (dumpPath != null) {
                    text.append(" Stacks are in ").append(dumpPath).append('.');
                }
                text.append(" MCMCP refuses calls that change the world.");
                break;
        }
        if (hitch != null) {
            text.append(" Just before: ").append(hitch).append('.');
        }
        if (topCaller != null) {
            text.append(" Longest MCMCP call: ").append(topCaller).append('.');
        }
        return text.append(" /mcmcp estop stops every MCMCP change.").toString();
    }
}
