package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.chunkload.CameraChunks;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.network.play.server.SPacketUnloadChunk;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

/**
 * Chunks streamed to a player's client for a camera that stands where the player is not (#244).
 *
 * <p>A {@code client_screenshot} from a place beyond the client's chunks used to need the player moved
 * there ({@code bringPlayer}), under the player's lease, with the person watching through that player
 * yanked along. Instead the client asks for that place's chunks, as if a second viewer stood there,
 * draws its frame from them, and asks for them to be taken back. The player stays put, and no lease is
 * taken or checked: nothing here moves the player or changes the world, so it is read-only.
 *
 * <h2>stream</h2>
 *
 * Each loaded chunk in the box whose terrain is populated and that the server is not sending the player
 * is sent whole, ticked by the server yet or not (see {@link #send}), an unload first
 * (a client replaces a chunk it holds without unloading it, which leaves the old chunk's tile entities
 * in its lists). Chunks the player is being sent are current and left alone. With {@code load}, the box
 * is loaded through the governor in pieces ({@link ServerChunkTools#walk}), each held only while its
 * packets are made and given back before the next: the client keeps its copy whether or not the server
 * keeps the chunk loaded. Packets are made a few dozen at a time on the server thread, so a large box
 * never holds a tick. The chunks sent are listed, so the client can name them back.
 *
 * <h2>drop</h2>
 *
 * An unload for each named chunk the server is not sending the player <em>at that moment</em>, decided
 * on the server thread. The server is the one that knows: the player may have walked within view of a
 * streamed chunk since, and an unload then would leave a hole in their own view.
 *
 * <p>Entities are not sent: the server's entity tracker sends them by distance from the player, and an
 * entity sent here would never be taken back. Item frames, paintings, armour stands and mobs are
 * therefore missing from a remote camera's frame.
 */
public final class ServerCameraChunkTools {

    /** Chunks whose packets one server-thread task makes. */
    private static final int SLICE_CHUNKS = 32;

