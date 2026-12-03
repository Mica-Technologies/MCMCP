package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonObject;
import javax.annotation.Nullable;

/**
 * Where a {@code bringPlayer} trip found the player, how many times it moved them, and whether it put
 * them back (#235). No Minecraft class: this is the part of a trip that can be wrong without anything
 * failing, so it is unit-tested on its own.
 *
 * <p>The home is fixed once, when the trip is made and before the first move, and nothing on the trip
 * changes it: every hop is counted against it, and the return goes to it. A result says where home
 * was ({@code startedAt}) and whether the player is there again ({@code returnedHome}), so a caller
 * never has to work out from the camera positions where the player was left.
 */
public final class TripHome {

    /** How a trip ended for the player. */
    public enum Outcome {
        /** Not ended yet. */
        AWAY,
        /** Back where the trip found them. */
        HOME,
        /** A person took the player over during the trip, so they were left where the person has them. */
        PERSON_TOOK_OVER,
        /** Every attempt at the return failed: the player is still out. */
        STRANDED
    }

    public final double x;
    public final double y;
    public final double z;
    public final float yaw;
    public final float pitch;
    public final boolean flying;

    private int moves;
    private Outcome outcome = Outcome.AWAY;
    @Nullable
    private String why;
    /** Render sections rebuilt round home after the return (#242), or -1 when none were looked at. */
    private int sectionsRemeshed = -1;

    public TripHome(double x, double y, double z, float yaw, float pitch, boolean flying) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
        this.pitch = pitch;
        this.flying = flying;
    }

    /** A move the server accepted: the one out to the first camera, or a hop on to another. */
    public synchronized void moved() {
        moves++;
    }

    /** How many times the trip moved the player away from home, the move to the first camera included. */
    public synchronized int moves() {
        return moves;
    }

    public synchronized void returned() {
        outcome = Outcome.HOME;
        why = null;
    }

    public synchronized void personTookOver(String message) {
        outcome = Outcome.PERSON_TOOK_OVER;
        why = message;
    }

    public synchronized void stranded(String message) {
        outcome = Outcome.STRANDED;
        why = message;
    }

    public synchronized Outcome outcome() {
        return outcome;
    }

    /** Why the player is not home, or null. */
    @Nullable
    public synchronized String why() {
        return why;
    }

    public synchronized void sectionsRemeshed(int count) {
        sectionsRemeshed = count;
    }

    /** Whether the player was moved at all and is back home now. */
    public synchronized boolean isHome() {
        return outcome == Outcome.HOME;
    }

    /**
     * What a result says about the trip: {@code startedAt}, {@code hops}, {@code returnedHome}, and then
     * either {@code playerReturnedTo} (home, kept for callers that read it) or why they were not
     * returned ({@code playerNotReturned}).
     */
    public synchronized void report(JsonObject json) {
        json.add("startedAt", position());
        json.addProperty("hops", moves);
        json.addProperty("returnedHome", outcome == Outcome.HOME);
        if (outcome == Outcome.HOME) {
            json.add("playerReturnedTo", position());
            if (sectionsRemeshed > 0) {
                json.addProperty("sectionsRemeshedAtHome", sectionsRemeshed);
            }
        }
        else if (why != null) {
            json.addProperty("playerNotReturned", why);
        }
        else {
            json.addProperty("playerNotReturned", "The trip had not ended when this was reported.");
        }
    }

    /** Home as {x, y, z}, to two decimals. */
    public JsonObject position() {
        JsonObject json = new JsonObject();
        json.addProperty("x", Math.round(x * 100.0D) / 100.0D);
        json.addProperty("y", Math.round(y * 100.0D) / 100.0D);
        json.addProperty("z", Math.round(z * 100.0D) / 100.0D);
        return json;
    }
}
