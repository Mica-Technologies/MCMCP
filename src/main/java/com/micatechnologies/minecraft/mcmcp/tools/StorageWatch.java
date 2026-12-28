package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * How much room MCMCP's own files take on a server, measured now and then off the server thread, and a
 * word to whoever adds to them once it is a lot (#273).
 *
 * <p>Undo points, exports, import backups, uploads and dumps pile up with nobody looking. Every agent that
 * adds to them reads its results, so that is where it is said: a short {@code storageWarning}, at most once
 * per caller per {@link #REMIND_MILLIS}. It only says so; nothing is deleted here.
 *
 * <p>No Minecraft class: files and JSON.
 */
public final class StorageWatch {

    public static final StorageWatch SERVER = new StorageWatch();

    /** How often the folders are walked. */
    static final long MEASURE_MILLIS = 10L * 60_000L;

    /** How long one caller goes without being told again. */
    static final long REMIND_MILLIS = 30L * 60_000L;

    /** Callers remembered as told; the oldest is forgotten first. */
    private static final int MAX_CALLERS = 256;

    /** Kinds named in a warning, largest first. */
    private static final int LISTED_KINDS = 3;

    /** Tools that write files of MCMCP's own. A write is told by the undo point in its result instead. */
    private static final Set<String> ADDS_FILES = new HashSet<>(Arrays.asList("server_export_regions",
        "server_import_regions", "server_regen_chunks", "game_put_file", "game_dump_registries", "game_cpu_sample",
        "game_heap_histogram", "server_plan_view", "server_job_submit"));

    /** One measurement. */
    static final class Snapshot {
        final long atMillis;
        final long totalBytes;
        final long freeBytes;
        final long diskBytes;
        /** {@code {kind, bytes, items}}, largest first, kinds that hold nothing left out. */
        final List<JsonObject> kinds;

        Snapshot(long atMillis, long totalBytes, long freeBytes, long diskBytes, List<JsonObject> kinds) {
            this.atMillis = atMillis;
            this.totalBytes = totalBytes;
            this.freeBytes = freeBytes;
            this.diskBytes = diskBytes;
            this.kinds = kinds;
        }
    }

    @Nullable
    private volatile Snapshot latest;

    private final Map<String, Long> told = new LinkedHashMap<>();

    /** Walks the folders if the last walk is old enough. Never on the server thread: it reads the disk. */
    public void measureIfDue(File game, long nowMillis) {
        Snapshot last = latest;
        if (last != null && nowMillis - last.atMillis < MEASURE_MILLIS) {
            return;
        }
        try {
            latest = measure(GameStorage.usage(game), game.getUsableSpace(), game.getTotalSpace(), nowMillis);
        }
        catch (Exception e) {
            Mcmcp.LOGGER.debug("MCMCP could not measure its files", e);
        }
    }

    static Snapshot measure(JsonArray usage, long freeBytes, long diskBytes, long nowMillis) {
        long total = 0L;
        List<JsonObject> kinds = new ArrayList<>();
        for (JsonElement element : usage) {
            JsonObject row = element.getAsJsonObject();
            long bytes = Json.getLong(row, "bytes", 0L);
            total += bytes;
            if (bytes > 0L) {
                JsonObject kind = new JsonObject();
                kind.addProperty("kind", Json.getString(row, "kind", "?"));
                kind.addProperty("bytes", bytes);
                kind.addProperty("items", Json.getLong(row, "items", 0L));
                kinds.add(kind);
            }
        }
        kinds.sort((a, b) -> Long.compare(b.get("bytes").getAsLong(), a.get("bytes").getAsLong()));
        return new Snapshot(nowMillis, total, freeBytes, diskBytes, kinds);
    }

    void set(@Nullable Snapshot snapshot) {
        latest = snapshot;
    }

    /** For a server that stopped: the next one measures afresh and tells everyone again. */
    public void reset() {
        latest = null;
        synchronized (told) {
            told.clear();
        }
    }

    /** For {@code game_health}: the totals whatever they are, or null before the first measurement. */
    @Nullable
    public JsonObject toJson(long nowMillis) {
        Snapshot now = latest;
        if (now == null) {
            return null;
        }
        JsonObject json = new JsonObject();
        json.addProperty("totalBytes", now.totalBytes);
        json.add("kinds", array(now.kinds, now.kinds.size()));
        json.addProperty("measuredSecondsAgo", Math.max(0L, (nowMillis - now.atMillis) / 1000L));
        return json;
    }

    /** Whether a finished call may have added files of MCMCP's own. */
    static boolean addsFiles(@Nullable String tool, @Nullable JsonObject result) {
        return ADDS_FILES.contains(tool) || result != null && result.has("undoPoint");
    }

    /**
     * The warning for {@code caller}, or null when there is nothing to warn of or they were told lately.
     *
     * @param warnBytes       MCMCP's files' size to warn from, 0 for never
     * @param warnFreePercent the share of the disk left to warn below, 0 for never
     * @param companion       whether the caller is a player's companion, who cannot run game_storage
     */
    @Nullable
    JsonObject warning(String caller, long nowMillis, long warnBytes, int warnFreePercent, boolean companion) {
        Snapshot now = latest;
        if (now == null) {
            return null;
        }
        boolean large = warnBytes > 0L && now.totalBytes >= warnBytes;
        boolean full = warnFreePercent > 0 && now.diskBytes > 0L
            && now.freeBytes * 100.0D / now.diskBytes < warnFreePercent;
        if (!large && !full) {
            return null;
        }
        synchronized (told) {
            Long before = told.get(caller);
            if (before != null && nowMillis - before < REMIND_MILLIS) {
                return null;
            }
            told.remove(caller);
            told.put(caller, nowMillis);
            if (told.size() > MAX_CALLERS) {
                told.remove(told.keySet().iterator().next());
            }
        }
        JsonObject json = new JsonObject();
        json.addProperty("message", (large ? "MCMCP's own files on this server take " + size(now.totalBytes)
            + ", over the " + size(warnBytes) + " set to warn at" : "The server's disk has only "
            + size(now.freeBytes) + " free") + ". Tell your user, and remove what is no longer needed: "
            + (companion ? "your region exports with server_remove_export (server_list_exports lists them). The rest "
                + "is for an operator, with game_storage."
                : "game_storage op 'expire' by kind and age, or one export with server_remove_export."));
        json.addProperty("totalBytes", now.totalBytes);
        json.addProperty("freeBytes", now.freeBytes);
        json.add("largest", array(now.kinds, LISTED_KINDS));
        return json;
    }

    private static JsonArray array(List<JsonObject> kinds, int most) {
        JsonArray array = new JsonArray();
        for (int i = 0; i < Math.min(most, kinds.size()); i++) {
            array.add(kinds.get(i));
        }
        return array;
    }

    static String size(long bytes) {
        return bytes >= 1L << 30 ? Math.round(bytes / 107374182.4D) / 10.0D + " GB" : (bytes >> 20) + " MB";
    }
}
