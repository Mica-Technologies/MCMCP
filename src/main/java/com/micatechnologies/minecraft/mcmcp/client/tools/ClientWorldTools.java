package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.client.ClientBusy;
import com.micatechnologies.minecraft.mcmcp.client.ClientConnections;
import com.micatechnologies.minecraft.mcmcp.client.ClientDeferredTasks;
import com.micatechnologies.minecraft.mcmcp.client.ClientStartupQuery;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiDownloadTerrain;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.server.integrated.IntegratedServer;
import javax.annotation.Nullable;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;
import net.minecraft.world.storage.ISaveFormat;
import net.minecraft.world.storage.WorldSummary;
import net.minecraftforge.fml.client.FMLClientHandler;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Singleplayer world management: list, create, load and leave.
 *
 * <h2>Why not just click the menus</h2>
 *
 * {@link ClientGuiTools} can drive the main menu, and for a one-off that is fine. It is the wrong
 * foundation for anything repeatable. Creating a world by clicking means: click Singleplayer, wait
 * for a screen, click Create New World, type a name, click More World Options, click World Type the
 * right number of times to land on Superflat, click Allow Cheats, click Create — eight screens deep,
 * every step dependent on the last having finished rendering, and every label subject to the
 * language the client happens to be set to.
 *
 * <p>These tools call {@code launchIntegratedServer} directly, which is what those screens do once
 * the clicking is over. A world is then one call with named arguments, it does not care about the
 * client's language, and it cannot half-succeed and leave the client stranded on an intermediate
 * screen.
 *
 * <h2>This is the one place MCMCP writes to disk on its own</h2>
 *
 * Creating a world creates a save directory. That is real, persistent, and not undone by leaving the
 * world, so {@code client_world_create} is marked destructive and refuses to overwrite: a name that
 * collides with an existing save gets a suffix rather than replacing what is there. Deliberately
 * there is no tool to <em>delete</em> a world — the failure mode of getting that wrong is somebody's
 * survival save, and the recovery is nothing.
 */
@SideOnly(Side.CLIENT)
public final class ClientWorldTools {

    /**
     * How long to wait for a queued world-leave to finish. Generous because leaving saves every
     * chunk and shuts the integrated server down, which on a large world is not instant.
     */
    private static final long WORLD_LEAVE_TIMEOUT_MILLIS = 180_000L;

    /** How long to wait for the integrated server to stop before loading the main menu. */
    private static final long SERVER_STOP_WAIT_MILLIS = 120_000L;

    /**
     * The same wait while the game is paused. A paused integrated server runs no tick, so it never
     * reads the disconnect packet and never stops by itself; it needs only long enough for a tick
     * that began just before the pause to finish.
     */
    private static final long PAUSED_SERVER_STOP_WAIT_MILLIS = 1_000L;

    /** The longest save folder name made from a display name, before any collision suffix. */
    private static final int MAX_FOLDER_NAME_CHARS = 64;

    /** How often to re-check whether the integrated server has stopped. */
    private static final long SERVER_STOP_POLL_MILLIS = 10L;

    private ClientWorldTools() {
    }

    public static void register() {
        // Eager, so the event-bus subscription happens on the thread that sets tools up rather
        // than lazily from whichever MCP handler thread first leaves a world.
        ClientDeferredTasks.register();
        // Eager too: a connection made before the first world tool runs must still be seen (#255).
        ClientConnections.register();
        registerWorldList();
        registerWorldCreate();
        registerWorldLoad();
        registerWorldLeave();
        registerRejoin();
        registerConnect();
    }

    private static ISaveFormat saveLoader() {
        return Minecraft.getMinecraft().getSaveLoader();
    }

    private static JsonObject describeSummary(WorldSummary summary) {
        JsonObject json = new JsonObject();
        json.addProperty("folderName", summary.getFileName());
        json.addProperty("displayName", summary.getDisplayName());
        json.addProperty("lastPlayed", summary.getLastTimePlayed());
        json.addProperty("gameMode", summary.getEnumGameType().getName());
        json.addProperty("hardcore", summary.isHardcoreModeEnabled());
        json.addProperty("cheats", summary.getCheatsEnabled());
        json.addProperty("requiresConversion", summary.requiresConversion());
        return json;
    }

    // ------------------------------------------------------------------
    // Listing
    // ------------------------------------------------------------------

