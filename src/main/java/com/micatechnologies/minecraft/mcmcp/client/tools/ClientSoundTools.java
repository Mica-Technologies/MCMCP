package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.client.SoundWatch;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.util.List;
import java.util.Locale;

/**
 * {@code client_sounds}: the sounds this client is playing and has recently asked for, started and
 * stopped, muted or not (#221). {@link SoundWatch} keeps the record.
 */
public final class ClientSoundTools {

    static final int DEFAULT_RECENT_SECONDS = 30;
    static final int MAX_RECENT_SECONDS = 600;
    static final int MAX_WAIT_MS = 60_000;
    /** The most events listed; the newest are kept. */
    static final int MAX_EVENTS = 100;

    private ClientSoundTools() {
    }

    public static void register() {
        SoundWatch.register();
        McpRegistry.registerTool(McpTool.named("client_sounds")
            .title("List sounds playing")
            .description("The sounds this client is playing now and what happened to sounds recently: "
                + "'requested' (the game was asked to play it, even when muted), 'started' and 'stopped'. Each "
                + "with its sound id, category, volume, pitch, position, whether it repeats and its class. A "
                + "muted client (sound_master 0) plays nothing, so vanilla and Forge sounds show only as "
                + "requested; Immersive Vehicles' sounds, which it plays on OpenAL itself, are read from it and "
                + "show as playing either way. Other mods that drive OpenAL themselves are not seen. 'waitFor' "
                + "blocks until a sound whose id contains that text is requested or starts.")
            .schema(JsonSchema.object()
                .string("filter", "Only sounds whose id contains this text, ignoring case.")
                .integer("recentSeconds", "How far back to list events. Default " + DEFAULT_RECENT_SECONDS + ".", 0,
                    MAX_RECENT_SECONDS)
                .string("waitFor", "Wait until a sound whose id contains this text is requested or starts, then "
                    + "answer.")
                .integer("timeoutMs", "With waitFor: the longest to wait. Default 10000.", 0, MAX_WAIT_MS)
                .build())
            .clientOnly()
            .readOnly()
            .offGameThread()
            .handler(ClientSoundTools::sounds)
            .build());
    }

    private static ToolResult sounds(ToolContext context) throws Exception {
        final String filter = lower(context.getString("filter", null));
        final String waitFor = lower(context.getString("waitFor", null));
        final int recentSeconds = context.getBoundedInt("recentSeconds", DEFAULT_RECENT_SECONDS, 0, MAX_RECENT_SECONDS);
        final long started = System.currentTimeMillis();
        boolean waited = false;
        boolean met = false;
        if (waitFor != null) {
            waited = true;
            long deadline = started + context.getBoundedInt("timeoutMs", 10_000, 0, MAX_WAIT_MS);
            while (true) {
                boolean seen = context.onGameThread(() -> {
                    for (SoundWatch.Event event : SoundWatch.since(started - 1)) {
                        if (!"stopped".equals(event.what) && matches(event.sound, waitFor)) {
                            return true;
                        }
                    }
                    return false;
                });
                if (seen) {
                    met = true;
                    break;
                }
                if (System.currentTimeMillis() >= deadline) {
                    break;
                }
                context.getCancellation().throwIfCancelled();
                Thread.sleep(100L);
            }
        }
        final boolean conditionMet = met;
        final boolean didWait = waited;
        JsonObject json = context.onGameThread(() -> {
            JsonObject result = new JsonObject();
            float master = SoundWatch.masterVolume();
            result.addProperty("masterVolume", Math.round(master * 100.0D) / 100.0D);
            JsonArray playing = new JsonArray();
            for (JsonObject sound : SoundWatch.playing()) {
                if (filter == null || matches(sound, filter)) {
                    playing.add(sound);
                }
            }
            result.add("playing", playing);
            List<SoundWatch.Event> events = SoundWatch.since(System.currentTimeMillis() - recentSeconds * 1000L);
            JsonArray recent = new JsonArray();
            int skipped = 0;
            long now = System.currentTimeMillis();
            int matching = 0;
            for (SoundWatch.Event event : events) {
                if (filter == null || matches(event.sound, filter)) {
                    matching++;
                }
            }
            for (SoundWatch.Event event : events) {
                if (filter != null && !matches(event.sound, filter)) {
                    continue;
                }
                if (matching - skipped > MAX_EVENTS) {
                    skipped++;
                    continue;
                }
                JsonObject item = new JsonObject();
                item.addProperty("event", event.what);
                item.addProperty("agoMs", now - event.millis);
                for (java.util.Map.Entry<String, com.google.gson.JsonElement> field : event.sound.entrySet()) {
                    item.add(field.getKey(), field.getValue());
                }
                recent.add(item);
            }
            result.add("recent", recent);
            if (skipped > 0) {
                result.addProperty("recentDropped", skipped);
            }
            if (didWait) {
                result.addProperty("conditionMet", conditionMet);
            }
            result.addProperty("immersiveVehicles", SoundWatch.ivReadable() ? "read" : "not loaded");
            if (master <= 0.0F) {
                result.addProperty("note", "Muted: the game skips every vanilla and Forge sound at master volume 0, "
                    + "so those show as 'requested' only, never as playing. Immersive Vehicles' sounds are read from "
                    + "IV itself and are listed as playing regardless.");
            }
            return result;
        });
        return ToolResult.structured(json);
    }

    private static String lower(String text) {
        return text == null || text.trim().isEmpty() ? null : text.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean matches(JsonObject sound, String text) {
        return sound != null && sound.has("sound")
            && sound.get("sound").getAsString().toLowerCase(Locale.ROOT).contains(text);
    }
}
