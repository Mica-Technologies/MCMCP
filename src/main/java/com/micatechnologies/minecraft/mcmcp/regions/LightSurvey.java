package com.micatechnologies.minecraft.mcmcp.regions;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import java.util.LinkedHashSet;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The tally behind {@code server_find_dark} (#267): every cell looked at by its block light, the darkest,
 * and a page of those under the limit. Block light and sky light are kept apart: the sky's goes at night,
 * so only block light says whether a place is lit.
 *
 * <p>Pure: numbers in, JSON out.
 */
public final class LightSurvey {

    /** Chunks named whose stored light looks cut or was never worked out. */
    private static final int LISTED_CHUNKS = 20;

    private final int below;
    private final long skip;
    private final int limit;
    private final long[] histogram = new long[16];
    private final JsonArray listed = new JsonArray();
    private final Set<Long> unsettled = new LinkedHashSet<>();
    private long checked;
    private long dark;
    private long darkInDaylight;
    private int lowest = 16;
    @Nullable
    private int[] lowestAt;
    /** Cells whose chunk was not loaded, so nothing is known of them. */
    public long unloaded;
    /** Named positions a person cannot stand in, with standable asked for. */
    public long notStandable;

    /**
     * @param below cells with less block light than this are dark
     * @param skip  dark cells already listed by earlier pages
     */
    public LightSurvey(int below, long skip, int limit) {
        this.below = below;
        this.skip = skip;
        this.limit = limit;
    }

    /** @return whether the cell is dark */
    public boolean cell(int x, int y, int z, int block, int sky) {
        checked++;
        histogram[Math.max(0, Math.min(15, block))]++;
        if (block < lowest) {
            lowest = block;
            lowestAt = new int[] {x, y, z};
        }
        if (block >= below) {
            return false;
        }
        if (sky >= below) {
            darkInDaylight++;
        }
        if (dark++ >= skip && listed.size() < limit) {
            JsonArray row = new JsonArray();
            row.add(x);
            row.add(y);
            row.add(z);
            row.add(block);
            row.add(sky);
            listed.add(row);
        }
        return true;
    }

    /** A cell whose stored light is less than its lit neighbour across a chunk border gives it. */
    public void unsettled(int chunkX, int chunkZ) {
        unsettled.add(ChunkKeys.of(chunkX, chunkZ));
    }

    /**
     * Whether stored light {@code own} is less than a neighbour with {@code neighbour} must have given a
     * cell that takes {@code opacity} of it: the light was not spread there.
     */
    public static boolean cut(int own, int neighbour, int opacity) {
        return neighbour - Math.max(1, opacity) > own;
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("below", below);
        json.addProperty("cellsChecked", checked);
        json.addProperty("darkCells", dark);
        if (darkInDaylight > 0L) {
            json.addProperty("darkButSkyLit", darkInDaylight);
        }
        if (lowestAt != null) {
            JsonObject least = new JsonObject();
            least.addProperty("blockLight", lowest);
            JsonArray at = new JsonArray();
            for (int value : lowestAt) {
                at.add(value);
            }
            least.add("at", at);
            json.add("lowest", least);
        }
        JsonArray counts = new JsonArray();
        for (long count : histogram) {
            counts.add(count);
        }
        json.add("histogram", counts);
        if (listed.size() > 0) {
            JsonArray columns = new JsonArray();
            for (String name : new String[] {"x", "y", "z", "blockLight", "skyLight"}) {
                columns.add(name);
            }
            JsonObject table = new JsonObject();
            table.add("columns", columns);
            table.add("rows", listed);
            json.add("dark", table);
        }
        if (skip + listed.size() < dark) {
            json.addProperty("next", skip + listed.size());
        }
        if (unloaded > 0L) {
            json.addProperty("unloadedCells", unloaded);
        }
        if (notStandable > 0L) {
            json.addProperty("notStandable", notStandable);
        }
        if (!unsettled.isEmpty()) {
            JsonArray chunks = new JsonArray();
            for (long chunk : unsettled) {
                if (chunks.size() >= LISTED_CHUNKS) {
                    break;
                }
                JsonArray at = new JsonArray();
                at.add(ChunkKeys.x(chunk));
                at.add(ChunkKeys.z(chunk));
                chunks.add(at);
            }
            JsonObject stale = new JsonObject();
            stale.addProperty("count", unsettled.size());
            stale.add("chunks", chunks);
            stale.addProperty("note", "The light stored in these chunks was cut at a chunk border or never worked "
                + "out, so cells here may read darker than they are. Run server_relight with load: true over "
                + "them, then look again.");
            json.add("unsettledChunks", stale);
        }
        return json;
    }
}