    private static void registerWorldList() {
        McpRegistry.registerTool(McpTool.named("client_world_list")
            .title("List singleplayer worlds")
            .description("List the singleplayer worlds saved on this client, newest first.\n\n"
                + "The 'folderName' of each is what client_world_load takes — not the display name, "
                + "which is not unique and may contain characters the folder does not.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() throws Exception {
                        List<WorldSummary> summaries = saveLoader().getSaveList();
                        java.util.Collections.sort(summaries);

                        JsonArray worlds = new JsonArray();
                        for (WorldSummary summary : summaries) {
                            worlds.add(describeSummary(summary));
                        }

                        JsonObject json = new JsonObject();
                        json.addProperty("count", worlds.size());
                        json.add("worlds", worlds);
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Creating
    // ------------------------------------------------------------------

    private static void registerWorldCreate() {
        McpRegistry.registerTool(McpTool.named("client_world_create")
            .title("Create a singleplayer world")
            .description("Create a new singleplayer world and load into it. Any world or server is left "
                + "first, as client_world_load leaves it.\n\n"
                + "This writes a new save directory and is not undone by leaving the world. An "
                + "existing save with the same name is never overwritten — the folder gets a suffix "
                + "instead, and the reply says which folder was actually used.\n\n"
                + "For testing, 'flat' plus creative plus cheats is usually what you want: flat "
                + "ground makes structures easy to place and photograph, and cheats enable the "
                + "commands that make setup quick. Loading takes a few seconds; poll "
                + "client_gui_state or use client_wait until a world is loaded before acting.")
            .schema(JsonSchema.object()
                .string("name", "Display name for the world. Also the basis of the folder name.")
                .string("worldType", "Terrain generator: default, flat, largeBiomes, amplified, void, or "
                    + "any world type a mod registers (VanillaCubic). Defaults to 'default'.")
                .enumeration("gameMode", "Starting game mode. Defaults to 'creative'.",
                    "survival", "creative", "adventure", "spectator")
                .string("seed", "World seed. A number is used directly; any other text is hashed, the "
                    + "same as typing it into the seed box. Omit for a random seed.")
                .bool("generateStructures", "Generate villages, temples and so on. Defaults to true.")
                .bool("allowCheats", "Allow commands. Defaults to true, because almost everything a "
                    + "model does to set a world up is a command.")
                .bool("hardcore", "Hardcore mode. Defaults to false. Forces survival and disables "
                    + "cheats.")
                .required("name")
                .build())
            .clientOnly()
            .destructive()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("World control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                final String name = context.requireString("name").trim();
                if (name.isEmpty()) {
                    return ToolResult.error("'name' cannot be empty.");
                }
                final String worldTypeName = context.getString("worldType", "default");
                final String gameModeName = context.getString("gameMode", "creative");
                final String seedText = context.getString("seed", null);
                final boolean generateStructures = context.getBoolean("generateStructures", true);
                final boolean hardcore = context.getBoolean("hardcore", false);
                final boolean allowCheats = context.getBoolean("allowCheats", true);

                final WorldType worldType = parseWorldType(worldTypeName);
                if (worldType == null) {
                    return ToolResult.error("Unknown worldType '" + worldTypeName + "'. This game has: "
                        + worldTypeNames() + ", void.");
                }
                final GameType gameType = parseGameType(gameModeName);
                if (gameType == null) {
                    return ToolResult.error("Unknown gameMode '" + gameModeName + "'.");
                }
                final long seed = parseSeed(seedText);

                // Resolving the folder name reads the save list, so it belongs on the game thread —
                // but it is quick, unlike the launch itself.
                final String folderName = context.onGameThread(new Callable<String>() {
                    @Override
                    public String call() {
                        return uncollidingFolderName(name);
                    }
                });

                final WorldSettings settings = new WorldSettings(
                    seed,
                    hardcore ? GameType.SURVIVAL : gameType,
                    generateStructures,
                    hardcore,
                    worldType);
                if (allowCheats && !hardcore) {
                    settings.enableCommands();
                }

                // Fire-and-forget, deliberately. launchIntegratedServer generates spawn chunks and
                // blocks the client thread for well over the few seconds a scheduled task is allowed
                // — waiting on it reports a timeout for a world that is loading perfectly well, which
                // is worse than not waiting at all. The caller waits on the observable outcome
                // instead, which is what client_wait's 'worldLoaded' is for.
                // Read before the launch is scheduled: launchIntegratedServer holds the client thread
                // for seconds, and a game-thread call queued behind it would time out.
                final boolean pauses = pausesOnLostFocus(context);
                final JsonObject leaving = leavingFirst(context);
                // Also tears down any world already loaded, and closes every connection (#255), so
                // this doubles as "leave and start fresh" without the caller having to sequence it.
                launchFromTick(folderName, name, settings);

                JsonObject result = new JsonObject();
                result.addProperty("folderName", folderName);
                result.addProperty("displayName", name);
                result.addProperty("worldType", worldType.getName());
                result.addProperty("gameMode", (hardcore ? GameType.SURVIVAL : gameType).getName());
                result.addProperty("seed", seed);
                result.addProperty("generateStructures", generateStructures);
                result.addProperty("hardcore", hardcore);
                result.addProperty("cheats", allowCheats && !hardcore);
                result.addProperty("loadingStarted", true);
                if (leaving != null) {
                    result.add("leftFirst", leaving);
                }
                if (pauses) {
                    result.addProperty("pausesOnLostFocus", true);
                }

                return ToolResult.text("Creating world '" + name + "' in folder '" + folderName
                    + "'. Loading has started; wait for it with client_wait waitFor 'worldLoaded'."
                    + (pauses ? ClientStateTools.LOST_FOCUS_PAUSE_WARNING : ""))
                    .withStructured(result);
            })
            .build());
    }

    /**
     * Sanitises a display name into a save folder name that does not collide with an existing save.
     *
     * <p>Mirrors what {@code GuiCreateWorld} does, because a folder name that differs from the one
     * the vanilla screen would have produced is a folder the player cannot find later. The collision
     * loop appends a dash rather than a counter for the same reason: that is vanilla's behaviour.
     */
    private static String uncollidingFolderName(String displayName) {
        // Both halves of what the vanilla screen does: calcSaveDirName's illegal file characters, then
        // getUncollidingSaveDirName's. Only the second was here, which left '\' and ':' in a name that
        // becomes a directory: a path into another folder, or a drive or stream name on Windows.
        String folder = displayName.trim();
        for (char illegal : net.minecraft.util.ChatAllowedCharacters.ILLEGAL_FILE_CHARACTERS) {
            folder = folder.replace(illegal, '_');
        }
        folder = folder.replaceAll("[\\./\"\\p{Cntrl}]", "_");
        // A display name has no limit and a path component does. Cut before the collision loop, so
        // the suffix it adds is never what gets cut off.
        if (folder.length() > MAX_FOLDER_NAME_CHARS) {
            folder = folder.substring(0, MAX_FOLDER_NAME_CHARS).trim();
        }
        // Windows reserves these regardless of the platform the save was made on, and a pack that
        // syncs saves between machines would break on one it could not create.
        for (String reserved : new String[]{"CON", "COM", "PRN", "AUX", "CLOCK$", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"}) {
            if (folder.equalsIgnoreCase(reserved)) {
                folder = "_" + folder + "_";
            }
        }
        if (folder.trim().isEmpty()) {
            folder = "World";
        }
        ISaveFormat saveFormat = saveLoader();
        while (saveFormat.getWorldInfo(folder) != null) {
            folder = folder + "-";
        }
        return folder;
    }

    private static WorldType parseWorldType(String name) {
        String needle = name == null ? "default" : name.trim();
        if ("void".equalsIgnoreCase(needle)) {
            // Not a distinct WorldType in 1.12.2; the void preset is flat with empty layers, which
            // callers reach through the generator options rather than the type.
            return WorldType.FLAT;
        }
        for (WorldType type : WorldType.WORLD_TYPES) {
            if (type != null && type.getName().equalsIgnoreCase(needle)) {
                return type;
            }
        }
        if ("largebiomes".equalsIgnoreCase(needle)) {
            return WorldType.LARGE_BIOMES;
        }
        return null;
    }

    /** The world types this game can create, mods' included, by the names worldType takes. */
    private static String worldTypeNames() {
        StringBuilder names = new StringBuilder();
        for (WorldType type : WorldType.WORLD_TYPES) {
            if (type != null && type.canBeCreated()) {
                names.append(names.length() == 0 ? "" : ", ").append(type.getName());
            }
        }
        return names.toString();
    }

    private static GameType parseGameType(String name) {
        if (name == null) {
            return GameType.CREATIVE;
        }
        for (GameType type : GameType.values()) {
            if (type != GameType.NOT_SET && type.getName().equalsIgnoreCase(name.trim())) {
                return type;
            }
        }
        return null;
    }

    /**
     * Turns seed text into a seed the same way the vanilla seed box does: a parsable non-zero long is
     * used directly, anything else is hashed, and blank means random.
     */
    private static long parseSeed(String text) {
        if (text == null || text.trim().isEmpty()) {
            return new Random().nextLong();
        }
        String trimmed = text.trim();
        try {
            long parsed = Long.parseLong(trimmed);
            if (parsed != 0L) {
                return parsed;
            }
            return new Random().nextLong();
        }
        catch (NumberFormatException notANumber) {
            return trimmed.hashCode();
        }
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private static void registerWorldLoad() {
        McpRegistry.registerTool(McpTool.named("client_world_load")
            .title("Load a singleplayer world")
            .description("Load an existing singleplayer world by its folder name, as listed by "
                + "client_world_list.\n\n"
                + "Any world or server is left first, and every connection closed, a login in progress "
                + "included ('leftFirst' says what). Loading takes a few seconds and the "
                + "client shows a progress screen while it happens, so wait for a world to be present "
                + "before acting — client_wait with waitFor 'worldLoaded' does exactly that.\n\n"
                + "A world saved with different mods makes Forge stop the load and ask whether to "
                + "continue. By default ('report') the question waits for an answer: client_wait "
                + "and client_gui_state show it, and client_gui_click answers it. 'continue' or "
                + "'cancel' answers it as it appears, and client_wait reports what was asked.")
            .schema(JsonSchema.object()
                .string("folderName", "Save folder name, from client_world_list.")
                .enumeration("onModMismatch", "How to answer Forge if it asks whether to load a "
                    + "world saved with different mods. Default 'report'. 'continue' may lose blocks "
                    + "and items from mods no longer present.", "report", "continue", "cancel")
                .required("folderName")
                .build())
            .clientOnly()
            // Leaves the world that is loaded, and 'continue' loads a save with blocks and items of
            // absent mods dropped from it: neither is undone by another call.
            .destructive()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("World control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                final String folderName = context.requireString("folderName").trim();
                // A name, not a path: the save loader resolves it against saves/ as given, so a
                // separator or '..' would open a level.dat anywhere on the disk.
                // '\' and ':' only where they mean something to the file system: elsewhere they are
                // ordinary characters a listed save's folder may have.
                boolean windows = java.io.File.separatorChar == '\\';
                if (folderName.contains("/") || folderName.equals("..") || folderName.equals(".")
                    || windows && (folderName.contains("\\") || folderName.contains(":"))) {
                    return ToolResult.error("'folderName' is a save folder's name as client_world_list gives "
                        + "it, not a path.");
                }
                final String onModMismatch = context.getString("onModMismatch", "report");
                if (!"report".equals(onModMismatch) && !"continue".equals(onModMismatch)
                    && !"cancel".equals(onModMismatch)) {
                    return ToolResult.error("onModMismatch is 'report', 'continue' or 'cancel'; got '"
                        + onModMismatch + "'.");
                }

                // Validation first, on the game thread but cheaply; the launch itself is scheduled
                // without waiting, for the same reason as in client_world_create.
                final String displayName = context.onGameThread(new Callable<String>() {
                    @Override
                    public String call() throws Exception {
                        ISaveFormat saveFormat = saveLoader();
                        if (saveFormat.getWorldInfo(folderName) == null) {
                            throw new IllegalArgumentException("No world with folder name '"
                                + folderName + "'. Call client_world_list to see what exists.");
                        }
                        for (WorldSummary summary : saveFormat.getSaveList()) {
                            if (summary.getFileName().equals(folderName)) {
                                return summary.getDisplayName();
                            }
                        }
                        return folderName;
                    }
                });

                // Read before the launch is scheduled: launchIntegratedServer holds the client thread
                // for seconds, and a game-thread call queued behind it would time out.
                final boolean pauses = pausesOnLostFocus(context);
                final JsonObject leaving = leavingFirst(context);
                // Armed, or disarmed, before the launch is scheduled: the prompt can appear before
                // anything else here runs again.
                ClientStartupQuery.arm("report".equals(onModMismatch) ? null : onModMismatch);
                // Null settings means "load what is on disk" rather than "create"; this is the same
                // call GuiWorldSelection makes for an existing save.
                launchFromTick(folderName, displayName, null);

                JsonObject result = new JsonObject();
                result.addProperty("folderName", folderName);
                result.addProperty("displayName", displayName);
                result.addProperty("loadingStarted", true);
                result.addProperty("onModMismatch", onModMismatch);
                if (leaving != null) {
                    result.add("leftFirst", leaving);
                }
                if (pauses) {
                    result.addProperty("pausesOnLostFocus", true);
                }

                return ToolResult.text("Loading world '" + displayName + "'. Wait for it with "
                    + "client_wait waitFor 'worldLoaded'."
                    + (pauses ? ClientStateTools.LOST_FOCUS_PAUSE_WARNING : ""))
                    .withStructured(result);
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Leaving
    // ------------------------------------------------------------------

    private static void registerWorldLeave() {
        McpRegistry.registerTool(McpTool.named("client_world_leave")
            .title("Leave the current world")
            .description("Disconnect from the current world or server and return to the main menu.\n\n"
                + "Singleplayer worlds are saved on the way out, the same as choosing 'Save and Quit "
                + "to Title'. On a multiplayer server this is a normal disconnect, the counterpart of "
                + "client_connect. A login in progress, or a connection left open behind a world, is "
                + "closed too ('closedConnections').")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("World control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                JsonObject result = leaveLoadedWorld(context);
                int closed = result.has("closedConnections") ? result.get("closedConnections").getAsInt() : 0;

                return ToolResult.text((result.get("left").getAsBoolean()
                    ? "Left the world; back at the main menu."
                    : closed > 0 ? "No world was loaded." : "No world was loaded, and no connection was open.")
                    + (closed > 0 ? " Closed " + closed + " other connection(s): a login in progress, or one "
                        + "left open behind a world." : ""))
                    .withStructured(result);
            })
            .build());
    }

    /**
     * Leaves whatever world is loaded and returns to the main menu, saving on the way out.
     *
     * <p>Shared with {@code client_quit}, which leaves before shutting the game down. Quitting must
     * use exactly this sequence rather than a shorter one of its own: both hazards below are
     * invisible until the day they hang a client, and having one implementation is what stops a
     * second caller from rediscovering them.
     *
     * <p>Blocks until the leave has finished, so the caller can report truthfully whether the world
     * was saved.
     *
     * @param context the calling tool's context, used to reach the game thread
     *
     * @return {@code {"left": true, "wasSingleplayer": …}}, or {@code {"left": false, "note": …}} if
     *         no world was loaded
     *
     * @throws Exception if the leave did not finish within {@link #WORLD_LEAVE_TIMEOUT_MILLIS}
     */
    /**
     * Starts a singleplayer world from the client tick, without waiting for it.
     *
     * <p>Not from Minecraft's scheduled-task queue, which is where this used to run. That queue is
     * drained inside {@code synchronized (scheduledTasks)}, so a launch run from it held the lock
     * for as long as the launch took — and a Forge prompt makes that as long as nobody answers.
     * Every {@code addScheduledTask} meanwhile, from any thread, blocked on the lock: each MCMCP
     * call hung past its own timeout, which only starts once the task is queued (issue #46). The
     * world-select screen launches from a click handled in the tick, outside the lock, and so does
     * this. {@link ClientStartupQuery} is told, so tool work is routed to where it can still run.
     */
    private static void launchFromTick(final String folderName, final String displayName,
        @Nullable final WorldSettings settings) {
        ClientDeferredTasks.runNextTick(new Runnable() {
            @Override
            public void run() {
                // Left first, as Disconnect then Singleplayer would leave it (#255).
                // launchIntegratedServer's own loadWorld(null) drops the server connection without
                // closing it, and that connection then goes on running behind the new world.
                Minecraft mc = Minecraft.getMinecraft();
                if (mc.world != null || !ClientConnections.open(mc).isEmpty()) {
                    leaveFromTick();
                }
                ClientStartupQuery.markLaunching(true);
                try {
                    Minecraft.getMinecraft().launchIntegratedServer(folderName, displayName, settings);
                }
                finally {
                    ClientStartupQuery.markLaunching(false);
                }
            }
        });
    }

    /** {@link #whatIsLeft}, read on the client thread. */
    @Nullable
    private static JsonObject leavingFirst(ToolContext context) throws Exception {
        return context.onGameThread(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                return whatIsLeft(Minecraft.getMinecraft());
            }
        });
    }

    /** {@link ClientStateTools#pausesOnLostFocus}, read on the client thread. */
    private static boolean pausesOnLostFocus(ToolContext context) throws Exception {
        return context.onGameThread(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return ClientStateTools.pausesOnLostFocus(Minecraft.getMinecraft());
            }
        });
    }

    /**
     * What a world load or connect is about to leave, for its reply: {@code {"world": "singleplayer" |
     * "multiplayer", "otherConnections": n}}, or null when there is nothing. Client thread.
     */
    @Nullable
    private static JsonObject whatIsLeft(Minecraft mc) {
        int others = ClientConnections.others(mc).size();
        if (mc.world == null && others == 0) {
            return null;
        }
        JsonObject json = new JsonObject();
        if (mc.world != null) {
            json.addProperty("world", mc.isSingleplayer() ? "singleplayer" : "multiplayer");
        }
        if (others > 0) {
            json.addProperty("otherConnections", others);
        }
        return json;
    }

    /**
     * Leaves the world, and closes every connection the client has open, as the pause menu's
     * Disconnect button does and more (#255). Client tick only, never the scheduled-task drain: see
     * {@link #leaveLoadedWorld} and {@link ClientDeferredTasks}.
     *
     * <ol>
     *   <li>Every connection but the world's own is closed first, a login on screen included: a stray
     *       one's packets are applied to {@code mc.world}, which after {@code loadWorld(null)} is null,
     *       and that is the "Error executing task" NullPointerExceptions quitting wrote in #255.</li>
     *   <li>The world is left: the quit sent, the integrated server waited for, {@code loadWorld(null)}.</li>
     *   <li>Anything still open is closed.</li>
     * </ol>
     *
     * {@code closeChannel} waits for Netty to close each channel, so all of them are closed when this
     * returns.
     *
     * @return how many connections besides the world's own were closed
     */
    private static int leaveFromTick() {
        Minecraft mc = Minecraft.getMinecraft();
        ClientBusy.markLeaving(true);
        try {
            int closed = ClientConnections.closeAllBut(mc, ClientConnections.current(mc));
            if (mc.world != null) {
                leaveWorldFromTick(mc);
            }
            closed += ClientConnections.closeAllBut(mc, null);
            return closed;
        }
        finally {
            ClientBusy.markLeaving(false);
        }
    }

    static JsonObject leaveLoadedWorld(ToolContext context) throws Exception {
        JsonObject result = context.onGameThread(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                Minecraft mc = Minecraft.getMinecraft();
                JsonObject json = new JsonObject();
                // A login in progress, or a connection left running behind a world (#255), is left
                // too, world or no world.
                json.addProperty("connections", ClientConnections.open(mc).size());
                if (mc.world == null) {
                    json.addProperty("left", false);
                    json.addProperty("note", "No world was loaded.");
                    return json;
                }

                json.addProperty("left", true);
                json.addProperty("wasSingleplayer", mc.isSingleplayer());
                return json;
            }
        });

        boolean anyConnection = result.remove("connections").getAsInt() > 0;
        if (result.get("left").getAsBoolean() || anyConnection) {
            final int[] closed = new int[1];
            // The leave itself must NOT run from the scheduled-task queue. Minecraft drains
            // that queue while holding its lock, and leaving blocks the client thread until
            // Netty finishes closing the channel -- during which Netty fires
            // ClientDisconnectionFromServerEvent, whose handlers commonly call
            // addScheduledTask and block on that same lock. That deadlocks, and the game
            // hangs on disconnect. Running from the client tick puts this in the same
            // context as the vanilla "Save and Quit to Title" button, which is outside the
            // drain. See ClientDeferredTasks.
            ClientDeferredTasks.runNextTick(new Runnable() {
                @Override
                public void run() {
                    closed[0] = leaveFromTick();
                    Minecraft mc = Minecraft.getMinecraft();
                    if (mc.world == null) {
                        mc.displayGuiScreen(new GuiMainMenu());
                    }
                }
            }).get(WORLD_LEAVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            if (closed[0] > 0) {
                result.addProperty("closedConnections", closed[0]);
            }
        }

        return result;
    }

    /**
     * The world half of {@link #leaveFromTick}: what "Save and Quit to Title" and Disconnect do, with
     * the wait for the integrated server explained below. Client tick only.
     */
    private static void leaveWorldFromTick(Minecraft mc) {
        // sendQuittingDisconnectingPacket is what tells an integrated server to
        // save and shut down. Skipping it and calling loadWorld(null) alone
        // leaves the server thread running and the save incomplete.
        mc.world.sendQuittingDisconnectingPacket();

        // Then wait for the integrated server to actually be down before
        // loadWorld(null). IntegratedServer.initiateShutdown, which loadWorld
        // calls, reads:
        //
        //     if (isServerRunning())
        //     Futures.getUnchecked(this.addScheduledTask(...));
        //
        // which races: if the server is still "running" when that check runs
        // but its thread exits before the task is picked up, the task never
        // executes and getUnchecked parks the client thread forever. Waiting
        // here makes isServerRunning() false by the time loadWorld looks, so
        // the guard skips the await entirely and the race cannot happen.
        //
        // The wait is bounded, and the server saves on its own thread without
        // needing this one, so blocking the tick briefly is safe.
        //
        // Not while the game is paused (a pause menu open). A paused integrated server
        // reads no packets, so it would never stop and this waited out all 120 s. The
        // race cannot happen then either: the server is not going to exit, and it still
        // runs loadWorld's scheduled task while paused, as vanilla's "Save and Quit to
        // Title" relies on.
        IntegratedServer server = mc.getIntegratedServer();
        if (server != null) {
            long deadline = System.currentTimeMillis()
                + (mc.isGamePaused() ? PAUSED_SERVER_STOP_WAIT_MILLIS : SERVER_STOP_WAIT_MILLIS);
            while (server.isServerRunning()
                && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(SERVER_STOP_POLL_MILLIS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        mc.loadWorld(null);
    }

    // ------------------------------------------------------------------
    // Rejoining
    // ------------------------------------------------------------------

    /** Longest a rejoin waits for the world to come back, inside the orchestrator's call timeout. */
    private static final int MAX_REJOIN_SECONDS = 90;

    /**
     * Disconnect and connect again to the same server, so it resends every chunk and tile entity.
     *
     * <p>A client keeps drawing a tile entity as it was last sent until its chunk is sent again, so
     * after a {@code /blockdata} the only client-side way to see the result used to be to teleport
     * some 600 blocks away, wait for the chunks to drop, and come back — about 45 seconds each time
     * (#34). A reconnect is the same resend, and waiting on "the chunks are back" rather than on a
     * guessed delay is what makes it quicker.
     */
    private static void registerRejoin() {
        McpRegistry.registerTool(McpTool.named("client_rejoin")
            .title("Reconnect to the server")
            .description("Disconnect from the current multiplayer server and connect to it again, "
                + "then wait until the player is back in the world and the chunks around them have "
                + "arrived. Use it to see a change the client is still drawing stale, such as a tile "
                + "entity edited with /blockdata: rejoining makes the server resend every chunk.\n\n"
                + "Takes a few seconds. It refreshes only what the client is sent; server-side state "
                + "that a mod rebuilds when a chunk unloads does not change, because the server "
                + "does not unload the chunk. Multiplayer only.")
            .schema(JsonSchema.object()
                .integer("radius", "Chunks around the player that must have arrived before this "
                    + "returns. Default 2.", 0, 4)
                .integer("timeout_seconds", "Give up waiting after this long. Default 60.", 5,
                    MAX_REJOIN_SECONDS)
                .build())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("World control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }
                final int radius = context.getBoundedInt("radius", 2, 0, 4);
                final int timeoutSeconds = context.getBoundedInt("timeout_seconds", 60, 5,
                    MAX_REJOIN_SECONDS);

                // Strings only: a ServerData is a game object and must not leave the client thread.
                final String[] server = context.onGameThread(new Callable<String[]>() {
                    @Override
                    public String[] call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        ServerData data = mc.getCurrentServerData();
                        if (mc.isSingleplayer() || data == null) {
                            return null;
                        }
                        return new String[]{data.serverName, data.serverIP,
                            String.valueOf(data.isOnLAN())};
                    }
                });
                if (server == null) {
                    return ToolResult.error("client_rejoin reconnects to a multiplayer server, and "
                        + "this client is in a singleplayer world. Leave and load it again with "
                        + "client_world_leave and client_world_load.");
                }

                JsonObject state = connectAndWait(context, server[0], server[1],
                    Boolean.parseBoolean(server[2]), radius, timeoutSeconds);
                if (state.has("disconnected")) {
                    return ToolResult.error("Reconnecting to " + server[1] + " failed"
                        + disconnectedText(state)).withStructured(state);
                }
                if (!state.get("ready").getAsBoolean()) {
                    return ToolResult.error("The reconnect to " + server[1] + " started, but the "
                        + "world was not back within " + timeoutSeconds + "s; still waiting for "
                        + state.get("waitingFor").getAsString() + ". Check with client_gui_state.");
                }
                return ToolResult.text("Rejoined " + server[1] + " in "
                    + state.get("elapsedMillis").getAsLong() + "ms; chunks within " + radius
                    + " of the player have been resent.").withStructured(state);
            })
            .build());
    }

    /** The most player names a connect lists; past it, only the count. */
    private static final int MAX_LISTED_PLAYERS = 50;

    /**
     * Join a multiplayer server by address (#66).
     *
     * <p>Without it, reaching a dedicated server meant clicking Multiplayer, Direct Connect, typing the
     * address and clicking Join: five calls, only from the main menu, broken by any mod that replaces
     * the multiplayer screen, and silent about why a connection was refused. This is the Join button's
     * own call, made directly, followed by {@code client_rejoin}'s wait.
     */
    private static void registerConnect() {
        McpRegistry.registerTool(McpTool.named("client_connect")
            .title("Join a multiplayer server")
            .description("Connect to a multiplayer server by address, then wait until the player is in "
                + "the world and the chunks around them have arrived. Any world or server the client "
                + "is in is left first. To disconnect, use client_world_leave.\n\n"
                + "If the server refuses or drops the connection (missing mods, whitelist, wrong "
                + "version, server down), this fails with the reason the client was given.")
            .schema(JsonSchema.object()
                .string("address", "host or host:port, e.g. 'localhost:25565'. The port defaults to "
                    + "25565.")
                .integer("radius", "Chunks around the player that must have arrived before this "
                    + "returns. Default 2.", 0, 4)
                .integer("timeout_seconds", "Give up waiting after this long. Default 60.", 5,
                    MAX_REJOIN_SECONDS)
                .required("address")
                .build())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("World control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }
                final String address = context.requireString("address").trim();
                if (address.isEmpty() || address.matches(".*\\s.*")) {
                    return ToolResult.error("'address' is host or host:port, with no spaces; got '"
                        + address + "'.");
                }
                final int radius = context.getBoundedInt("radius", 2, 0, 4);
                final int timeoutSeconds = context.getBoundedInt("timeout_seconds", 60, 5,
                    MAX_REJOIN_SECONDS);

                JsonObject state = connectAndWait(context, address, address, false, radius, timeoutSeconds);
                if (state.has("disconnected")) {
                    return ToolResult.error("Connecting to " + address + " failed"
                        + disconnectedText(state)).withStructured(state);
                }
                if (!state.get("ready").getAsBoolean()) {
                    return ToolResult.error("The connection to " + address + " started, but the "
                        + "world was not ready within " + timeoutSeconds + "s; still waiting for "
                        + state.get("waitingFor").getAsString() + ". Check with client_gui_state, or "
                        + "wait with client_wait waitFor 'worldLoaded'.").withStructured(state);
                }
                JsonObject players = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return playersOnline();
                    }
                });
                state.addProperty("connected", true);
                state.add("players", players.get("players"));
                state.add("playerCount", players.get("playerCount"));
                return ToolResult.text("Connected to " + address + " in "
                    + state.get("elapsedMillis").getAsLong() + "ms; "
                    + players.get("playerCount").getAsInt() + " player(s) online.").withStructured(state);
            })
            .build());
    }

    /** {players: [names, up to MAX_LISTED_PLAYERS], playerCount}, from the tab list. Client thread. */
    private static JsonObject playersOnline() {
        Minecraft mc = Minecraft.getMinecraft();
        JsonArray names = new JsonArray();
        int count = 0;
        if (mc.getConnection() != null) {
            for (NetworkPlayerInfo info : mc.getConnection().getPlayerInfoMap()) {
                if (count++ < MAX_LISTED_PLAYERS) {
                    names.add(info.getGameProfile().getName());
                }
            }
        }
        JsonObject json = new JsonObject();
        json.add("players", names);
        json.addProperty("playerCount", count);
        return json;
    }

    /**
     * Leaves any world, connects to a server, and waits until the player is in it with the chunks
     * around them, the connection has failed, or the time is up. Shared by {@code client_rejoin} and
     * {@code client_connect}.
     *
     * @return the last {@link #rejoinState}, plus {@code server} and {@code elapsedMillis}
     */
    private static JsonObject connectAndWait(ToolContext context, final String name, final String address,
        final boolean lan, final int radius, int timeoutSeconds) throws Exception {
        long start = System.currentTimeMillis();
        // The world, a login still in progress and any connection left running behind it (#255): the
        // new connection is the only one open afterwards.
        JsonObject left = leaveLoadedWorld(context);
        // From the client tick, as the multiplayer screen's Join button runs it.
        ClientDeferredTasks.runNextTick(new Runnable() {
            @Override
            public void run() {
                FMLClientHandler.instance().connectToServer(new GuiMultiplayer(new GuiMainMenu()),
                    new ServerData(name, address, lan));
            }
        }).get(10, TimeUnit.SECONDS);

        long deadline = start + timeoutSeconds * 1000L;
        JsonObject state;
        while (true) {
            context.getCancellation().throwIfCancelled();
            state = context.onGameThread(new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    return rejoinState(radius);
                }
            });
            if (state.get("ready").getAsBoolean() || state.has("disconnected")
                || System.currentTimeMillis() > deadline) {
                break;
            }
            Thread.sleep(100L);
        }
        state.addProperty("server", address);
        state.addProperty("elapsedMillis", System.currentTimeMillis() - start);
        if (left.has("closedConnections")) {
            state.add("closedConnections", left.get("closedConnections"));
        }
        return state;
    }

    /** ": <why>", from a failed state's disconnect screen, or a pointer to where to look. */
    private static String disconnectedText(JsonObject state) {
        String reason = state.has("reason") ? state.get("reason").getAsString() : "";
        String message = state.has("message") ? state.get("message").getAsString() : "";
        String text = (reason + (reason.isEmpty() || message.isEmpty() ? "" : ": ") + message).trim();
        return text.isEmpty() ? ": the client is on the disconnected screen. See it with client_screenshot."
            : ": " + text;
    }

    /**
     * Why the client was disconnected, from the screen that says so. The title (such as "Failed to
     * connect to the server") and the message (the kick reason, Forge's list of missing mods, or the
     * network error) are private, so they are read by SRG name, which Forge maps to the development
     * name when run unobfuscated. Client thread.
     */
    private static void addDisconnectReason(GuiDisconnected screen, JsonObject json) {
        try {
            String reason = ObfuscationReflectionHelper.getPrivateValue(GuiDisconnected.class, screen,
                "field_146306_a");
            if (reason != null) {
                json.addProperty("reason", net.minecraft.client.resources.I18n.format(reason));
            }
            ITextComponent message = ObfuscationReflectionHelper.getPrivateValue(GuiDisconnected.class,
                screen, "field_146304_f");
            if (message != null) {
                json.addProperty("message", message.getUnformattedText());
            }
        }
        catch (RuntimeException e) {
            // A screen this build cannot read still reports that the connection failed.
            json.addProperty("reasonUnavailable", e.toString());
        }
    }

    /** Whether the rejoin has landed, and if not, what it is still waiting for. Client thread. */
    private static JsonObject rejoinState(int radius) {
        Minecraft mc = Minecraft.getMinecraft();
        JsonObject json = new JsonObject();
        String waitingFor = null;
        // Tested by type, never by class name: names are obfuscated in a released jar.
        if (mc.currentScreen instanceof GuiDisconnected) {
            json.addProperty("disconnected", true);
            addDisconnectReason((GuiDisconnected) mc.currentScreen, json);
            waitingFor = "the connection";
        } else if (mc.world == null || mc.player == null) {
            waitingFor = "the world to load";
        } else if (mc.currentScreen instanceof GuiDownloadTerrain) {
            waitingFor = "the terrain screen to close";
        } else {
            BlockPos at = GameJson.blockPosOf(mc.player);
            int missing = 0;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (!GameJson.isLoaded(mc.world, at.add(dx * 16, 0, dz * 16))) {
                        missing++;
                    }
                }
            }
            if (missing > 0) {
                waitingFor = missing + " chunk(s) around the player";
            } else {
                json.add("position", GameJson.blockPos(at));
            }
        }
        json.addProperty("ready", waitingFor == null);
        if (waitingFor != null) {
            json.addProperty("waitingFor", waitingFor);
        }
        return json;
    }
}
