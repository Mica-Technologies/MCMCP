package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.client.ClientKeepAwake;
import com.micatechnologies.minecraft.mcmcp.client.WindowFocus;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import java.util.List;
import java.util.concurrent.Callable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumHand;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.Display;

/**
 * World and player inspection from the client's point of view.
 *
 * <h2>What "the client's point of view" costs you</h2>
 *
 * A Minecraft client does not have the world. It has the chunks the server has streamed to it and
 * the entities within its tracking range, and nothing else. Every tool here is therefore honest
 * about a limit the server-side equivalents do not have: a block query outside the loaded view
 * distance reports {@code loaded: false} rather than a block, and an entity scan finds only entities
 * the server has told this client about.
 *
 * <p>That limitation is also the feature. Because these tools see exactly what the player sees, they
 * work on any server the player can join — no server-side install, no operator rights — and a model
 * reasoning from them is reasoning from information the player legitimately has.
 */
@SideOnly(Side.CLIENT)
public final class ClientStateTools {

    private ClientStateTools() {
    }

    public static void register() {
        registerPlayerState();
        registerLookingAt();
        registerGetBlock();
        registerNearbyEntities();
        registerInventory();
        registerConnectionInfo();
    }

    /** Throws with a message a model can act on when there is no world loaded. */
    static Minecraft requireInWorld() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null || mc.world == null) {
            throw new IllegalStateException("The client is not in a world — it is at the main menu or a "
                + "loading screen. Use client_gui_state to see what is on screen.");
        }
        return mc;
    }

    /**
     * Whether a loaded singleplayer world will pause itself: {@code pauseOnLostFocus} is on and the
     * window is in the background, which is the normal state of an unattended client.
     *
     * <p>Judged by cause rather than by the pause menu being open, because the menu only appears
     * half a second after the world does — a check at load time would nearly always miss it, and the
     * model would find a frozen game a call later with nothing to say why. Must run on the client
     * thread.
     */
    static boolean pausesOnLostFocus(Minecraft mc) {
        return mc.gameSettings.pauseOnLostFocus && Display.isCreated() && !Display.isActive();
    }

    /** The sentence tool replies append when {@link #pausesOnLostFocus} holds. */
    static final String LOST_FOCUS_PAUSE_WARNING = " The game window is in the background and "
        + "pauseOnLostFocus is on, so the game pauses behind the pause menu once the world is up. Call "
        + "client_view with pauseOnLostFocus false, which also closes that menu.";

    /**
     * A ray trace computed from the player's rotation <em>right now</em>.
     *
     * <p>Necessary because {@code mc.objectMouseOver} is only recomputed by
     * {@code EntityRenderer.getMouseOver} during rendering. A tool that turns the camera inside a
     * scheduled task and then reads {@code objectMouseOver} in the same task gets the target from
     * before the turn — so {@code client_look} would aim correctly at a block and report "miss",
     * which reads as a failed aim and invites a model to correct a rotation that was already right.
     * Observed exactly that against a live client.
     *
     * <p>Blocks only: {@link net.minecraft.entity.Entity#rayTrace} does not consider entities. That is
     * the right trade for the post-action reports this feeds, where the question is "did the camera
     * end up where I asked". {@code client_looking_at} deliberately still reports
     * {@code objectMouseOver}, because that is the target the game will actually act on and it is
     * never stale when read from a standalone call.
     *
     * <p>Brief, for the same reason it is blocks-only: this is confirmation appended to an answer
     * about movement, not the answer itself. See {@link GameJson#rayTraceBrief}.
     */
    static JsonObject freshLookTarget(Minecraft mc) {
        double reach = mc.playerController == null ? 4.5D : mc.playerController.getBlockReachDistance();
        return GameJson.rayTraceBrief(mc.world, mc.player.rayTrace(reach, 1.0F));
    }

    private static void registerPlayerState() {
        McpRegistry.registerTool(McpTool.named("client_player_state")
            .title("Player state")
            .description("Read the controlled player's full state: position, orientation, health, "
                + "hunger, held item, the block underfoot, the biome, and the world's time and weather. "
                + "This is the usual first call for orienting yourself. 'window' says whether the "
                + "client is throttled (background frame cap): if so, chunks load slowly and a survey "
                + "may read areas as unloaded.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = requireInWorld();
                        WorldClient world = mc.world;

                        JsonObject json = GameJson.player(mc.player);
                        json.add("world", GameJson.world(world));
                        String biome = GameJson.biomeId(world, GameJson.blockPosOf(mc.player));
                        if (biome != null) {
                            json.addProperty("biome", biome);
                        }
                        json.add("standingOn", GameJson.block(world, GameJson.blockPosOf(mc.player).down()));
                        json.add("lookingAt", GameJson.rayTrace(world, mc.objectMouseOver));
                        json.addProperty("renderDistanceChunks", mc.gameSettings.renderDistanceChunks);
                        // An item being used: a drawn bow, a raised shield, food being eaten, a mod's
                        // channelled ability. What a client_key hold is observed by (#171).
                        if (mc.player.isHandActive()) {
                            JsonObject using = new JsonObject();
                            using.addProperty("hand", mc.player.getActiveHand() == EnumHand.MAIN_HAND
                                ? "mainhand" : "offhand");
                            net.minecraft.util.ResourceLocation id =
                                mc.player.getActiveItemStack().getItem().getRegistryName();
                            using.addProperty("item", id == null ? "?" : id.toString());
                            using.addProperty("ticks", mc.player.getItemInUseMaxCount());
                            json.add("usingItem", using);
                        }
                        json.add("window", windowState(mc));
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * Whether the game is running at a rate an agent can rely on. Client thread only.
     *
     * <p>Without it, "the chunk is slow because the window is in the background" and "the chunk is
     * empty" look the same from a survey (#41). {@code throttled} is the one to act on: when it is
     * true, wait longer or ask for the window to be focused.
     */
    static JsonObject windowState(Minecraft mc) {
        JsonObject json = new JsonObject();
        int fps = Minecraft.getDebugFPS();
        json.addProperty("focused", WindowFocus.isFocused());
        json.addProperty("fps", fps);
        json.addProperty("frameLimit", mc.gameSettings.limitFramerate);
        json.addProperty("keepAwake", ClientKeepAwake.isActive());
        if (ClientKeepAwake.isHolding()) {
            json.addProperty("keepAwakeReplacedLimit", ClientKeepAwake.replacedLimit());
        }
        json.addProperty("throttled", ClientKeepAwake.isThrottled(mc));
        // What a throttled client was doing, so the next one can be explained: a 2 fps client with its
        // frame limit at 120 was seen and could not be reproduced (#102).
        json.addProperty("displayActive", Display.isActive());
        json.addProperty("gamePaused", mc.isGamePaused());
        if (mc.currentScreen != null) {
            json.addProperty("screen", mc.currentScreen.getClass().getSimpleName());
        }
        return json;
    }

    /**
     * Adds the window state to a measurement, and a warning when the client was throttled at any point
     * since {@code sinceNanos}: a profile of a client held to a few frames a second measures the
     * throttle, and its per-frame figures can look fine while its FPS and percentiles mean nothing
     * (#102). Client thread only.
     */
    public static void addMeasuredWindow(JsonObject into, Minecraft mc, long sinceNanos) {
        into.add("window", windowState(mc));
        // What share of the measurement each held, not only whether one did at some point (#198): a
        // sample that lost focus for a second and one in the background throughout are different.
        double[] share = com.micatechnologies.minecraft.mcmcp.perf.WindowTimeline.CLIENT.fractions(sinceNanos,
            System.nanoTime());
        if (share[0] > 0.0D) {
            into.addProperty("unfocusedFraction", share[0]);
        }
        if (share[1] > 0.0D) {
            into.addProperty("throttledFraction", share[1]);
        }
        if (com.micatechnologies.minecraft.mcmcp.perf.TickClock.CLIENT_FRAMES.throttledSince(sinceNanos)) {
            into.addProperty("warning", (share[1] > 0.0D
                ? "Throttled for " + Math.round(share[1] * 100.0D) + "% of this measurement. " : "")
                + throttleWarning());
        }
    }

    /** The warning a measurement of a throttled client carries. */
    public static String throttleWarning() {
        return "The client was throttled (under " + ClientKeepAwake.THROTTLED_FPS + " fps, or its frame limit "
            + "was) during this measurement, so frame rates and percentiles describe the throttle, not the game. "
            + "Check 'window', bring the client forward or call client_view with grabInputFocus true and "
            + "pauseOnLostFocus false, and measure again. keepAwake raises only the frame limit setting, so a "
            + "background cap set any other way (possibly a renderer mod, the graphics driver or the OS) "
            + "still applies, and renderWork rises under it too.";
    }

    /**
     * What the crosshair is on.
     *
     * <p>Separate from {@code client_player_state} because it is the one query that gets called
     * repeatedly in a loop — look, check, adjust, check again — and paying for a full player-state
     * response each time is wasteful.
     */
    private static void registerLookingAt() {
        McpRegistry.registerTool(McpTool.named("client_looking_at")
            .title("Looking at")
            .description("Report what the player's crosshair is currently pointing at: a block (with "
                + "the face being looked at), an entity, or nothing. This is the same target that "
                + "client_use and client_attack would act on, so check it before acting.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = requireInWorld();
                        JsonObject json = GameJson.rayTrace(mc.world, mc.objectMouseOver);
                        json.addProperty("yaw", Math.round(net.minecraft.util.math.MathHelper
                            .wrapDegrees(mc.player.rotationYaw) * 100.0D) / 100.0D);
                        json.addProperty("pitch", Math.round(mc.player.rotationPitch * 100.0D) / 100.0D);
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    private static void registerGetBlock() {
        McpRegistry.registerTool(McpTool.named("client_get_block")
            .title("Get block")
            .description("Read the block at a world position as this client sees it. Positions outside "
                + "the loaded view distance report loaded=false — the client genuinely does not know "
                + "what is there, and will not be told until it gets closer.\n\n"
                + "Includes 'actualState' when the block's drawn state differs from the state stored "
                + "in the chunk, which is the only way to see what a block that connects or mounts to "
                + "its neighbours has actually resolved to, and 'boundingBox' when the block is not a "
                + "full cube.")
            .schema(JsonSchema.object()
                .integer("x", "Block X coordinate.")
                .integer("y", "Block Y coordinate.")
                .integer("z", "Block Z coordinate.")
                .bool("relative", "Treat x, y and z as offsets from the player's block position "
                    + "instead of absolute coordinates.")
                .bool("nbt", "Also return 'blockEntity': the tile entity's NBT as this client holds "
                    + "it, or present=false when there is none. A client is sent only what the "
                    + "server syncs for drawing the block, so a missing key means not synced, not "
                    + "unset; server_get_block has the whole tag. A Chisels & Bits block's voxel "
                    + "blob comes decoded, as 'chisel': its bit counts by state and the box they "
                    + "fill. Off by default.")
                .enumeration("nbt_source", "With nbt: 'client' (default) reads the copy this "
                        + "client holds. 'server' runs /blockdata x y z {} as the player, which "
                        + "changes nothing and answers with the server's whole tag; needs operator "
                        + "permission on the server. As it sends a command, it is refused during an "
                        + "emergency stop and while another agent holds the input exclusively.",
                    "client", "server")
                .bool("chisel_grid", "With nbt, on a Chisels & Bits block: also return chisel.grid, every bit as "
                    + "16 layers (y 0 up) of 16 rows (z 0 = north first) of 16 characters (x 0 = "
                    + "west first), with a legend; about 5 KB. The bit counts and bounds come "
                    + "without it.")
                .required("x", "y", "z")
                .build())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                final int x = context.requireInt("x");
                final int y = context.requireInt("y");
                final int z = context.requireInt("z");
                final boolean relative = context.getBoolean("relative", false);
                final boolean nbt = context.getBoolean("nbt", false);
                final boolean fromServer = "server".equals(context.getString("nbt_source", "client"));
                final boolean chiselGrid = context.getBoolean("chisel_grid", false);
                // The server read sends a command as the player, and this tool is read-only: the
                // dispatcher lets it through an emergency stop and another agent's exclusive lock
                // without looking. So that one form is held to both here.
                if (nbt && fromServer) {
                    ToolResult refused = ClientCommandTools.serverReadRefusal(context);
                    if (refused != null) {
                        return refused;
                    }
                }

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = requireInWorld();
                        BlockPos origin = relative ? GameJson.blockPosOf(mc.player) : BlockPos.ORIGIN;
                        BlockPos pos = new BlockPos(origin.getX() + x, origin.getY() + y,
                            origin.getZ() + z);
                        JsonObject json = GameJson.block(mc.world, pos);
                        if (nbt && !fromServer && json.get("loaded").getAsBoolean()) {
                            json.add("blockEntity", GameJson.blockEntity(mc.world, pos, chiselGrid));
                        }
                        String biome = GameJson.biomeId(mc.world, pos);
                        if (biome != null) {
                            json.addProperty("biome", biome);
                        }
                        json.addProperty("distanceFromPlayer",
                            Math.round(Math.sqrt(mc.player.getDistanceSq(pos)) * 100.0D) / 100.0D);
                        return json;
                    }
                });
                if (nbt && fromServer) {
                    JsonObject at = result.getAsJsonObject("position");
                    result.add("blockEntity", ClientCommandTools.serverBlockEntity(context,
                        new BlockPos(at.get("x").getAsInt(), at.get("y").getAsInt(),
                            at.get("z").getAsInt()), chiselGrid));
                }
                return ToolResult.structured(result);
            })
            .build());
    }

    private static void registerNearbyEntities() {
        McpRegistry.registerTool(McpTool.named("client_nearby_entities")
            .title("Nearby entities")
            .description("List entities the client currently knows about within a radius of the player: "
                + "mobs, other players, dropped items, vehicles. Limited to the client's entity "
                + "tracking range, which is smaller than the server's view.")
            .schema(JsonSchema.object()
                .integer("radius", "Search radius in blocks around the player. Default 16.", 1,
                    GameJson.MAX_ENTITY_RADIUS)
                .string("type", "Namespaced entity type to filter by, e.g. 'minecraft:zombie'. Omit "
                    + "to return every entity.")
                .build())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                final int requested = context.getInt("radius", 16);
                final int radius = context.getBoundedInt("radius", 16, 1, GameJson.MAX_ENTITY_RADIUS);
                final String typeFilter = context.getString("type", null);

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = requireInWorld();
                        AxisAlignedBB box = mc.player.getEntityBoundingBox().grow(radius);
                        List<Entity> entities = mc.world.getEntitiesWithinAABB(Entity.class, box);

                        JsonArray array = new JsonArray();
                        for (Entity entity : entities) {
                            if (entity == mc.player) {
                                continue;
                            }
                            JsonObject json = GameJson.entity(entity);
                            if (typeFilter != null && !typeFilter.equals(json.get("type").getAsString())) {
                                continue;
                            }
                            json.addProperty("distance",
                                Math.round(mc.player.getDistance(entity) * 100.0D) / 100.0D);
                            array.add(json);
                        }

                        JsonObject json = new JsonObject();
                        json.addProperty("radius", radius);
                        if (requested != radius) {
                            json.addProperty("radiusRequested", requested);
                        }
                        json.addProperty("count", array.size());
                        json.add("entities", com.micatechnologies.minecraft.mcmcp.json.JsonTables.table(array));
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    private static void registerInventory() {
        McpRegistry.registerTool(McpTool.named("client_inventory")
            .title("Player inventory")
            .description("Read the player's inventory: every occupied slot, the selected hotbar slot, "
                + "and both hands. Slot indices 0-8 are the hotbar; 9-35 are the main inventory.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = requireInWorld();
                        JsonObject json = new JsonObject();
                        json.addProperty("selectedSlot", mc.player.inventory.currentItem);
                        json.add("inventory", GameJson.inventory(mc.player.inventory));
                        json.add("mainHand", GameJson.itemStack(mc.player.getHeldItemMainhand()));
                        json.add("offHand", GameJson.itemStack(mc.player.getHeldItemOffhand()));
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * Which server the client is attached to, and who else is on it.
     *
     * <p>Worth its own tool because it is the answer to "what am I even connected to" — singleplayer
     * versus a remote server changes what a model should assume about permissions, other players
     * and how reversible its actions are.
     */
    private static void registerConnectionInfo() {
        McpRegistry.registerTool(McpTool.named("client_connection_info")
            .title("Connection info")
            .description("Report what the client is connected to: singleplayer or a remote server, the "
                + "server address, latency, and the player list. Check this before acting — actions on "
                + "a shared server affect other people and are rarely reversible. 'otherConnections' "
                + "lists any other open connection (a login in progress, or one left running behind "
                + "the world); client_world_leave closes them.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = Minecraft.getMinecraft();
                        JsonObject json = new JsonObject();
                        json.addProperty("inWorld", mc.world != null && mc.player != null);
                        json.addProperty("singleplayer", mc.isSingleplayer());

                        if (mc.getCurrentServerData() != null) {
                            json.addProperty("serverAddress", mc.getCurrentServerData().serverIP);
                            json.addProperty("serverName", mc.getCurrentServerData().serverName);
                        }

                        if (mc.getConnection() != null) {
                            JsonArray players = new JsonArray();
                            for (NetworkPlayerInfo info : mc.getConnection().getPlayerInfoMap()) {
                                JsonObject entry = new JsonObject();
                                entry.addProperty("name", info.getGameProfile().getName());
                                entry.addProperty("uuid", info.getGameProfile().getId().toString());
                                entry.addProperty("ping", info.getResponseTime());
                                entry.addProperty("gameMode", String.valueOf(info.getGameType()));
                                players.add(entry);
                            }
                            json.addProperty("onlinePlayers", players.size());
                            json.add("players", players);
                        }
                        // Any connection besides the one the player plays on: a login in progress, or
                        // one left running behind a world, whose packets still reach it (#255).
                        java.util.List<net.minecraft.network.NetworkManager> others =
                            com.micatechnologies.minecraft.mcmcp.client.ClientConnections.others(mc);
                        if (!others.isEmpty()) {
                            json.add("otherConnections",
                                com.micatechnologies.minecraft.mcmcp.client.ClientConnections.describe(others));
                        }
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }
}
