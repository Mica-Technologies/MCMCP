package com.micatechnologies.minecraft.mcmcp.mcp;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * When a person last touched each player's keyboard or mouse, as their own client saw it.
 *
 * <p>An agent that moves a player while a person is playing them takes the game out of the person's
 * hands, and a camera trip that comes back puts them where they were a minute ago. The client is the
 * only side that can tell a person's input from an agent's, so it reports it: in its own JVM in
 * singleplayer, over the companion ({@code TYPE_INPUT}) on a server. Teleports wait until the player
 * has been left alone for {@link #QUIET_MILLIS}.
 *
 * <p>Pure and synchronized, so it is unit-tested directly; names are matched without case.
 */
public final class HumanPresence {

    /** How long after a person's last input a player counts as theirs. */
    public static final long QUIET_MILLIS = 10_000L;

    private static final HumanPresence INSTANCE = new HumanPresence();

    private final Map<String, Long> lastInput = new HashMap<>();

    /** The one the game uses is {@link #get()}; tests make their own. */
    HumanPresence() {
    }

    public static HumanPresence get() {
        return INSTANCE;
    }

    /** A person pressed a key or moved the mouse in {@code player}'s game. */
    public synchronized void note(String player, long nowMillis) {
        lastInput.put(player.toLowerCase(Locale.ROOT), nowMillis);
    }

    /** When a person last gave {@code player} input, or 0 when never. */
    public synchronized long lastInputMillis(String player) {
        Long last = lastInput.get(player.toLowerCase(Locale.ROOT));
        return last == null ? 0L : last;
    }

    /** How long until {@code player} has been left alone for {@link #QUIET_MILLIS}: 0 when they have. */
    public synchronized long millisUntilQuiet(String player, long nowMillis) {
        long last = lastInputMillis(player);
        return last == 0L ? 0L : Math.max(0L, last + QUIET_MILLIS - nowMillis);
    }

    /** Whether a person gave {@code player} input after {@code sinceMillis}. */
    public synchronized boolean touchedSince(String player, long sinceMillis) {
        return lastInputMillis(player) > sinceMillis;
    }

    /**
     * Why a tool may not move {@code player} now, or null if it may: a person was playing them within
     * the last {@link #QUIET_MILLIS}.
     */
    @javax.annotation.Nullable
    public synchronized String refusal(String player, long nowMillis) {
        long wait = millisUntilQuiet(player, nowMillis);
        if (wait <= 0L) {
            return null;
        }
        return "A person was playing " + player + " " + ((nowMillis - lastInputMillis(player)) / 1000L)
            + " s ago, so they were not moved: an agent moves a player only once the keyboard and mouse have "
            + "been left alone for " + (QUIET_MILLIS / 1000L) + " s. Try again in " + ((wait + 999L) / 1000L)
            + " s, or ask them to use /mcmcp lease hold while they play.";
    }
}