    private ServerCameraChunkTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_camera_chunks")
            .title("Stream chunks to a player's client for a camera")
            .description("For a camera that stands where the player is not: op 'stream' sends one player's "
                + "client the chunks under a block box that the server is not sending it, as if a second viewer "
                + "stood there, and lists them (sentChunks, as [x0, z0, x1, z1, ...] chunk coordinates). Chunks not "
                + "sent are counted in notLoaded, of which ungenerated and unpopulated (terrain never populated) "
                + "are also listed. op 'drop' "
                + "takes back the chunks named in chunkList, except those the server has since started sending "
                + "the player. client_screenshot does both itself for a 'from' view beyond what its client holds, "
                + "so you rarely need this. Up to " + CameraChunks.MAX_CHUNKS + " chunks a stream; with load: true, "
                + "unloaded chunks are loaded in paced pieces and given back once sent. Moves no player and needs "
                + "no player lease; entities are not sent. Changes nothing in the world.")
            .schema(ServerChunkTools.loadArgument(JsonSchema.object()
                .enumeration("op", "stream (default) or drop.", "stream", "drop")
                .string("player", "The connected player whose client to send to.")
                .integer("x", "stream: X of one corner of the block box.")
                .integer("z", "stream: Z of one corner.")
                .integer("toX", "stream: X of the opposite corner. Default x.")
                .integer("toZ", "stream: Z of the opposite corner. Default z.")
                .integer("dimension", "drop: the dimension the chunks were streamed in. When the player is in "
                    + "another now, nothing is dropped: their client let go of that world.")
                .property("chunkList", chunkListSchema()))
                .required("player")
                .build())
            .serverOnly()
            .readOnly()
            .handler(ServerCameraChunkTools::run)
            .build());
    }

    private static ToolResult run(final ToolContext context) throws Exception {
        final String name = context.requireString("player");
        Boolean cubic = context.onGameThread(() -> {
            EntityPlayerMP player = playerNamed(name);
            return player != null && WorldHeight.isCubic(player.getServerWorld());
        });
        if (cubic) {
            return ToolResult.error(ServerChunkRefreshTools.CUBIC_REFUSAL);
        }
        return "drop".equals(context.getString("op", "stream")) ? drop(context) : stream(context);
    }

    /** chunkList's schema, its bound published. */
    private static JsonObject chunkListSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "array");
        schema.addProperty("description", "drop: chunk coordinates [x0, z0, x1, z1, ...], as a stream's sentChunks. "
            + "Up to " + CameraChunks.MAX_DROP_CHUNKS + " chunks.");
        schema.addProperty("maxItems", CameraChunks.MAX_DROP_CHUNKS * 2);
        schema.add("items", Json.obj("type", "integer"));
        return schema;
    }

    private static ToolResult stream(final ToolContext context) throws Exception {
        final String name = context.requireString("player");
        if (!context.has("x") || !context.has("z")) {
            return ToolResult.error("op 'stream' needs x and z (and toX, toZ for a box).");
        }
        final int x1 = context.requireInt("x");
        final int z1 = context.requireInt("z");
        final int x2 = context.getInt("toX", x1);
        final int z2 = context.getInt("toZ", z1);
        long count = ChunkKeys.boxCount(x1, z1, x2, z2);
        if (count > CameraChunks.MAX_CHUNKS) {
            return ToolResult.error("That box covers " + count + " chunks; one stream sends up to "
                + CameraChunks.MAX_CHUNKS + ". Nothing was sent. Send it in pieces.");
        }
        final Integer dimension = context.onGameThread(() -> {
            EntityPlayerMP player = playerNamed(name);
            return player == null ? null : player.dimension;
        });
        if (dimension == null) {
            return ToolResult.error("No player named '" + name + "' is connected.");
        }
        final int[] counts = new int[6];
        final List<Long> sent = new ArrayList<>();
        final List<Long> live = new ArrayList<>();
        final List<Long> unpopulated = new ArrayList<>();
        final List<Long> ungenerated = new ArrayList<>();
        final String[] gone = new String[1];
        // Lingering: a contact sheet goes back to places it has drawn, and each return loading them again
        // ran the caller out of its per-minute load budget (ChunkLinger).
        return ServerChunkTools.walk(context, dimension, Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2),
            Math.max(z1, z2), 0, true, tile -> {
                List<Long> keys = new ArrayList<>(tile.holdChunks());
                for (int from = 0; from < keys.size(); from += SLICE_CHUNKS) {
                    final List<Long> slice = keys.subList(from, Math.min(keys.size(), from + SLICE_CHUNKS));
                    String error = context.onGameThread(() -> send(name, dimension, slice, counts, sent,
                        live, unpopulated, ungenerated));
                    if (error != null) {
                        gone[0] = error;
                        return false;
                    }
                }
                return true;
            }, chunks -> {
                if (gone[0] != null) {
                    return ToolResult.error(gone[0] + " " + sent.size() + " chunks had been sent.");
                }
                JsonObject json = new JsonObject();
                json.addProperty("op", "stream");
                json.addProperty("player", name);
                json.addProperty("chunks", count);
                json.addProperty("sent", counts[0]);
                json.addProperty("live", counts[1]);
                // Every chunk not sent, whatever the reason, as it always was; the reasons beside it.
                json.addProperty("notLoaded", counts[2]);
                // Always present, 0 included: a client tells by it that this server says why.
                json.addProperty("unpopulated", counts[3]);
                json.addProperty("ungenerated", counts[4]);
                if (counts[5] > 0) {
                    json.addProperty("unlit", counts[5]);
                }
                json.add("sentChunks", flat(sent));
                // Bounded by the box's MAX_CHUNKS, and the client needs them to say why its camera's
                // chunk did not come.
                if (!unpopulated.isEmpty()) {
                    json.add("unpopulatedChunks", flat(unpopulated));
                }
                if (!live.isEmpty()) {
                    json.add("liveChunks", flat(live));
                }
                if (!ungenerated.isEmpty()) {
                    json.add("ungeneratedChunks", flat(ungenerated));
                }
                MinecraftServer server = ServerThreadBridge.server();
                if (server != null) {
                    json.addProperty("viewDistance", server.getPlayerList().getViewDistance());
                }
                json.add("load", chunks);
                int unloaded = counts[2] - counts[3] - counts[4];
                if (unloaded > 0 && !context.getBoolean("load", false)) {
                    json.addProperty("note", unloaded + " generated chunks that were not loaded were not sent. Pass "
                        + "load: true.");
                }
                return ToolResult.structured(json);
            });
    }

    /**
     * Sends one slice of a stream. Server thread.
     *
     * <p>Whether a chunk can be sent is judged by its terrain, not by {@code Chunk.isPopulated()} (#245).
     * That is {@code ticked && isTerrainPopulated && isLightPopulated}, and {@code ticked} is set only by
     * {@code Chunk.onTick}, which {@code WorldServer.updateBlocks} calls for chunks a player watches and
     * chunks a Forge ticket forces, once a tick. A chunk the governor had just loaded or forced, or one
     * left lingering after a hold, had not been through a tick yet, so a built and populated chunk was
     * withheld and reported as never generated. Ticking it here would change the world (it runs light
     * checks that reach into neighbouring chunks) from a read-only tool, so it is not done: an unticked
     * chunk is sent as it is. One whose light was never computed is sent too, and counted in
     * {@code unlit}, since its blocks are right and only its shading may be off. Only a chunk whose
     * terrain was never populated is held back, as the server holds it back from every player.
     *
     * @param counts sent, live, notLoaded (every chunk not sent), unpopulated, ungenerated, unlit
     * @return why it stopped, or null
     */
    private static String send(String name, int dimension, List<Long> slice, int[] counts, List<Long> sent,
                               List<Long> live, List<Long> unpopulated, List<Long> ungenerated) {
        EntityPlayerMP player = playerNamed(name);
        if (player == null || player.connection == null || player.dimension != dimension) {
            return "'" + name + "' left the server or changed dimension.";
        }
        WorldServer world = player.getServerWorld();
        PlayerChunkMap watching = world.getPlayerChunkMap();
        for (long key : slice) {
            int cx = ChunkKeys.x(key);
            int cz = ChunkKeys.z(key);
            Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
            if (chunk == null) {
                counts[2]++;
                // The region file's table, never the chunk: it reads nothing in and generates nothing.
                if (!world.getChunkProvider().isChunkGeneratedAt(cx, cz)) {
                    counts[4]++;
                    ungenerated.add(key);
                }
            }
            else if (!chunk.isTerrainPopulated()) {
                // Bare terrain the server sends nobody until the chunks round it are generated: the
                // player's own view included, so this is said before 'live'.
                counts[2]++;
                counts[3]++;
                unpopulated.add(key);
            }
            else if (watching.isPlayerWatchingChunk(player, cx, cz)) {
                counts[1]++;
                live.add(key);
            }
            else {
                player.connection.sendPacket(new SPacketUnloadChunk(cx, cz));
                player.connection.sendPacket(new SPacketChunkData(chunk, 65535));
                sent.add(key);
                counts[0]++;
                if (!chunk.isLightPopulated()) {
                    counts[5]++;
                }
            }
        }
        return null;
    }

    private static ToolResult drop(final ToolContext context) throws Exception {
        final String name = context.requireString("player");
        JsonArray raw = Json.getArray(context.getArguments(), "chunkList");
        if (raw == null) {
            return ToolResult.error("op 'drop' needs chunkList: [x0, z0, x1, z1, ...].");
        }
        if (raw.size() % 2 != 0 || raw.size() > CameraChunks.MAX_DROP_CHUNKS * 2) {
            return ToolResult.error("chunkList is pairs of chunk coordinates, up to " + CameraChunks.MAX_DROP_CHUNKS
                + " chunks; it had " + raw.size() + " numbers. Nothing was dropped.");
        }
        int[] flat = new int[raw.size()];
        int limit = 30_000_000 >> 4;
        for (int i = 0; i < flat.length; i++) {
            JsonElement value = raw.get(i);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || Math.abs(value.getAsDouble()) > limit) {
                return ToolResult.error("chunkList[" + i + "] is not a chunk coordinate within " + limit
                    + " of 0. Nothing was dropped.");
            }
            flat[i] = value.getAsInt();
        }
        final Set<Long> keys = CameraChunks.unflatten(flat);
        final int dimension = context.getInt("dimension", Integer.MIN_VALUE);
        JsonObject json = context.onGameThread(() -> {
            JsonObject result = new JsonObject();
            result.addProperty("op", "drop");
            EntityPlayerMP player = playerNamed(name);
            if (player == null || player.connection == null) {
                // Gone: their client let go of the world with them.
                result.addProperty("dropped", 0);
                result.addProperty("note", "'" + name + "' is not connected, so their client holds none of these.");
                return result;
            }
            if (dimension != Integer.MIN_VALUE && player.dimension != dimension) {
                result.addProperty("dropped", 0);
                result.addProperty("note", "'" + name + "' is in another dimension now, so their client holds none of "
                    + "these.");
                return result;
            }
            PlayerChunkMap watching = player.getServerWorld().getPlayerChunkMap();
            int dropped = 0;
            int kept = 0;
            for (long key : keys) {
                int cx = ChunkKeys.x(key);
                int cz = ChunkKeys.z(key);
                if (watching.isPlayerWatchingChunk(player, cx, cz)) {
                    kept++;
                }
                else {
                    player.connection.sendPacket(new SPacketUnloadChunk(cx, cz));
                    dropped++;
                }
            }
            result.addProperty("player", player.getName());
            result.addProperty("dropped", dropped);
            result.addProperty("keptWatched", kept);
            return result;
        });
        return ToolResult.structured(json);
    }

    /** Chunk keys as a flat {@code [x0, z0, x1, z1, ...]} array. */
    private static JsonArray flat(List<Long> keys) {
        JsonArray list = new JsonArray();
        for (int value : CameraChunks.flatten(keys)) {
            list.add(value);
        }
        return list;
    }

    private static EntityPlayerMP playerNamed(String name) {
        MinecraftServer server = ServerThreadBridge.server();
        return server == null ? null : server.getPlayerList().getPlayerByUsername(name);
    }
}
