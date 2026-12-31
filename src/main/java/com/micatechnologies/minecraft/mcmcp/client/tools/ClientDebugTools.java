package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.McmcpConstants;
import com.micatechnologies.minecraft.mcmcp.chunkload.CameraChunks;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.client.ChunkRenderHealth;
import com.micatechnologies.minecraft.mcmcp.client.ClientActivityBanner;
import com.micatechnologies.minecraft.mcmcp.client.ClientCamera;
import com.micatechnologies.minecraft.mcmcp.client.FrameCapture;
import com.micatechnologies.minecraft.mcmcp.client.RemoteCamera;
import com.micatechnologies.minecraft.mcmcp.client.TileEntityCoverage;
import com.micatechnologies.minecraft.mcmcp.client.ClientChatRecorder;
import com.micatechnologies.minecraft.mcmcp.client.ClientFrameClock;
import com.micatechnologies.minecraft.mcmcp.client.ClientInputScheduler;
import com.micatechnologies.minecraft.mcmcp.client.ClientStartupQuery;
import com.micatechnologies.minecraft.mcmcp.client.ScreenSampler;
import com.micatechnologies.minecraft.mcmcp.client.ScreenshotOutcome;
import com.micatechnologies.minecraft.mcmcp.client.WindowFocus;
import com.micatechnologies.minecraft.mcmcp.game.McmcpPaths;
import com.micatechnologies.minecraft.mcmcp.game.McmcpProcess;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpContent;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import com.micatechnologies.minecraft.mcmcp.tools.ScreenshotImages;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.annotation.Nullable;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.text.ITextComponent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Debugging and observation tools for the client: screenshots, GUI state, chat history and runtime
 * diagnostics.
 *
 * <h2>Screenshots return a path, not an image</h2>
 *
 * By default {@code client_screenshot} writes the PNG, returns its absolute path and attaches an MCP
 * resource link — it does not inline the image. That is a deliberate default and worth understanding
 * before overriding it: an inline frame costs a model something like a thousand tokens, and it is
 * spent whether or not it ends up looking at the picture. The path alone is enough for a developer
 * to open the file, and the resource link lets a client fetch the bytes on demand through
 * {@code resources/read}. Pass {@code inline: true} when the model genuinely needs to see the frame
 * in the same turn.
 *
 * <p>When it does, {@code max_dimension} decides what that costs. Without it the price of a
 * screenshot was set by how large the player happened to have dragged the game window — the same
 * question costing three times as much on a 1080p client as on a 720p one, for no more answer. See
 * {@link ScreenshotImages} for the arithmetic. The file on disk is never scaled; only the copy in the
 * response is.
 *
 * <p>Screenshots run on the client thread because reading the framebuffer requires a live OpenGL
 * context, which only that thread has. That is also why they capture the last rendered frame rather
 * than forcing a fresh render: forcing one from a scheduled task would draw a frame outside the
 * normal render loop, which is a good way to corrupt GL state.
 */
@SideOnly(Side.CLIENT)
public final class ClientDebugTools {

    /** Resource template through which a client can fetch a screenshot's bytes. */
    public static final String SCREENSHOT_URI_TEMPLATE =
        McmcpConstants.RESOURCE_SCHEME + "://client/screenshot/{name}";

    private ClientDebugTools() {
    }

    public static void register() {
        ClientChatRecorder.register();
        ClientCamera.register();
        registerScreenshot();
        registerScreenStats();
        registerGuiState();
        registerReadChat();
        registerRuntimeInfo();
        registerReloadResources();
    }

    // ------------------------------------------------------------------
    // Screenshots
    // ------------------------------------------------------------------

    private static void registerScreenshot() {
        ScreenshotOutcome.register();
        McpRegistry.registerTool(McpTool.named("client_screenshot")
            .title("Take screenshot")
            .description("Capture the game window and save it as a PNG under the game's screenshots "
                + "directory. Returns the absolute file path and a resource link.\n\n"
                + "The image is NOT included in the response unless you pass inline=true. Take the "
                + "path when you just need a record of what happened; take the image when you "
                + "actually need to look at the frame.\n\n"
                + "An inline image costs you roughly width x height / 750 tokens, so its price is set "
                + "by the size of the game window unless you say otherwise. Use max_dimension to say "
                + "otherwise: it caps the long edge of the inline copy only, and the file on disk is "
                + "always saved at full resolution.\n\n"
                + "Captures the most recently rendered frame, so anything drawn over the game — an "
                + "open GUI, a chat window, a debug overlay — appears in it, unless hideHud is set.\n\n"
                + "To see a place without moving the player, pass 'from' (and 'look_at', or "
                + "'yaw'/'pitch'): the frame is rendered from there, with no HUD, chat, open screen or "
                + "overlay, and nothing changes "
                + "for the server or other players. On a server, the chunks in view that the server has "
                + "stopped sending this client changes for are sent again first (view.refreshed), so the "
                + "picture is current; view.stale says when they could not be. A camera beyond the chunks this "
                + "client holds is a remote camera: the server streams that place's chunks to this client for the "
                + "shot and they are dropped after it (view.remoteCamera: chunksStreamed, ms), with the player left "
                + "where they are and no player lease taken. Entities (item frames, armour stands, mobs) are not in "
                + "a remote camera's frame. An older server or one without companion access cannot stream: the "
                + "view is then taken as before and remoteCamera.unavailable says why. 'fullbright' lights "
                + "everything for this one "
                + "frame — for night and interiors, without touching world time; the result's "
                + "'fullbrightApplied' says whether it took. Both are put back "
                + "before the call returns. 'bringPlayer' moves "
                + "the player to the camera for the capture and back afterwards instead (creative or spectator; "
                + "with input locked or the window in the background): for entities, or where a server cannot "
                + "stream.\n\n"
                + "'burst': {count, interval_ticks} saves count frames (2-" + MAX_BURST + "), one every "
                + "interval_ticks (1-40, at 50 ms a tick) from the first, named <name>_1 ... and returned as "
                + "paths, each with the ms after the first it was taken: an animation of a few ticks (a "
                + "door's swing) in one call. Not with inline. To shoot right after an action, use a "
                + "client_sequence with a screenshot step.\n\n"
                + "One perspective is the default. 'views' adds more: [{from, look_at | yaw/pitch, fov?, "
                + "fullbright?}...] (up to " + MAX_VIEWS + "), each rendered as above, and with this call's own "
                + "view as frame 1, tiled and numbered into contact sheets of up to " + ContactSheets.PER_SHEET
                + " frames under max_dimension: <name>_sheet.png, or <name>_sheet_1.png, _2 ... when there are "
                + "more frames than fit on one (sheets lists each with its frames). One call where several would "
                + "each cost a turn and a full-size image. With bringPlayer, the player is moved on to each view "
                + "whose chunks this client lacks, and home once at the end.\n\n"
                + "With bringPlayer the result says, at its top level, where the player started (startedAt), how "
                + "many moves the trip made (hops, the one to the first camera included), and whether they are "
                + "back there (returnedHome).")
            .schema(JsonSchema.object()
                .string("name", "File name for the screenshot, without a path. '.png' is appended if "
                    + "missing. Defaults to a timestamped name.")
                .bool("inline", "Include the PNG in the response as base64 image content. Costs "
                    + "tokens in proportion to its area; defaults to false.")
                .integer("max_dimension", "Longest edge of the INLINE copy, in pixels; the saved file "
                        + "keeps its full resolution. Useful values: 640 (~550 tokens) to check which "
                        + "screen is open or roughly where the player is looking, 1280 (~1,230, the "
                        + "default) to read GUI labels and the F3 overlay, 1568 (~1,850) for fine "
                        + "detail. Above 1568 nothing is gained — the image is downscaled to that "
                        + "before it reaches you either way. Ignored unless inline is true.",
                    ScreenshotImages.MIN_MAX_DIMENSION, ScreenshotImages.PROVIDER_CEILING)
                .array("from", "Camera eye position [x, y, z] for a view without moving the player.",
                    NUMBER)
                .array("look_at", "With 'from': the point [x, y, z] to aim the camera at.", NUMBER)
                .number("yaw", "With 'from', instead of look_at: degrees clockwise from south. "
                    + "Defaults to the player's.", -360.0D, 360.0D)
                .number("pitch", "With 'from', instead of look_at: degrees down from horizontal; 90 "
                    + "looks straight down. Defaults to the player's.", -90.0D, 90.0D)
                .number("fov", "Field of view in degrees for this frame; wide for aerials.",
                    MIN_FOV, MAX_FOV)
                .bool("fullbright", "Light everything fully for this frame. Default false.")
                .bool("hideHud", "Keep the HUD, hand, chat, any open screen and MCMCP's banners out of "
                    + "this frame, as F1 does. Always so with 'from'. Default false.")
                .integer("settle_ms", "With 'from': most time to let chunk meshes build at the new "
                    + "viewpoint before capturing. Default 5000.", 0, MAX_SETTLE_MILLIS)
                .bool("refresh", "With 'from' on a server: resend the chunks in view first. Default true.")
                .bool("remoteCamera", "With 'from' beyond the chunks this client holds: have the server stream "
                    + "them for the shot. Default true.")
                .bool("bringPlayer", "With 'from': move the player to the camera first, so its chunks load, "
                    + "and back to where they were, facing the same way, after the capture. Takes the player's "
                    + "lease for the trip, so it waits its turn behind other agents using the same player, and "
                    + "waits while a person is at the keyboard or mouse; a person who takes the player over "
                    + "during the trip is not moved back (playerNotReturned says so).")
                .integer("bringWaitSeconds", "With bringPlayer: how long to wait for another agent to finish with "
                    + "the player. Default 30.", 0, 120)
                .string(com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools.LEASE_TOKEN,
                    "With bringPlayer: the leaseToken of a lease on this player you already hold (a pipeline's "
                    + "player block, a script's agent): the trip runs under it instead of taking its own.")
                .string("agent", com.micatechnologies.minecraft.mcmcp.mcp.CallerId.AGENT_ARGUMENT)
                .bool("notifyMods", "Save through the game, so other mods' screenshot handlers run too (one "
                    + "may copy it to the person's clipboard). Default false.")
                .property("burst", Json.obj("type", "object"))
                .property("views", viewsSchema())
                .array("crop", "Keep only [x, y, width, height] of the frame: pixels, or fractions of it "
                    + "when all four are 0-1 ([0.25, 0.25, 0.5, 0.5] is the middle). Saved beside the full "
                    + "frame and returned as the path, at full resolution: an image costs by area, inline or "
                    + "read from the file.", NUMBER)
                .build())
            .clientOnly()
            .handler(context -> withCaptureLock(context, () -> {
                if (!McmcpConfig.isAllowScreenshots()) {
                    return ToolResult.error("Screenshots are disabled by permissions.allowScreenshots "
                        + "in the MCMCP config.");
                }
                if (context.has("burst")) {
                    return burst(context);
                }
                if (context.has("views")) {
                    return views(context);
                }

                final double[] crop = numbers(context.getArguments(), "crop", 4);
                if (context.has("crop") && (crop == null || crop[2] <= 0 || crop[3] <= 0)) {
                    return ToolResult.error("'crop' is [x, y, width, height] with a positive width and height, "
                        + "in pixels or as fractions 0-1. Nothing was captured.");
                }
                final double[] from = vector(context.getArguments(), "from");
                final double[] lookAt = vector(context.getArguments(), "look_at");
                if ((context.has("from") && from == null) || (context.has("look_at") && lookAt == null)) {
                    return ToolResult.error("'from' and 'look_at' are each three numbers: [x, y, z].");
                }
                if (from == null && (lookAt != null || context.has("yaw") || context.has("pitch")
                    || context.has("settle_ms") || context.has("bringPlayer") || context.has("bringWaitSeconds"))) {
                    return ToolResult.error("'look_at', 'yaw', 'pitch', 'settle_ms' and 'bringPlayer' aim a "
                        + "detached camera, so they need 'from'. Nothing was captured.");
                }
                final boolean bringPlayer = context.getBoolean("bringPlayer", false);
                // A screenshot is taken through the emergency stop, but one that moves the player first
                // is not only a screenshot: nothing moves a player while the stop is set.
                if (bringPlayer && com.micatechnologies.minecraft.mcmcp.game.Estop.active()) {
                    return ToolResult.error(com.micatechnologies.minecraft.mcmcp.game.Estop.refusal()
                        + " A screenshot without bringPlayer still works.")
                        .withStructured(com.micatechnologies.minecraft.mcmcp.game.Estop.marker());
                }
                final boolean fullbright = context.getBoolean("fullbright", false);
                final float fov = context.has("fov")
                    ? (float) Math.max(MIN_FOV, Math.min(MAX_FOV, context.getDouble("fov", 70.0D)))
                    : Float.NaN;
                final boolean hideHud = context.getBoolean("hideHud", false);
                final boolean overriding = from != null || fullbright || hideHud || !Float.isNaN(fov);
                if (from != null && !ClientCamera.canDetach()) {
                    return ToolResult.error("A detached camera is not available in this game: the "
                        + "render view field could not be found. Nothing was captured.");
                }

                final String requestedName = context.getString("name", null);
                final boolean inline = context.getBoolean("inline", false);
                final boolean notifyMods = context.getBoolean("notifyMods", false);
                final int maxDimension = context.getBoundedInt("max_dimension",
                    ScreenshotImages.DEFAULT_MAX_DIMENSION,
                    ScreenshotImages.MIN_MAX_DIMENSION, ScreenshotImages.PROVIDER_CEILING);

                final String fileName = buildScreenshotName(requestedName);
                if (fileName == null) {
                    return ToolResult.error("The 'name' argument must be a plain file name with no "
                        + "path separators.");
                }

                // The whole capture happens on the client thread: it reads pixels back
                // out of the framebuffer, which needs the GL context that only that thread holds.
                final JsonObject view;
                final JsonObject capture;
                // With bringPlayer: startedAt, hops, returnedHome ... at the top of the result, where a
                // contact sheet has them, as well as under 'view', where a single shot always had them.
                final JsonObject tripFields = new JsonObject();
                // The activity line is for the person at the screen. Kept out of the frame, and when
                // it was on screen, one frame is let through first so the one read has not got it in.
                try {
                    if (ClientActivityBanner.beginCapture()) {
                        ClientFrameClock.await(2, 0, 1000L);
                    }
                    if (!overriding) {
                        view = null;
                        // A view of a contact sheet drawn from the player after a remote view: the grid
                        // came home with nothing built (#244).
                        settleAtPlayerIfGridMoved(context, new JsonObject());
                        capture = context.onGameThread(new Callable<JsonObject>() {
                            @Override
                            public JsonObject call() {
                                return captureScreenshot(fileName, notifyMods);
                            }
                        });
                    }
                    else {
                        // A remote camera's chunks are dropped when the outermost screenshot call ends
                        // (a contact sheet's, when this is one of its views), however it ends (#244).
                        final RemoteCamera.Scope ownScope = from != null ? RemoteCamera.enter() : null;
                        JsonObject closedScope = null;
                        JsonObject shot = null;
                        // A refused view's structured result, which the trip's fields are added to.
                        JsonObject refused = null;
                        try {
                        final double yawArgument = context.getDouble("yaw", Double.NaN);
                        final double pitchArgument = context.getDouble("pitch", Double.NaN);
                        com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.Trip trip = null;
                        if (bringPlayer) {
                            try {
                                trip = com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.bring(context, from,
                                    context.getBoundedInt("bringWaitSeconds", 30, 0, 120) * 1000L);
                            }
                            catch (IllegalStateException e) {
                                return ToolResult.error(e.getMessage() + " Nothing was captured.");
                            }
                        }
                        final com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.Trip broughtFrom = trip;
                        // A view of somewhere the player is not: the server sends this client the chunks
                        // it has stopped sending it changes for, so the picture is of the world as it is
                        // (#187). Before the camera moves, so a slow load is not on the camera's clock.
                        // Beyond the chunks this client holds, the server streams the camera's for the
                        // shot instead (#244): fresh from the server, so no refresh is needed after it.
                        final RemoteCamera.Prepared remote = from != null
                            ? RemoteCamera.prepare(context, from, lookAt, bringPlayer, context.getBoolean("remoteCamera", true))
                            : null;
                        final boolean streamed = remote != null && remote.streamed();
                        final JsonObject refreshed = from != null && !bringPlayer && !streamed
                            && context.getBoolean("refresh", true) ? refreshView(context, from, lookAt) : null;
                        try {
                        final Object[] ownCamera = new Object[1];
                        view = context.onGameThread(new Callable<JsonObject>() {
                            @Override
                            public JsonObject call() {
                                JsonObject applied = applyView(from, lookAt, yawArgument, pitchArgument, fov,
                                    fullbright, hideHud);
                                ownCamera[0] = ClientCamera.current();
                                if (from != null && !bringPlayer && !applied.has("error") && !streamed) {
                                    noteFreshness(applied, from, lookAt, refreshed);
                                }
                                if (remote != null && remote.report != null) {
                                    applied.add("remoteCamera", remote.report);
                                }
                                return applied;
                            }
                        });
                        shot = view;
                        if (view.has("error")) {
                            // Filled in with the trip's fields when the player is back, below.
                            refused = failedShot(view, tripFields);
                            if (remote != null && remote.cameraNotSent() != null) {
                                // The server was asked for this chunk and had none to send: not a render
                                // distance problem, which is what the plain refusal would say.
                                view.addProperty("error", remote.cameraNotSent());
                                return ToolResult.error(remote.cameraNotSent() + " Nothing was captured.")
                                    .withStructured(refused);
                            }
                            String unstreamed = remote != null && remote.report != null && remote.report.has("unavailable")
                                ? " A remote camera was not possible: " + remote.report.get("unavailable").getAsString()
                                + "." : "";
                            return ToolResult.error(view.get("error").getAsString() + unstreamed + " Nothing was "
                                + "captured.").withStructured(refused);
                        }
                        try {
                            // A tick for the lightmap to pick up the new gamma, frames for the camera.
                            ClientFrameClock.await(2, 1, 3000L);
                            if (from != null) {
                                int settleMillis = context.getBoundedInt("settle_ms", 5000, 0, MAX_SETTLE_MILLIS);
                                // Chunks a remote camera asked for and was not sent are not waited for.
                                java.util.Set<Long> notComing = remote != null ? remote.notComing()
                                    : java.util.Collections.<Long>emptySet();
                                settleChunkMeshes(context, settleMillis, view, from, streamed, notComing);
                                settleTileEntities(context, settleMillis, view, from, notComing);
                                retakeIfNothingDrawn(context, settleMillis, view, from, streamed, notComing);
                            }
                            else {
                                settleAtPlayerIfGridMoved(context, view);
                            }
                            capture = context.onGameThread(new Callable<JsonObject>() {
                                @Override
                                public JsonObject call() {
                                    // Restored in the same task that reads the frame, so the player
                                    // never sees a frame of the detached view after the capture.
                                    if (fullbright) {
                                        // Whether it took, read from the lightmap the frame was drawn
                                        // with: a no-op fullbright looked exactly like a black cave (#99).
                                        int darkest = ClientCamera.darkestLight();
                                        if (darkest >= 0) {
                                            view.addProperty("darkestLight", darkest);
                                            view.addProperty("fullbrightApplied", darkest >= 192);
                                        }
                                    }
                                    try {
                                        // Never another call's frame (#178): if the view standing now
                                        // is not the one this call applied, say so instead.
                                        if (ClientCamera.current() != ownCamera[0]) {
                                            JsonObject moved = new JsonObject();
                                            moved.addProperty("cameraMoved", true);
                                            return moved;
                                        }
                                        // What the frame about to be read drew terrain from (#245): a
                                        // view of sky only came back from a sheet with nothing said.
                                        int drawn = ChunkRenderHealth.sectionsDrawn(Minecraft.getMinecraft());
                                        if (drawn >= 0) {
                                            view.addProperty("sectionsDrawn", drawn);
                                        }
                                        if (drawn == 0) {
                                            view.addProperty("blank", true);
                                            if (from != null) {
                                                view.add("cameraSection", ChunkRenderHealth.describeSection(
                                                    Minecraft.getMinecraft(), from[0], from[1], from[2]));
                                            }
                                        }
                                        return captureScreenshot(fileName, notifyMods);
                                    }
                                    finally {
                                        ClientCamera.restore();
                                    }
                                }
                            });
                        }
                        finally {
                            context.onGameThread(new Callable<Void>() {
                                @Override
                                public Void call() {
                                    ClientCamera.restore();
                                    return null;
                                }
                            });
                        }
                        }
                        finally {
                            if (broughtFrom != null) {
                                try {
                                    // Back where they were even if the capture failed. Retried, and a
                                    // failure says so loudly: it leaves the player at the camera (#129).
                                    com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.back(context,
                                        broughtFrom, from);
                                }
                                finally {
                                    // Here, so a shot refused after the trip says where the player is too:
                                    // a pipeline gating on returnedHome needs it most then.
                                    broughtFrom.report(tripFields);
                                    if (broughtFrom.turn.waitedFor != null) {
                                        tripFields.addProperty("waitedForPlayerMs", broughtFrom.turn.waitedMillis);
                                        tripFields.addProperty("waitedFor", broughtFrom.turn.waitedFor);
                                    }
                                    for (java.util.Map.Entry<String, JsonElement> entry : tripFields.entrySet()) {
                                        if (shot != null) {
                                            shot.add(entry.getKey(), entry.getValue());
                                        }
                                        if (refused != null) {
                                            refused.add(entry.getKey(), entry.getValue());
                                        }
                                    }
                                }
                            }
                        }
                        }
                        finally {
                            closedScope = RemoteCamera.exit(context, ownScope);
                            JsonObject said = shot == null ? null : Json.getObject(shot, "remoteCamera");
                            if (closedScope != null && said != null) {
                                // What the call's own scope did once the frame was taken: what it dropped,
                                // and the player's sections rebuilt once the view came home.
                                for (java.util.Map.Entry<String, JsonElement> entry : closedScope.entrySet()) {
                                    if (!"views".equals(entry.getKey()) && !"chunksStreamed".equals(entry.getKey())
                                        && !"ms".equals(entry.getKey())) {
                                        said.add(entry.getKey(), entry.getValue());
                                    }
                                }
                            }
                        }
                    }
                }
                finally {
                    ClientActivityBanner.endCapture();
                }

                if (capture.has("cameraMoved")) {
                    return ToolResult.error("The view this call set up was replaced before its frame was "
                        + "read (something else moved the camera, or it stood past its 60 s limit), so "
                        + "nothing was captured rather than another view's frame. Try again.")
                        .withStructured(failedShot(view, tripFields));
                }
                final String savedPath = capture.get("path").getAsString();
                File file = new File(savedPath);
                if (!file.isFile() || capture.has("reason")) {
                    // Never "saved" when nothing was written. The text used to say so regardless,
                    // and only exists=false in the structured half disagreed — a model reading the
                    // text believed it had a frame (#29).
                    return ToolResult.error("No screenshot was written to " + savedPath + ". "
                        + capture.get("reason").getAsString()).withStructured(failedShot(view, tripFields));
                }

                // A crop is written beside the full frame and becomes the path returned: an image is
                // charged by area wherever it is read, inline or from the file, so the part under test
                // at full resolution costs a fraction of the frame. The full frame stays, as fullPath.
                // A frame of one dark colour is almost never the scene: a view the renderer had not
                // built came out so, reported as settled (#115). Said, not refused: the file is real.
                String blankWarning = null;
                BufferedImage written = ImageIO.read(file);
                if (written != null && ScreenshotImages.isBlankDark(written)) {
                    blankWarning = "The frame is one dark colour: the view was probably not rendered"
                        + (from != null ? " (chunks round the camera not built, or the camera is inside a "
                        + "solid block; try a longer settle_ms, or move 'from' into open air)" : "")
                        + ". Check it before trusting it.";
                }
                else if (view != null && Json.getBoolean(view, "blank", false)) {
                    // Sky and nothing else: no chunk section in view had a mesh to draw (#245).
                    blankWarning = blankViewWarning(view);
                }
                JsonObject cropped = null;
                String shownPath = savedPath;
                if (crop != null) {
                    BufferedImage full = ImageIO.read(file);
                    if (full == null) {
                        return ToolResult.error("The screenshot at " + savedPath + " could not be read back to "
                            + "crop. The full frame is there.");
                    }
                    int[] rect = ScreenshotImages.cropRect(crop, full.getWidth(), full.getHeight());
                    if (rect == null) {
                        return ToolResult.error("'crop' " + Arrays.toString(crop) + " lies outside the "
                            + full.getWidth() + " x " + full.getHeight() + " frame. The full frame is at "
                            + savedPath + ".");
                    }
                    String stem = file.getName().endsWith(".png")
                        ? file.getName().substring(0, file.getName().length() - 4) : file.getName();
                    File part = new File(file.getParentFile(), stem + "-crop.png");
                    ImageIO.write(full.getSubimage(rect[0], rect[1], rect[2], rect[3]), "png", part);
                    cropped = new JsonObject();
                    JsonArray box = new JsonArray();
                    for (int value : rect) {
                        box.add(value);
                    }
                    cropped.add("rect", box);
                    cropped.addProperty("frameWidth", full.getWidth());
                    cropped.addProperty("frameHeight", full.getHeight());
                    cropped.addProperty("fullPath", savedPath);
                    file = part;
                    shownPath = part.getAbsolutePath();
                }

                // The resource template resolves names under screenshots/, which a redirected file
                // is not in. A crop is named for its frame, so it is given by path only.
                boolean linkable = !capture.has("redirected") && cropped == null;

                JsonObject structured = new JsonObject();
                structured.addProperty("path", shownPath);
                if (blankWarning != null) {
                    structured.addProperty("warning", blankWarning);
                }
                if (cropped != null) {
                    structured.add("crop", cropped);
                }
                structured.addProperty("name", file.getName());
                structured.addProperty("exists", true);
                structured.addProperty("bytes", file.length());
                if (capture.has("fallback")) {
                    structured.add("fallback", capture.get("fallback"));
                }
                if (capture.has("redirected")) {
                    structured.addProperty("redirected", true);
                }
                if (view != null) {
                    structured.add("view", view);
                }
                for (java.util.Map.Entry<String, JsonElement> entry : tripFields.entrySet()) {
                    structured.add(entry.getKey(), entry.getValue());
                }
                if (linkable) {
                    structured.addProperty("resourceUri",
                        McmcpConstants.RESOURCE_SCHEME + "://client/screenshot/" + fileName);
                }

                ToolResult result = ToolResult.text("Screenshot saved to " + shownPath
                        + (capture.has("fallback")
                            ? " (written by MCMCP directly: " + capture.get("fallback").getAsString()
                                + ")"
                            : "")
                        + (capture.has("redirected")
                            ? " (a mod's ScreenshotEvent handler moved it there)"
                            : "")
                        + (blankWarning != null ? ". WARNING: " + blankWarning : "")
                        // In the text too: a model that read only "saved" reported finished work as not
                        // built from a picture of the chunks as they had been (#187).
                        + (view != null && view.has("staleReason")
                            ? ". WARNING: this view may be out of date. " + view.get("staleReason").getAsString() : ""))
                    .withStructured(structured);
                if (linkable) {
                    result.withContent(McpContent.resourceLink(
                        structured.get("resourceUri").getAsString(),
                        fileName,
                        "Screenshot captured from the Minecraft client.",
                        "image/png"));
                }

                if (inline) {
                    // Read the frame back off disk rather than capturing it a second time. Three
                    // things fall out of that and all of them matter: the framebuffer is not read
                    // twice, no image object crosses back off the game thread, and the inline copy
                    // is provably the same picture as the file — including any change a mod's
                    // ScreenshotEvent handler made to it on the way out.
                    BufferedImage full = ImageIO.read(file);
                    if (full == null) {
                        return ToolResult.error("The screenshot at " + savedPath + " could not be "
                            + "decoded as an image. Read the resource link instead.");
                    }
                    BufferedImage sent = ScreenshotImages.fitWithin(full, maxDimension);
                    byte[] png = sent == full
                        ? Files.readAllBytes(file.toPath())
                        : ScreenshotImages.toPng(sent);

                    structured.addProperty("capturedWidth", full.getWidth());
                    structured.addProperty("capturedHeight", full.getHeight());
                    structured.addProperty("inlineWidth", sent.getWidth());
                    structured.addProperty("inlineHeight", sent.getHeight());
                    structured.addProperty("inlineBytes", png.length);
                    structured.addProperty("approximateImageTokens",
                        ScreenshotImages.approximateTokens(sent.getWidth(), sent.getHeight()));

                    result.withContent(McpContent.image(png, "image/png"));
                }
                return result;
            }))
            .build());
    }

    /** A refused shot's structured half: its view, and a trip's fields at the top, as a taken one has them. */
    private static JsonObject failedShot(@Nullable JsonObject view, JsonObject tripFields) {
        JsonObject json = new JsonObject();
        if (view != null) {
            json.add("view", view);
        }
        for (java.util.Map.Entry<String, JsonElement> entry : tripFields.entrySet()) {
            json.add(entry.getKey(), entry.getValue());
        }
        return json;
    }

    /** A screenshot call's work, run while it holds the client's capture lock. */
    private interface Capture {
        ToolResult run() throws Exception;
    }

    /**
     * One screenshot at a time on this client, in the order they asked (#178). The camera, the
     * full-bright gamma and a brought player are this client's alone: two agents on one connection took
     * shots at once, one applied its camera over the other's mid-settle, and each got the other's frame.
     * Held for the whole call, the trip and every view of a sheet included (reentrant, so a sheet's own
     * views pass). A plain shot waits too: taken while another's camera stood, it captured that view.
     */
    private static final ReentrantLock CAPTURE_LOCK = new ReentrantLock(true);

    private static ToolResult withCaptureLock(ToolContext context, Capture capture) throws Exception {
        long waitMillis = Math.max(30, context.getBoundedInt("bringWaitSeconds", 30, 0, 120) + 30) * 1000L;
        long deadline = System.currentTimeMillis() + waitMillis;
        while (!CAPTURE_LOCK.tryLock(1000L, TimeUnit.MILLISECONDS)) {
            context.getCancellation().throwIfCancelled();
            // Alive while it waits: the orchestrator gives up on a call that is silent for 120 s.
            context.reportProgress(0, 1, "waiting for another screenshot on this client to finish");
            if (System.currentTimeMillis() > deadline) {
                return ToolResult.error("Another screenshot on this client was still being taken after "
                    + waitMillis / 1000 + " s, so this one was not. Nothing was captured; try again.");
            }
        }
        try {
            return capture.run();
        }
        catch (com.micatechnologies.minecraft.mcmcp.protocol.JsonRpcException e) {
            // A world starting or stopping holds the client thread for seconds and is over by itself
            // (#259): a busy tool error that says so and when to look again, not a bare timeout.
            String world = com.micatechnologies.minecraft.mcmcp.client.ClientBusy.worldChange(Minecraft.getMinecraft());
            if (e.getCode() != com.micatechnologies.minecraft.mcmcp.protocol.JsonRpcException.REQUEST_TIMED_OUT
                || world == null) {
                throw e;
            }
            JsonObject busy = new JsonObject();
            busy.addProperty("reason", "client_world_changing");
            busy.addProperty("clientBusy", world);
            busy.addProperty("retryAfterMs", WORLD_CHANGE_RETRY_MILLIS);
            throw new com.micatechnologies.minecraft.mcmcp.mcp.ToolBusyException("The client is busy ("
                + world + ") and drew no frame to capture. Nothing was captured. Wait for it, with client_wait "
                + "waitFor 'worldLoaded' (or until the main menu is up when leaving), then take the screenshot "
                + "again.", busy, !context.getBoolean("bringPlayer", false));
        }
        finally {
            CAPTURE_LOCK.unlock();
        }
    }

    /** How long a screenshot refused while a world starts or stops says to wait before retrying. */
    private static final long WORLD_CHANGE_RETRY_MILLIS = 2000L;

    /**
     * The warning for a frame that drew no terrain ({@code view.blank}): what the view's own counts say
     * about why, so the reader does not have to look for it. Built from fields the view already has.
     */
    static String blankViewWarning(JsonObject view) {
        StringBuilder text = new StringBuilder("The frame drew no terrain: no chunk section in view had anything "
            + "to draw, so it is sky only");
        List<String> why = new java.util.ArrayList<>();
        JsonObject remote = Json.getObject(view, "remoteCamera");
        if (remote != null && Json.getInt(remote, "notSent", 0) > 0) {
            why.add(Json.getInt(remote, "notSent", 0) + " chunks the remote camera asked for were not sent");
        }
        if (view.has("chunksNotSentAtCamera")) {
            why.add(Json.getInt(view, "chunksNotSentAtCamera", 0) + " chunks round the camera were never sent");
        }
        if (view.has("chunksMissingAtCamera")) {
            why.add("chunks missing at the camera: " + Json.getString(view, "chunksMissingAtCamera", ""));
        }
        if (!Json.getBoolean(view, "meshesSettled", true)) {
            why.add("the meshes had not settled");
        }
        JsonObject section = Json.getObject(view, "cameraSection");
        String mesh = section == null ? null : Json.getString(section, "mesh", null);
        if (section != null && !Json.getBoolean(section, "chunkLoaded", true)) {
            why.add("the camera's own chunk is not on this client");
        }
        else if ("unbuilt".equals(mesh) || "queued".equals(mesh)) {
            why.add("the camera's own section had no mesh yet");
        }
        else if ("none".equals(mesh)) {
            why.add("the camera is outside the sections the renderer draws");
        }
        if (!why.isEmpty()) {
            text.append(" (").append(String.join("; ", why)).append(")");
        }
        text.append(". If the camera was not meant to look at open sky, check 'from' and 'look_at', or try a longer "
            + "settle_ms.");
        return text.toString();
    }

    /**
     * Saves the last rendered frame as {@code screenshots/<fileName>}. Client thread only.
     *
     * <p>Read and written here, past the game's screenshot code, so Forge's {@code ScreenshotEvent} is
     * not posted: a mod that handles it handles the person's own screenshots, and LoliASM's copied each
     * of an agent's over whatever was on the clipboard (#265).
     *
     * <p>{@code notifyMods} goes through {@code ScreenShotHelper.saveScreenshot} first. That method never
     * throws: every failure, and a mod cancelling the save, comes back only as the chat component it
     * returns. When the file is missing afterwards the frame is written here after all, and the reason
     * the helper failed is kept.
     *
     * @return {@code path}, plus {@code fallback} (why the game's own save did not do),
     *         {@code redirected} (a handler aimed the save elsewhere) or {@code reason} (why there is
     *         no file at all)
     */
    private static JsonObject captureScreenshot(String fileName, boolean notifyMods) {
        Minecraft mc = Minecraft.getMinecraft();
        File gameDirectory = McmcpPaths.gameDirectory();
        File target = canonical(new File(new File(gameDirectory, "screenshots"), fileName));

        // A reused name must give this frame, never the last one (#189). When the game's own save
        // failed, the file already there under that name passed for the one just written: same bytes,
        // same picture, and nothing to say the save had failed. So the old file goes first; one that
        // cannot be deleted is remembered, and counts as written only once it has changed.
        final boolean leftover = target.isFile() && !target.delete();
        final long leftoverModified = leftover ? target.lastModified() : 0L;
        final long leftoverLength = leftover ? target.length() : 0L;

        JsonObject json = new JsonObject();
        String why = null;
        if (notifyMods) {
            ScreenshotOutcome.reset();
            ITextComponent reply = ScreenShotHelper.saveScreenshot(gameDirectory, fileName,
                mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
            File written = ScreenshotOutcome.getFile();
            if (!ScreenshotOutcome.wasCancelled() && written != null && written.isFile()
                && !canonical(written).equals(target)) {
                json.addProperty("path", written.getAbsolutePath());
                json.addProperty("redirected", true);
                return json;
            }
            json.addProperty("path", target.getAbsolutePath());
            if (target.isFile()
                && !(leftover && target.lastModified() == leftoverModified && target.length() == leftoverLength)) {
                return json;
            }

            if (ScreenshotOutcome.wasCancelled()) {
                String message = ScreenshotOutcome.getCancelMessage();
                why = "a mod cancelled the save" + (message == null ? "" : " (\"" + message + "\")");
            } else if (!ScreenshotOutcome.wasSeen()) {
                why = "the capture failed before it could be saved"
                    + (reply == null ? "" : " (\"" + reply.getUnformattedText() + "\")");
            } else {
                why = "the game reported \"" + (reply == null ? "nothing" : reply.getUnformattedText())
                    + "\"";
            }
        }

        json.addProperty("path", target.getAbsolutePath());
        String before = why == null ? "" : "Saving it through the game failed: " + why + ". ";
        try {
            BufferedImage image = FrameCapture.read();
            target.getParentFile().mkdirs();
            ImageIO.write(image, "png", target);
        } catch (Exception | LinkageError e) {
            json.addProperty("reason", before + "Writing the frame failed: " + e + ".");
            return json;
        }
        if (!target.isFile()) {
            json.addProperty("reason", before + "Writing the frame produced no file.");
            return json;
        }
        if (leftover && target.lastModified() == leftoverModified && target.length() == leftoverLength) {
            // The earlier file of this name is still there, unchanged: say so rather than return it.
            json.addProperty("stale", true);
            json.addProperty("reason", before + "The file already there under this name could be neither replaced "
                + "nor deleted, so it is an EARLIER frame. Use another name.");
            return json;
        }
        if (why != null) {
            json.addProperty("fallback", why);
        }
        return json;
    }

    /** Item schema for the coordinate arrays. */
    private static final JsonObject NUMBER = Json.obj("type", new JsonPrimitive("number"));

    private static final double MIN_FOV = 10.0D;
    private static final double MAX_FOV = 130.0D;
    private static final int MAX_SETTLE_MILLIS = 20_000;

    /** Most frames one burst saves: each is a full-size PNG on disk. */
    static final int MAX_BURST = 32;

    /** Most extra views one call takes, so at most this plus one frames over its sheets. */
    static final int MAX_VIEWS = ContactSheets.MAX_FRAMES - 1;

    /** The 'views' schema, with its bound published: a model sends however many it is not told it cannot. */
    private static JsonObject viewsSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "array");
        schema.addProperty("description", "Extra perspectives, each {from, look_at | yaw/pitch, fov?, fullbright?, "
            + "bringPlayer?}. Up to " + MAX_VIEWS + "; past " + (ContactSheets.PER_SHEET - 1) + " they go on "
            + "more than one sheet.");
        schema.addProperty("maxItems", MAX_VIEWS);
        schema.add("items", Json.obj("type", "object"));
        return schema;
    }

    /** [x, y, z] to a hundredth of a block, or null when unknown. */
    private static JsonElement rounded(double[] at) {
        if (at == null || Double.isNaN(at[0])) {
            return com.google.gson.JsonNull.INSTANCE;
        }
        JsonArray a = new JsonArray();
        for (double v : at) {
            a.add(Math.round(v * 100.0D) / 100.0D);
        }
        return a;
    }

    /** [x, y, z] as numbers, or null. */
    @javax.annotation.Nullable
    private static double[] xyz(@javax.annotation.Nullable JsonElement raw) {
        if (raw == null || !raw.isJsonArray() || raw.getAsJsonArray().size() != 3) {
            return null;
        }
        JsonArray a = raw.getAsJsonArray();
        return new double[] {a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble()};
    }

    /**
     * This call's own view and the extra perspectives in 'views', each a capture of its own, tiled into
     * one contact sheet. The default stays one perspective: the sheet exists only when asked for.
     */
    private static ToolResult views(ToolContext context) throws Exception {
        JsonElement raw = context.getArguments().get("views");
        if (raw == null || !raw.isJsonArray() || raw.getAsJsonArray().size() == 0) {
            return ToolResult.error("'views' is a list of {from, look_at | yaw/pitch, fov?, fullbright?}.");
        }
        if (raw.getAsJsonArray().size() > MAX_VIEWS) {
            // Before anything moves the player.
            return ToolResult.error("'views' has " + raw.getAsJsonArray().size() + " entries; one call takes at most "
                + MAX_VIEWS + " (" + ContactSheets.MAX_FRAMES + " frames with its own view). Nothing was captured "
                + "and the player was not moved. Split them over calls.");
        }
        if (context.has("burst")) {
            return ToolResult.error("'views' and 'burst' do not combine. Nothing was captured.");
        }
        String base = context.getString("name", null);
        if (base == null || base.isEmpty()) {
            base = "views-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
        }
        base = base.endsWith(".png") ? base.substring(0, base.length() - 4) : base;
        McpTool single = McpRegistry.tool("client_screenshot", context.getSide());

        List<JsonObject> shots = new java.util.ArrayList<>();
        JsonObject own = new JsonObject();
        for (java.util.Map.Entry<String, JsonElement> entry : context.getArguments().entrySet()) {
            if (!"views".equals(entry.getKey()) && !"name".equals(entry.getKey()) && !"inline".equals(entry.getKey())
                && !"max_dimension".equals(entry.getKey())) {
                own.add(entry.getKey(), entry.getValue());
            }
        }
        shots.add(own);
        for (JsonElement view : raw.getAsJsonArray()) {
            if (!view.isJsonObject()) {
                return ToolResult.error("Each view is an object {from, look_at | yaw/pitch, ...}. Nothing was captured.");
            }
            JsonObject args = new JsonObject();
            for (java.util.Map.Entry<String, JsonElement> entry : view.getAsJsonObject().entrySet()) {
                args.add(entry.getKey(), entry.getValue());
            }
            if (context.has("notifyMods") && !args.has("notifyMods")) {
                args.add("notifyMods", context.getArguments().get("notifyMods"));
            }
            shots.add(args);
        }

        // bringPlayer on the call's own view takes the player there once for the whole sheet (#152),
        // and keeps them until the last view has rendered. Before each extra view, the player is moved
        // on to its camera, under the same trip, when the client does not yet hold the chunk under it
        // or it lies past the render distance from where they stand (#168): a throttled client had not
        // been sent chunks 150 blocks off, though they were well inside the render distance.
        double[] ownFrom = xyz(own.get("from"));
        com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.Trip trip = null;
        double reach = 0.0D;
        if (Json.getBoolean(own, "bringPlayer", false) && ownFrom != null) {
            try {
                trip = com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.bring(context, ownFrom,
                    Math.max(0, Math.min(120, Json.getInt(own, "bringWaitSeconds", 30))) * 1000L);
            }
            catch (IllegalStateException e) {
                return ToolResult.error(e.getMessage() + " Nothing was captured.");
            }
            own.remove("bringPlayer");
            own.remove("bringWaitSeconds");
            reach = context.onGameThread(() ->
                Math.max(2, Minecraft.getMinecraft().gameSettings.renderDistanceChunks - 2) * 16.0D);
        }

        JsonArray paths = new JsonArray();
        JsonArray failed = new JsonArray();
        // Views whose frame was taken and shows nothing: sky only, or one dark colour.
        JsonArray blankViews = new JsonArray();
        // Each view's drawn-section count, by view number: null for a failed view or one that cannot say.
        Integer[] drawnByView = new Integer[shots.size()];
        JsonArray stoodAt = new JsonArray();
        List<BufferedImage> frames = new java.util.ArrayList<>();
        // The view each frame is of, from 1: its label on the sheet, since a failed view leaves a gap.
        List<String> frameViews = new java.util.ArrayList<>();
        double[] standing = ownFrom;
        String returnFailure = null;
        // One remote-camera scope for the whole sheet (#244): a view whose chunks an earlier view streamed
        // reuses them, and all are dropped once, at the end.
        RemoteCamera.Scope sheetScope = RemoteCamera.enter();
        JsonObject remoteSummary = null;
        try {
            for (int i = 0; i < shots.size(); i++) {
                JsonObject args = shots.get(i);
                args.addProperty("name", base + "_" + (i + 1));
                if (trip != null) {
                    boolean hopped = false;
                    // A view of a trip is drawn where the trip put the player, not streamed (#244), unless
                    // it said bringPlayer: false and so is not part of the trip.
                    Boolean explicit = null;
                    if (i > 0) {
                        JsonElement said = args.remove("bringPlayer");
                        args.remove("bringWaitSeconds");
                        explicit = said == null || !said.isJsonPrimitive() ? null : said.getAsBoolean();
                    }
                    if (explicit == null || explicit) {
                        args.addProperty("remoteCamera", false);
                    }
                    if (i > 0) {
                        final double[] camera = xyz(args.get("from"));
                        boolean held = camera != null && context.<Boolean>onGameThread(() -> {
                            Minecraft mc = Minecraft.getMinecraft();
                            net.minecraft.world.chunk.Chunk chunk = mc.world == null ? null
                                : mc.world.getChunkProvider().getLoadedChunk(
                                    MathHelper.floor(camera[0]) >> 4, MathHelper.floor(camera[2]) >> 4);
                            return chunk != null && !chunk.isEmpty();
                        });
                        if (ViewHops.needsHop(explicit, camera, standing, reach, held)) {
                            try {
                                com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.hop(context, trip, camera);
                                standing = camera;
                                hopped = true;
                            }
                            catch (IllegalStateException e) {
                                // Where they are now is unknown: the next view moves them again, and
                                // the return at the end goes home from wherever this left them.
                                standing = new double[] {Double.NaN, Double.NaN, Double.NaN};
                                JsonObject miss = new JsonObject();
                                miss.addProperty("view", i + 1);
                                miss.addProperty("error", "moving the player to this camera failed: "
                                    + e.getMessage());
                                failed.add(miss);
                                continue;
                            }
                        }
                    }
                    JsonObject at = new JsonObject();
                    at.addProperty("view", i + 1);
                    at.add("at", rounded(standing));
                    // The first view's camera is a move too (#235): the one bring made, out from home.
                    if (hopped || i == 0) {
                        at.addProperty("hopped", true);
                    }
                    stoodAt.add(at);
                }
                ToolResult shot = single.call(context.forPart(args, i, shots.size(), "view " + (i + 1)));
                JsonObject structured = shot.getStructuredContent();
                String path = shot.isError() || structured == null ? null : Json.getString(structured, "path", "");
                BufferedImage frame = path == null ? null : ImageIO.read(new File(path));
                if (frame == null) {
                    // The frames that did render still make a sheet; the ones that did not are named.
                    JsonObject miss = new JsonObject();
                    miss.addProperty("view", i + 1);
                    miss.addProperty("error", path == null ? String.valueOf(shot.getText())
                        : "the frame at " + path + " could not be read back");
                    // A remote camera's counts for the lost view: a camera chunk the server had nothing to
                    // send for (cameraChunkNotSent) is said here, by the view it cost.
                    JsonObject lostView = structured == null ? null : Json.getObject(structured, "view");
                    JsonObject lostRemote = lostView == null ? null : Json.getObject(lostView, "remoteCamera");
                    if (lostRemote != null) {
                        miss.add("remoteCamera", lostRemote);
                    }
                    failed.add(miss);
                    continue;
                }
                paths.add(path);
                frames.add(frame);
                frameViews.add(String.valueOf(i + 1));
                // A frame that is real but shows nothing: kept on the sheet, and named (#245). A view of
                // sky only, and the one-dark-colour frame, used to go on the sheet with nothing said.
                JsonObject shotView = Json.getObject(structured, "view");
                if (shotView != null && shotView.has("sectionsDrawn")) {
                    drawnByView[i] = Json.getInt(shotView, "sectionsDrawn", 0);
                }
                String blank = Json.getBoolean(shotView, "blank", false) ? "no terrain drawn"
                    : structured.has("warning") ? "one dark colour" : null;
                if (blank != null) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("view", i + 1);
                    entry.addProperty("why", blank);
                    JsonObject section = shotView == null ? null : Json.getObject(shotView, "cameraSection");
                    if (section != null) {
                        // Whether the camera's own section was here, had a mesh and was in view (#275).
                        entry.add("cameraSection", section);
                    }
                    blankViews.add(entry);
                }
            }
        }
        finally {
            if (trip != null) {
                // Once, at the end, to the home the trip took before its first move (#235).
                try {
                    com.micatechnologies.minecraft.mcmcp.client.PlayerShuttle.back(context, trip,
                        Double.isNaN(standing[0]) ? ownFrom : standing);
                }
                catch (IllegalStateException e) {
                    // Said loudly below, with the frames that were taken: they are real.
                    returnFailure = e.getMessage();
                }
                finally {
                    remoteSummary = RemoteCamera.exit(context, sheetScope);
                }
            }
            else {
                remoteSummary = RemoteCamera.exit(context, sheetScope);
            }
        }
        JsonObject json = new JsonObject();
        if (failed.size() > 0) {
            json.add("failed", failed);
        }
        if (remoteSummary != null) {
            json.add("remoteCamera", remoteSummary);
        }
        if (trip != null) {
            json.add("playerStoodAt", stoodAt);
            trip.report(json);
        }
        if (frames.isEmpty()) {
            // Never a reply shaped like success with no sheet in it.
            return ToolResult.error("No view was captured, so no sheet was made: " + failed + "."
                + (returnFailure != null ? " " + returnFailure : "")).withStructured(json);
        }

        int maxDimension = context.getBoundedInt("max_dimension", ScreenshotImages.DEFAULT_MAX_DIMENSION,
            ScreenshotImages.MIN_MAX_DIMENSION, ScreenshotImages.PROVIDER_CEILING);
        File folder = new File(paths.get(0).getAsString()).getParentFile();
        List<List<Integer>> pages = ContactSheets.pages(frames.size());
        JsonArray sheets = new JsonArray();
        List<byte[]> pngs = new java.util.ArrayList<>();
        int tokens = 0;
        for (int p = 0; p < pages.size(); p++) {
            List<BufferedImage> pageFrames = new java.util.ArrayList<>();
            List<String> labels = new java.util.ArrayList<>();
            JsonArray pageViews = new JsonArray();
            for (int index : pages.get(p)) {
                pageFrames.add(frames.get(index));
                labels.add(frameViews.get(index));
                pageViews.add(Integer.parseInt(frameViews.get(index)));
            }
            BufferedImage sheet = ScreenshotImages.contactSheet(pageFrames, maxDimension, labels);
            File sheetFile = new File(folder, ContactSheets.fileName(base, p, pages.size()));
            byte[] png = ScreenshotImages.toPng(sheet);
            Files.write(sheetFile.toPath(), png);
            pngs.add(png);
            int cost = ScreenshotImages.approximateTokens(sheet.getWidth(), sheet.getHeight());
            tokens += cost;
            JsonObject entry = new JsonObject();
            entry.addProperty("path", sheetFile.getAbsolutePath());
            entry.addProperty("frames", pageFrames.size());
            entry.add("views", pageViews);
            entry.addProperty("columns", ScreenshotImages.sheetColumns(pageFrames.size()));
            entry.addProperty("width", sheet.getWidth());
            entry.addProperty("height", sheet.getHeight());
            sheets.add(entry);
            if (p == 0) {
                // The first sheet's shape at the top, as a one-sheet result always had it.
                json.addProperty("sheet", sheetFile.getAbsolutePath());
                json.addProperty("columns", ScreenshotImages.sheetColumns(pageFrames.size()));
                json.addProperty("width", sheet.getWidth());
                json.addProperty("height", sheet.getHeight());
            }
        }
        json.add("sheets", sheets);
        json.addProperty("views", frames.size());
        json.addProperty("approximateTokens", tokens);
        json.add("frames", paths);
        json.addProperty("layout", "each frame is labelled with its view's number, 1 being this call's own view; up to "
            + ContactSheets.PER_SHEET + " frames a sheet, in order");
        List<String> warnings = new java.util.ArrayList<>();
        if (failed.size() > 0) {
            warnings.add(failed.size() + " of " + shots.size() + " views failed and are not on the sheet; see failed.");
        }
        // Only when some view could say: a game where the count cannot be read gets no list of nulls.
        if (Arrays.stream(drawnByView).anyMatch(java.util.Objects::nonNull)) {
            JsonArray drawn = new JsonArray();
            for (Integer count : drawnByView) {
                if (count == null) {
                    drawn.add(com.google.gson.JsonNull.INSTANCE);
                }
                else {
                    drawn.add(count);
                }
            }
            json.add("sectionsDrawn", drawn);
        }
        if (blankViews.size() > 0) {
            json.add("blankViews", blankViews);
            warnings.add(blankViews.size() + " of " + shots.size() + " views are on the sheet but show nothing (sky "
                + "only, or one dark colour); see blankViews.");
        }
        if (!warnings.isEmpty()) {
            json.addProperty("warning", String.join(" ", warnings));
        }
        if (returnFailure != null) {
            // The frames are real, so they are listed; the player is not home, which is the news.
            return ToolResult.error(returnFailure + " The views were captured: " + sheets.size() + " sheet(s), first at "
                + json.get("sheet").getAsString() + ".").withStructured(json);
        }
        ToolResult result = ToolResult.structured(json);
        if (context.getBoolean("inline", false)) {
            for (byte[] png : pngs) {
                result.withContent(McpContent.image(png, "image/png"));
            }
        }
        return result;
    }

    /**
     * Several frames of a short animation (#114): a door's swing lasts 8-16 ticks, and a second
     * call to client_screenshot arrives after it has ended. Each shot is this tool's own single
     * capture, at a fixed time from the first, so a slow capture delays the next one rather than
     * shifting the rest; every shot says when it was actually taken.
     */
    private static ToolResult burst(ToolContext context) throws Exception {
        JsonObject spec = Json.getObject(context.getArguments(), "burst");
        if (spec == null) {
            return ToolResult.error("'burst' is {count, interval_ticks}.");
        }
        if (context.getBoolean("inline", false)) {
            return ToolResult.error("A burst saves its frames as files; it cannot be inline. Read the "
                + "frames you need from their paths. Nothing was captured.");
        }
        int count = Math.max(2, Math.min(MAX_BURST, Json.getInt(spec, "count", 4)));
        int interval = Math.max(1, Math.min(40, Json.getInt(spec, "interval_ticks", 2)));
        String base = context.getString("name", null);
        if (base == null || base.isEmpty()) {
            base = "burst-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
        }
        base = base.endsWith(".png") ? base.substring(0, base.length() - 4) : base;
        McpTool single = McpRegistry.tool("client_screenshot", context.getSide());
        JsonArray shots = new JsonArray();
        long first = 0L;
        // A remote camera's chunks are streamed once for the whole burst, and dropped at its end (#244).
        RemoteCamera.Scope burstScope = RemoteCamera.enter();
        JsonObject remoteSummary;
        try {
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                long due = first + (long) i * interval * 50L;
                while (System.currentTimeMillis() < due) {
                    context.getCancellation().throwIfCancelled();
                    Thread.sleep(Math.max(1L, Math.min(10L, due - System.currentTimeMillis())));
                }
            }
            JsonObject args = new JsonObject();
            for (java.util.Map.Entry<String, JsonElement> entry : context.getArguments().entrySet()) {
                if (!"burst".equals(entry.getKey()) && !"name".equals(entry.getKey())) {
                    args.add(entry.getKey(), entry.getValue());
                }
            }
            args.addProperty("name", base + "_" + (i + 1));
            long taken = System.currentTimeMillis();
            if (i == 0) {
                first = taken;
            }
            ToolResult shot = single.call(context.forPart(args, i, count, "frame " + (i + 1)));
            JsonObject entry = new JsonObject();
            entry.addProperty("atMs", taken - first);
            JsonObject structured = shot.getStructuredContent();
            if (shot.isError() || structured == null) {
                entry.addProperty("error", shot.getText());
            }
            else {
                entry.addProperty("path", Json.getString(structured, "path", ""));
            }
            shots.add(entry);
        }
        }
        finally {
            remoteSummary = RemoteCamera.exit(context, burstScope);
        }
        JsonObject json = new JsonObject();
        json.addProperty("count", count);
        json.addProperty("intervalTicks", interval);
        json.add("shots", shots);
        if (remoteSummary != null) {
            json.add("remoteCamera", remoteSummary);
        }
        return ToolResult.structured(json);
    }

    /** {@code [x, y, z]} from {@code arguments.name}, or null if absent or not three numbers. */
    @Nullable
    private static double[] vector(JsonObject arguments, String name) {
        return numbers(arguments, name, 3);
    }

    /** {@code count} numbers from {@code arguments.name}, or null if absent or not that many numbers. */
    @Nullable
    private static double[] numbers(JsonObject arguments, String name, int count) {
        JsonElement element = arguments.get(name);
        if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() != count) {
            return null;
        }
        double[] values = new double[count];
        for (int i = 0; i < count; i++) {
            JsonElement value = element.getAsJsonArray().get(i);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                return null;
            }
            values[i] = value.getAsDouble();
        }
        return values;
    }

    /** The view distance a remote server is assumed to have: vanilla's default, since none is sent. */
    private static final int ASSUMED_SERVER_VIEW_DISTANCE = 10;

    /**
     * Has the server send this client again the chunks a detached view looks at, where it has stopped
     * sending changes for them (#187): see {@code server_refresh_chunks}. Not in singleplayer, where the
     * server's view distance is the client's own. Never fails the capture: with no companion, an older
     * server or no access, the view is taken as before and {@link #noteFreshness} says it may be stale.
     *
     * @return the server's answer ({@code resent}, {@code live}, {@code unloaded}, {@code viewDistance}),
     *         or null when it could not be asked
     */
    /** Until when {@link #refreshView} does not ask: the server said it has no such tool for this player. */
    private static volatile long refreshUnavailableUntil;

    @Nullable
    private static JsonObject refreshView(ToolContext context, double[] from, @Nullable double[] lookAt) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.getIntegratedServer() != null || mc.getSession() == null
            || System.currentTimeMillis() < refreshUnavailableUntil) {
            return null;
        }
        int[] box = com.micatechnologies.minecraft.mcmcp.chunkload.ViewRefresh.box(from, lookAt);
        JsonObject args = new JsonObject();
        args.addProperty("player", mc.getSession().getUsername());
        args.addProperty("x", box[0]);
        args.addProperty("z", box[1]);
        args.addProperty("toX", box[2]);
        args.addProperty("toZ", box[3]);
        args.addProperty("load", true);
        try {
            JsonObject result = com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.callServerTool(
                "server_refresh_chunks", args, 60_000L, context.getCaller().stamp());
            if (Json.getBoolean(result, "isError", false)) {
                String why = com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.textOf(result);
                if (why.contains("not available through the MCMCP companion") || why.contains("Unknown tool")
                    || why.contains("does not include")) {
                    // A server without the tool, or a player without 'read' there: neither changes from
                    // one screenshot to the next, so it is not asked again for a while.
                    refreshUnavailableUntil = System.currentTimeMillis() + 300_000L;
                    return null;
                }
                // Otherwise, most likely no 'load' access, or the server too busy to load: the chunks it
                // already has loaded can still be sent.
                args.remove("load");
                result = com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.callServerTool(
                    "server_refresh_chunks", args, 30_000L, context.getCaller().stamp());
            }
            JsonObject structured = Json.getObject(result, "structuredContent");
            if (Json.getBoolean(result, "isError", false) || structured == null || !structured.has("resent")) {
                return null;
            }
            if (Json.getInt(structured, "resent", 0) > 0) {
                // The chunks are handled on the client thread a frame or two after they arrive.
                ClientFrameClock.await(3, 2, 3000L);
            }
            return structured;
        }
        catch (RuntimeException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            else if (String.valueOf(e.getMessage()).contains("No tool named")) {
                // A server whose MCMCP predates the tool answers at the protocol level.
                refreshUnavailableUntil = System.currentTimeMillis() + 300_000L;
            }
            return null;
        }
    }

    /**
     * Says in {@code view} how current a 'from' view's chunks are: what the server resent, or, when it
     * could not be asked or could not send them all, that the view may be stale. Client thread.
     */
    private static void noteFreshness(JsonObject view, double[] from, @Nullable double[] lookAt,
                                      @Nullable JsonObject refreshed) {
        int viewDistance = refreshed == null ? -1 : Json.getInt(refreshed, "viewDistance", -1);
        if (refreshed != null) {
            JsonObject json = new JsonObject();
            json.addProperty("resent", Json.getInt(refreshed, "resent", 0));
            int unloaded = Json.getInt(refreshed, "unloaded", 0);
            if (unloaded > 0) {
                json.addProperty("notSent", unloaded);
            }
            view.add("refreshed", json);
            if (unloaded == 0) {
                return;
            }
        }
        addStaleHint(view, from, lookAt, viewDistance);
    }

    /**
     * Says when a 'from' view may show a stale world (#178). A client can hold a chunk the server no
     * longer sends it changes for, beyond the server's view distance from the player, and a view there
     * drew a building as it was before a write minutes earlier, with nothing to say so. Client thread.
     */
    private static void addStaleHint(JsonObject view, double[] from, @Nullable double[] lookAt,
                                     int serverViewDistance) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player == null) {
            return;
        }
        int playerX = MathHelper.floor(mc.player.posX) >> 4;
        int playerZ = MathHelper.floor(mc.player.posZ) >> 4;
        int far = Math.max(Math.abs((MathHelper.floor(from[0]) >> 4) - playerX),
            Math.abs((MathHelper.floor(from[2]) >> 4) - playerZ));
        if (lookAt != null) {
            far = Math.max(far, Math.max(Math.abs((MathHelper.floor(lookAt[0]) >> 4) - playerX),
                Math.abs((MathHelper.floor(lookAt[2]) >> 4) - playerZ)));
        }
        net.minecraft.server.integrated.IntegratedServer local = mc.getIntegratedServer();
        boolean known = serverViewDistance > 0 || local != null && local.getPlayerList() != null;
        int viewDistance = serverViewDistance > 0 ? serverViewDistance
            : known ? local.getPlayerList().getViewDistance() : ASSUMED_SERVER_VIEW_DISTANCE;
        // One chunk short of it: the server re-centres on a player only once they have moved eight
        // blocks, so its edge can sit a chunk nearer than the player's own position says.
        if (far > viewDistance - 1) {
            view.addProperty("stale", "possible");
            view.addProperty("staleReason", "The view is " + far + " chunks from the player, at or past the "
                + "server's view distance of " + viewDistance + (known ? "" : " (assumed: a server does not send it)")
                + ", so the server may have stopped sending this client changes there, and they could not be "
                + "resent (no companion access, an older server, or chunks it has not loaded). Pass bringPlayer "
                + "for a current picture.");
        }
    }

    /**
     * Applies the camera and lighting override for one capture. Client thread only.
     *
     * @return a description of the view, or {@code error} when it cannot be drawn from there
     */
    private static JsonObject applyView(@Nullable double[] from, @Nullable double[] lookAt,
        double yawArgument, double pitchArgument, float fov, boolean fullbright, boolean hideHud) {
        Minecraft mc = ClientStateTools.requireInWorld();
        JsonObject json = new JsonObject();
        float yaw = mc.player.rotationYaw;
        float pitch = mc.player.rotationPitch;
        if (from != null) {
            BlockPos eye = new BlockPos(from[0], from[1], from[2]);
            if (!GameJson.isLoaded(mc.world, eye)) {
                json.addProperty("error", "The camera position " + eye.getX() + ", " + eye.getY()
                    + ", " + eye.getZ() + " is in a chunk this client does not hold. A detached "
                    + "camera can only draw what the client has loaded, within "
                    + mc.gameSettings.renderDistanceChunks * 16 + " blocks of the player.");
                return json;
            }
            if (lookAt != null) {
                double dx = lookAt[0] - from[0];
                double dy = lookAt[1] - from[1];
                double dz = lookAt[2] - from[2];
                yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0D);
                pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
            }
            else {
                if (!Double.isNaN(yawArgument)) {
                    yaw = (float) yawArgument;
                }
                if (!Double.isNaN(pitchArgument)) {
                    pitch = (float) pitchArgument;
                }
            }
            JsonArray position = new JsonArray();
            position.add(from[0]);
            position.add(from[1]);
            position.add(from[2]);
            json.add("from", position);
            json.addProperty("yaw", Math.round(MathHelper.wrapDegrees(yaw) * 100.0F) / 100.0D);
            json.addProperty("pitch", Math.round(pitch * 100.0F) / 100.0D);
        }
        ClientCamera.apply(from, yaw, pitch, fov, fullbright, hideHud);
        if (!Float.isNaN(fov)) {
            json.addProperty("fov", fov);
        }
        if (fullbright) {
            json.addProperty("fullbright", true);
        }
        return json;
    }

    /**
     * Waits for the chunk meshes around a new viewpoint to be built, up to {@code settleMillis}.
     *
     * <p>Moving the render view re-centres the renderer's chunk grid, and the chunks it has not
     * drawn from there are built over the following frames. Captured at once, a view from a new
     * point shows holes where buildings are. Records in {@code view} whether it settled.
     */
    private static void settleChunkMeshes(ToolContext context, int settleMillis, JsonObject view,
                                          final double[] camera) throws Exception {
        settleChunkMeshes(context, settleMillis, view, camera, false, java.util.Collections.<Long>emptySet());
    }

    /**
     * @param remote whether the view's chunks were streamed for a remote camera (#244): the F3+A fallback
     *               judges round the player, who is far from such a camera, so it is not used for one
     * @param notComing chunks a remote camera asked the server for and was not sent: not waited for
     *                  ({@link CameraChunks#awaited})
     */
    private static void settleChunkMeshes(ToolContext context, int settleMillis, JsonObject view,
                                          final double[] camera, boolean remote, java.util.Set<Long> notComing)
        throws Exception {
        final List<Long> awaited = CameraChunks.awaited(MathHelper.floor(camera[0]) >> 4,
            MathHelper.floor(camera[2]) >> 4, CAMERA_CHUNK_RADIUS, notComing);
        final int neverSent = (CAMERA_CHUNK_RADIUS * 2 + 1) * (CAMERA_CHUNK_RADIUS * 2 + 1) - awaited.size();
        long deadline = System.currentTimeMillis() + settleMillis;
        boolean settled = false;
        boolean rebuilt = false;
        int missing = 0;
        // Every view, not only a remote one: the grid's move to this camera, or back from an earlier
        // view's far one, leaves sections with no mesh and nothing queued, and an empty queue over them
        // read as settled. A contact sheet's view at home after a remote view drew a strip of terrain in
        // a void that way. See MeshSettle.
        final com.micatechnologies.minecraft.mcmcp.client.MeshSettle settle =
            new com.micatechnologies.minecraft.mcmcp.client.MeshSettle(System.currentTimeMillis());
        while (true) {
            // An empty build queue is not a built view. Right after bringPlayer moves the player a
            // hundred blocks, the chunks round the camera have not arrived from the server, so nothing
            // is queued yet, and that read as settled over an empty world: an all-black frame reported
            // as meshesSettled (#115). The chunks must be here first, and the queue then empty on two
            // polls with frames between, since a chunk that has just arrived is queued on the next frame.
            long[] state = context.onGameThread(new Callable<long[]>() {
                @Override
                public long[] call() {
                    Minecraft mc = Minecraft.getMinecraft();
                    int absent = 0;
                    for (long key : awaited) {
                        net.minecraft.world.chunk.Chunk chunk =
                            mc.world.getChunkProvider().getLoadedChunk(ChunkKeys.x(key), ChunkKeys.z(key));
                        if (chunk == null || chunk.isEmpty()) {
                            absent++;
                        }
                    }
                    long grid = ChunkRenderHealth.gridOrigin(mc);
                    // Not waiting for every chunk: one the server has never generated would hold it off
                    // for good, and only sections whose chunk is here are queued anyway.
                    int queued = Integer.MIN_VALUE;
                    if (settle.remeshDue(grid)) {
                        // -1: the grid has not followed the camera yet; asked again on the next poll.
                        queued = ChunkRenderHealth.remeshStranded(mc, camera[0], camera[2]);
                    }
                    // An empty queue says nothing of the sections being compiled now (#275).
                    return new long[] {absent, mc.renderGlobal.hasNoChunkUpdates() ? 1 : 0, grid, queued,
                        ChunkRenderHealth.unfinishedSections(mc)};
                }
            });
            missing = (int) state[0];
            int queued = (int) state[3];
            if (queued > 0) {
                com.micatechnologies.minecraft.mcmcp.Mcmcp.LOGGER.info("MCMCP screenshot settle queued " + queued + " render sections the grid's move "
                    + "left unbuilt, for a view from " + MathHelper.floor(camera[0]) + ", " + MathHelper.floor(camera[2]));
            }
            settled = settle.poll(state[2], queued, missing, state[1] == 1, (int) state[4],
                System.currentTimeMillis());
            if (!settled && settle.requeueDue(System.currentTimeMillis())) {
                // Nothing queued and nothing landing: a build that was dropped, which nobody repeats.
                settle.rebuilding(context.onGameThread(() ->
                    ChunkRenderHealth.remeshStranded(Minecraft.getMinecraft(), camera[0], camera[2])));
            }
            if (settle.queuedInAll() > 0) {
                view.addProperty("remeshedSections", settle.queuedInAll());
            }
            if (!settled && missing == 0 && !rebuilt && System.currentTimeMillis() >= deadline - settleMillis / 2) {
                // The chunks are here and half the wait has gone: if sections round the player were never
                // built, the renderer will not build them on its own, and the frame would be void (#207).
                rebuilt = context.onGameThread(() -> {
                    Minecraft mc = Minecraft.getMinecraft();
                    // The cheap cure first (#242): the sections the grid's move to the camera left unbuilt.
                    int remeshed = ChunkRenderHealth.remeshStranded(mc, camera[0], camera[2]);
                    if (remeshed > 0) {
                        settle.rebuilding(remeshed);
                        view.addProperty("remeshedSections", settle.queuedInAll());
                        return true;
                    }
                    // The check looks round the player, which a remote camera is far from: an F3+A
                    // there would rebuild the player's whole view for nothing.
                    if (!remote && ChunkRenderHealth.check(mc, ChunkRenderHealth.Report.DEFAULT_RADIUS).needsRebuild()) {
                        ChunkRenderHealth.rebuild(mc);
                        return true;
                    }
                    return false;
                });
                if (rebuilt) {
                    view.addProperty("rebuiltMeshes", true);
                    deadline = Math.max(deadline, System.currentTimeMillis() + Math.max(3000L, settleMillis / 2));
                    settle.rebuilding(0);
                }
            }
            if (settled || System.currentTimeMillis() >= deadline) {
                break;
            }
            ClientFrameClock.await(2, 0, 500L);
        }
        // One more frame after the last mesh lands, so it is in the frame that is read.
        ClientFrameClock.await(2, 0, 2000L);
        view.addProperty("meshesSettled", settled && settle.unfinished() == 0);
        if (settle.unfinished() > 0) {
            view.addProperty("sectionsUnfinished", settle.unfinished());
        }
        else {
            // A view can settle twice (its tile entities, a retake): the last one is what the frame shows.
            view.remove("sectionsUnfinished");
        }
        if (missing > 0) {
            int side = CAMERA_CHUNK_RADIUS * 2 + 1;
            view.addProperty("chunksMissingAtCamera", missing + " of " + side * side);
        }
        if (neverSent > 0) {
            // Said, so a frame with a gap at the edge of the generated world is not a mystery.
            view.addProperty("chunksNotSentAtCamera", neverSent);
        }
    }

    /**
     * A 'from' view about to come out as sky and nothing else is drawn once more with every section in
     * front of the camera shown, not only those the renderer's search reaches from it (#275). A
     * camera that does look at open sky costs one short settle more. Records {@code cullingOff}.
     */
    private static void retakeIfNothingDrawn(ToolContext context, int settleMillis, JsonObject view,
                                             final double[] camera, boolean remote, java.util.Set<Long> notComing)
        throws Exception {
        boolean nothing = context.onGameThread(() -> {
            if (ChunkRenderHealth.sectionsDrawn(Minecraft.getMinecraft()) != 0) {
                return false;
            }
            ClientCamera.showHiddenSections();
            return true;
        });
        if (nothing) {
            view.addProperty("cullingOff", true);
            // The search finds the sections it had not reached on the next frame, and only then queues them.
            ClientFrameClock.await(2, 0, 1000L);
            settleChunkMeshes(context, Math.min(settleMillis, DEFAULT_SETTLE_MILLIS), view, camera, remote, notComing);
        }
    }

    /**
     * For a view drawn from the player, with no 'from', in a screenshot call where an earlier view drew
     * remotely: the grid went to that far camera and came home with every section here unbuilt, so the
     * sections are queued and let build as a 'from' view's are (#244). Nothing otherwise.
     */
    private static void settleAtPlayerIfGridMoved(ToolContext context, JsonObject view) throws Exception {
        if (!RemoteCamera.gridMayHaveMoved()) {
            return;
        }
        double[] at = context.onGameThread(() -> {
            Minecraft mc = Minecraft.getMinecraft();
            return mc.player == null || mc.world == null ? null
                : new double[] {mc.player.posX, mc.player.posY, mc.player.posZ};
        });
        if (at != null) {
            settleChunkMeshes(context, DEFAULT_SETTLE_MILLIS, view, at);
        }
    }

    /** How long a view waits for its meshes when the call does not say ('settle_ms'). */
    private static final int DEFAULT_SETTLE_MILLIS = 5000;

    /** Chunks each side of the camera's that must be loaded before its view counts as built. */
    private static final int CAMERA_CHUNK_RADIUS = 2;

    /**
     * Makes sure the tile entities in view will be drawn, and says how many are (#96).
     *
     * <p>A settled mesh can still be missing its tile entities: see {@link TileEntityCoverage}. Those
     * missing have their render chunks rebuilt and the meshes are let settle once more.
     */
    private static void settleTileEntities(ToolContext context, int settleMillis, JsonObject view,
                                           double[] camera, java.util.Set<Long> notComing)
        throws Exception {
        TileEntityCoverage.Result first = context.onGameThread(() -> TileEntityCoverage.check(Minecraft.getMinecraft()));
        if (!first.checked) {
            return;
        }
        TileEntityCoverage.Result last = first;
        if (!first.missing.isEmpty()) {
            context.onGameThread(() -> {
                TileEntityCoverage.rebuild(Minecraft.getMinecraft(), first.missing);
                return null;
            });
            settleChunkMeshes(context, Math.max(1000, settleMillis), view, camera, false, notComing);
            last = context.onGameThread(() -> TileEntityCoverage.check(Minecraft.getMinecraft()));
        }
        JsonObject json = last.toJson();
        if (!first.missing.isEmpty()) {
            json.addProperty("rebuilt", first.missing.size());
        }
        view.add("tileEntities", json);
    }

    /** Forge canonicalises the file it hands the event, so compare like with like. */
    private static File canonical(File file) {
        try {
            return file.getCanonicalFile();
        } catch (java.io.IOException e) {
            return file.getAbsoluteFile();
        }
    }

    // ------------------------------------------------------------------
    // Screen statistics
    // ------------------------------------------------------------------

    /** Longest a screen sample may run: well inside the orchestrator's two-minute call timeout. */
    private static final long SCREEN_STATS_MAX_MILLIS = 60_000L;

    private static void registerScreenStats() {
        ScreenSampler.register();
        McpRegistry.registerTool(McpTool.named("client_screen_stats")
            .title("Sample screen brightness")
            .description("Read the rendered frame many times in a row — every frame, or on an "
                + "interval — and return each read's mean brightness (luminance, 0-255) and, "
                + "optionally, mean red, green and blue, without saving or sending any image. Use it "
                + "to catch a short visual effect a screenshot would miss: a strobe, a flicker, a "
                + "light that should blink. Crop to the part of the screen the effect is in, or it "
                + "is diluted by everything else in view.\n\n"
                + "The summary answers 'did it flicker': 'maxStep' is the largest change between two "
                + "consecutive reads (with its ms), 'steps' counts consecutive changes over threshold "
                + "and 'firstSteps' lists the first few. 'changed' and 'maxDeltaFromFirst' compare "
                + "with the first read instead, which a moving camera drifts away from. The reads "
                + "themselves come only with output 'samples', as arrays. The crop is in window "
                + "pixels from the top-left, as in a screenshot. Blocks for count x interval, at most "
                + "60 seconds.")
            .schema(JsonSchema.object()
                .integer("count", "How many reads. Default 20.", 1, 600)
                .integer("interval_ms", "Time between reads. 0 (default) reads every rendered frame.",
                    0, 5000)
                .integer("x", "Crop: left edge in window pixels. Default 0.", 0, 16384)
                .integer("y", "Crop: top edge in window pixels. Default 0.", 0, 16384)
                .integer("width", "Crop width in pixels. Default: to the right edge.", 1, 16384)
                .integer("height", "Crop height in pixels. Default: to the bottom edge.", 1, 16384)
                .number("threshold", "Luminance difference that counts as a change, between "
                    + "consecutive reads ('steps') and from the first ('changed'). Default 8.", 0.0D, 255.0D)
                .enumeration("output", "'summary' (default): the figures only. 'samples': also every "
                    + "read, as arrays 'ms' and 'lum'.", "summary", "samples")
                .bool("per_channel", "With output 'samples', also mean red, green and blue per read. "
                    + "Default false.")
                .build())
            .clientOnly()
            .readOnly()
            .closedWorld()
            .offGameThread()
            .handler(context -> {
                if (!McmcpConfig.isAllowScreenshots()) {
                    return ToolResult.error("Reading the screen is disabled by "
                        + "permissions.allowScreenshots in the MCMCP config.");
                }
                int count = context.getBoundedInt("count", 20, 1, 600);
                int intervalMillis = context.getBoundedInt("interval_ms", 0, 0, 5000);
                if ((long) count * intervalMillis > SCREEN_STATS_MAX_MILLIS) {
                    return ToolResult.error("count x interval_ms is " + (long) count * intervalMillis
                        + " ms, over the " + SCREEN_STATS_MAX_MILLIS + " ms one call may take. Lower "
                        + "one of them.");
                }
                double threshold = Math.max(0.0D, Math.min(255.0D, context.getDouble("threshold", 8.0D)));
                boolean perChannel = context.getBoolean("per_channel", false);

                java.util.concurrent.CompletableFuture<ScreenSampler.Result> future = ScreenSampler.start(
                    context.getBoundedInt("x", 0, 0, 16384), context.getBoundedInt("y", 0, 0, 16384),
                    context.getBoundedInt("width", 0, 0, 16384), context.getBoundedInt("height", 0, 0, 16384),
                    count, intervalMillis * 1_000_000L);
                if (future == null) {
                    return ToolResult.error("Another client_screen_stats call is already sampling; wait "
                        + "for it.");
                }

                ScreenSampler.Result sampled;
                long deadline = System.currentTimeMillis() + SCREEN_STATS_MAX_MILLIS + 5_000L;
                try {
                    while (true) {
                        context.getCancellation().throwIfCancelled();
                        try {
                            sampled = future.get(100L, java.util.concurrent.TimeUnit.MILLISECONDS);
                            break;
                        } catch (java.util.concurrent.TimeoutException notYet) {
                            if (System.currentTimeMillis() > deadline) {
                                return ToolResult.error("The screen was not sampled " + count + " times in "
                                    + "time. The game may not be rendering: minimised, paused or loading.");
                            }
                        }
                    }
                } catch (java.util.concurrent.ExecutionException e) {
                    return ToolResult.error("Reading the screen failed: " + e.getCause());
                } finally {
                    ScreenSampler.cancel();
                }

                List<ScreenSampler.Sample> samples = sampled.samples;
                int n = samples.size();
                long firstNanos = samples.get(0).nanos;
                long[] ms = new long[n];
                double[] lum = new double[n];
                double[][] rgb = perChannel ? new double[3][n] : null;
                for (int i = 0; i < n; i++) {
                    ScreenSampler.Sample sample = samples.get(i);
                    ms[i] = Math.round((sample.nanos - firstNanos) / 1.0e6D);
                    lum[i] = sample.luminance;
                    if (rgb != null) {
                        rgb[0][i] = sample.red;
                        rgb[1][i] = sample.green;
                        rgb[2][i] = sample.blue;
                    }
                }

                JsonObject region = new JsonObject();
                region.addProperty("x", sampled.x);
                region.addProperty("y", sampled.y);
                region.addProperty("width", sampled.width);
                region.addProperty("height", sampled.height);

                JsonObject json = new JsonObject();
                json.add("region", region);
                JsonObject summary = com.micatechnologies.minecraft.mcmcp.perf.ScreenSeries.summarise(ms, lum, rgb,
                    threshold, "samples".equals(context.getString("output", "summary")));
                for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : summary.entrySet()) {
                    json.add(entry.getKey(), entry.getValue());
                }
                return ToolResult.structured(json);
            })
            .build());
    }

    /**
     * Validates and normalises a screenshot file name.
     *
     * @return the name to use, or null if the caller supplied something with path syntax in it
     */
    static String buildScreenshotName(String requested) {
        if (requested == null || requested.trim().isEmpty()) {
            // Sortable, unique, and distinguishable from the player's own F2 screenshots.
            return "mcmcp-" + System.currentTimeMillis() + ".png";
        }
        String name = requested.trim();
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        return name.toLowerCase(java.util.Locale.ROOT).endsWith(".png") ? name : name + ".png";
    }

    // ------------------------------------------------------------------
    // GUI state
    // ------------------------------------------------------------------

    /**
     * What is on screen.
     *
     * <p>The tool that makes menu automation possible. Without it a model driving input is blind
     * between "I pressed E" and "did an inventory open" — and, worse, cannot tell an open GUI (where
     * movement keys do nothing) from a game that has simply stopped responding.
     */
    private static void registerGuiState() {
        McpRegistry.registerTool(McpTool.named("client_gui_state")
            .title("GUI state")
            .description("Report what is currently on screen: whether a GUI is open and which one, "
                + "whether the game has input focus, and whether a world is loaded. Call this when an "
                + "input tool appears to have had no effect — an open GUI swallows movement keys.\n\n"
                + "'startupQuery' appears when Forge is asking something before a world can load, "
                + "such as whether to continue with different mods; it has the question and how to "
                + "answer it.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = Minecraft.getMinecraft();
                        GuiScreen screen = mc.currentScreen;

                        JsonObject json = new JsonObject();
                        json.addProperty("guiOpen", screen != null);
                        json.addProperty("screenClass", screen == null ? null
                            : screen.getClass().getName());
                        // The simple name is what a model can actually pattern-match on:
                        // GuiInventory, GuiChat, GuiMainMenu, GuiContainerCreative.
                        json.addProperty("screenName", screen == null ? "none"
                            : screen.getClass().getSimpleName());
                        json.addProperty("inGameFocus", mc.inGameHasFocus);
                        // Whether a person is using this window, which inGameFocus does not say.
                        json.addProperty("windowFocused", WindowFocus.isFocused());
                        json.addProperty("worldLoaded", mc.world != null);
                        json.addProperty("playerPresent", mc.player != null);
                        json.addProperty("paused", mc.isGamePaused());
                        json.addProperty("displayWidth", mc.displayWidth);
                        json.addProperty("displayHeight", mc.displayHeight);
                        json.addProperty("pendingSyntheticKeys", ClientInputScheduler.pendingCount());
                        // The slot the cursor is over and its tooltip, as the last frame drew it (#176).
                        JsonObject hovered = ClientTooltipTools.hoveredSlot(screen, false);
                        if (hovered != null) {
                            json.add("hoveredSlot", hovered);
                        }
                        JsonObject query = ClientStartupQuery.describe(mc);
                        if (query != null) {
                            json.add("startupQuery", query);
                        }
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Chat history
    // ------------------------------------------------------------------

    private static void registerReadChat() {
        McpRegistry.registerTool(McpTool.named("client_read_chat")
            .title("Read chat")
            // What agents guessed for 'lines'.
            .alias("limit", "lines")
            .alias("count", "lines")
            .alias("tail", "lines")
            .description("Read the newest chat the client has received: command responses, "
                + "other players' messages, death messages, and anything mods print to chat. You get "
                + "the newest 'lines' lines (of those matching 'filter', when given), oldest of them "
                + "first, so the latest line is the last one.\n\n"
                + "This is how you see the result of a command sent with client_send_chat. The server "
                + "replies asynchronously, so allow a moment — or a tick or two of any other tool — "
                + "between sending and reading.\n\n"
                + "Each line reads '[HH:MM:SS] message'. Anything that is not ordinary player chat "
                + "is tagged after the time: '(SYSTEM)' for command output and server messages, "
                + "'(GAME_INFO)' for the action bar above the hotbar, '(LOCAL)' for lines this client "
                + "printed itself, such as a client-side command's output.")
            .schema(JsonSchema.object()
                .integer("lines", "How many of the newest lines to return. Default 50.", 1, 300)
                .string("filter", "Case-insensitive substring; only matching lines are returned, the "
                    + "newest 'lines' of them.")
                .build())
            .clientOnly()
            .readOnly()
            .offGameThread()
            .handler(context -> {
                final int lineCount = context.getBoundedInt("lines", 50, 1, 300);
                final String filter = context.getString("filter", null);
                final String needle = filter == null || filter.isEmpty()
                    ? null
                    : filter.toLowerCase(java.util.Locale.ROOT);

                // The newest 'lines' of what matches. Under a filter the cut was not made at all:
                // every match came back from the oldest on, so a send-then-read with a filter got
                // the head of the buffer and its own line last, or not at all.
                ClientChatRecorder.Selection selection = ClientChatRecorder.recent(lineCount, needle);

                // One rendering of each line, not two. This used to send every message as text and
                // again as a JSON object carrying the same string plus its type and timestamp,
                // which doubled the cost of a chat read to carry two fields. Both now live in the
                // text, where they cost about eleven characters instead of a fifty-byte object
                // wrapper around a string that was already there.
                int returned = 0;
                StringBuilder text = new StringBuilder();
                for (ClientChatRecorder.Entry entry : selection.lines) {
                    returned++;
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(String.format(java.util.Locale.ROOT, "[%tT] ",
                        entry.getTimestampMillis()));
                    // Only when it is not ordinary chat. CHAT is the overwhelming majority, so
                    // naming it on every line would spend more than the field is worth; SYSTEM
                    // (command output, the reason this tool is usually called) and GAME_INFO (the
                    // action bar, which is not chat at all) are the ones worth distinguishing.
                    if (!"CHAT".equals(entry.getType())) {
                        text.append('(').append(entry.getType()).append(") ");
                    }
                    text.append(entry.getText());
                }

                // The counts go in a header line, not in structured content. They used to be
                // {returned, buffered} alongside the text, and a client that reads
                // structuredContent as the whole answer — which it is entitled to — showed
                // "returned: 6" and none of the six. See ToolResult.withStructured.
                // And which lines these are, said after the counts: the last line is the newest.
                String which = returned == 0 ? ""
                    : needle == null ? ": the newest, oldest first"
                    : ": the newest of " + selection.matched + " matching, oldest first";
                String header = "# " + returned + " of " + ClientChatRecorder.size() + " buffered "
                    + "line(s)" + which + "\n";
                return ToolResult.text(header
                    + (text.length() == 0 ? "(no chat messages match)" : text.toString()));
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Runtime diagnostics
    // ------------------------------------------------------------------

    /**
     * The information the F3 overlay shows, in a form a model can read.
     *
     * <p>Frame rate and heap usage are how a model notices it is asking too much of the client —
     * a screenshot every tick or a scan every second will show up here as a frame rate collapse
     * before it shows up as an error.
     */
    private static void registerRuntimeInfo() {
        McpRegistry.registerTool(McpTool.named("client_runtime_info")
            .title("Client runtime info")
            .description("Report client performance and environment: frame rate, heap and off-heap "
                + "(direct buffer) memory against their limits, render "
                + "distance, graphics settings and the game directory. Roughly what the F3 debug "
                + "overlay shows. Check frame rate here if the client seems to be struggling.\n\n"
                + "Also reports this game's process id and start time. Two clients launched from one "
                + "directory are identical in every other field MCMCP reports, and only the one that "
                + "won the port answers — so if a freshly built change appears to have had no "
                + "effect, check 'process.startedAt' against when you built it before doubting the "
                + "change. 'inputLock' says whether an agent holds client_input_lock, and whether it is you.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .readOnly()
            .handler(context -> {
                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = Minecraft.getMinecraft();
                        Runtime runtime = Runtime.getRuntime();
                        long maxMemory = runtime.maxMemory();
                        long totalMemory = runtime.totalMemory();
                        long freeMemory = runtime.freeMemory();

                        JsonObject json = new JsonObject();
                        json.addProperty("fps", Minecraft.getDebugFPS());
                        json.addProperty("renderDistanceChunks", mc.gameSettings.renderDistanceChunks);
                        json.addProperty("fancyGraphics", mc.gameSettings.fancyGraphics);
                        json.addProperty("guiScale", mc.gameSettings.guiScale);
                        json.addProperty("displayWidth", mc.displayWidth);
                        json.addProperty("displayHeight", mc.displayHeight);
                        json.addProperty("gameDirectory", McmcpPaths.gameDirectory().getAbsolutePath());
                        json.addProperty("screenshotDirectory",
                            McmcpPaths.screenshotsDirectory().getAbsolutePath());

                        // The pid and start time of this game, so a caller holding two clients from
                        // one directory can tell which one it is actually talking to. See
                        // McmcpProcess for the failure this exists to make visible.
                        json.add("process", McmcpProcess.toJson());

                        JsonObject memory = new JsonObject();
                        memory.addProperty("maxMegabytes", maxMemory / 1_048_576L);
                        memory.addProperty("allocatedMegabytes", totalMemory / 1_048_576L);
                        memory.addProperty("usedMegabytes", (totalMemory - freeMemory) / 1_048_576L);
                        memory.addProperty("usedPercentOfMax",
                            Math.round((totalMemory - freeMemory) * 1000.0D / maxMemory) / 10.0D);
                        // Off-heap: what ran out when a dense chunk rebuild killed a client with the
                        // heap half empty. See DirectMemory.
                        memory.add("offHeap", com.micatechnologies.minecraft.mcmcp.perf.DirectMemory.toJson());
                        json.add("memory", memory);
                        return json;
                    }
                });
                // Whether another agent is driving this client right now (#94).
                result.add("inputLock", com.micatechnologies.minecraft.mcmcp.mcp.InputClaim.get()
                    .status(context.getCaller(), System.currentTimeMillis()));
                return ToolResult.structured(result);
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Resource reload
    // ------------------------------------------------------------------

    /** The least time between two resource reloads. */
    private static final long RESOURCE_RELOAD_COOLDOWN_MILLIS = 30_000L;

    /** When the last resource reload was asked for; 0 before the first. */
    private static final java.util.concurrent.atomic.AtomicLong LAST_RESOURCE_RELOAD_MILLIS =
        new java.util.concurrent.atomic.AtomicLong();

    private static void registerReloadResources() {
        McpRegistry.registerTool(McpTool.named("client_reload_resources")
            .title("Reload client resources")
            .description("Reload every client resource from disk — textures, models, sounds, "
                + "language files and shaders — exactly as pressing F3+T does. Use this to pick "
                + "up an edit to a resource without restarting the game, which is the only way to "
                + "re-run a mod's resource-reload listeners in a session.\n\n"
                + "The reload is started and not waited for. A full reload takes seconds and grows "
                + "with the pack, so blocking would report a timeout for a reload that is proceeding "
                + "perfectly well. The game thread is busy for the duration, so the next tool call "
                + "queues behind it and returns once the reload has finished — which is also how "
                + "to wait for it.")
            .schema(JsonSchema.noArguments())
            .clientOnly()
            .handler(context -> {
                // Each reload holds the client thread for its whole length, and they queue: called
                // in a loop, the game drew nothing and answered nothing for minutes. One at a time,
                // with room after it for the calls that were waiting.
                long now = System.currentTimeMillis();
                long last = LAST_RESOURCE_RELOAD_MILLIS.get();
                long sinceLast = now - last;
                if (last != 0L && sinceLast >= 0L && sinceLast < RESOURCE_RELOAD_COOLDOWN_MILLIS
                    || !LAST_RESOURCE_RELOAD_MILLIS.compareAndSet(last, now)) {
                    JsonObject busy = new JsonObject();
                    busy.addProperty("reason", "cooldown");
                    busy.addProperty("retryAfterMs", last != 0L && sinceLast >= 0L
                        ? Math.max(1_000L, RESOURCE_RELOAD_COOLDOWN_MILLIS - sinceLast)
                        : RESOURCE_RELOAD_COOLDOWN_MILLIS);
                    JsonObject structured = new JsonObject();
                    structured.add("busy", busy);
                    return ToolResult.error("Client resources were reloaded less than "
                        + RESOURCE_RELOAD_COOLDOWN_MILLIS / 1000L + " s ago, and a reload freezes the game "
                        + "for its whole length. Nothing was done; retry after busy.retryAfterMs.")
                        .withStructured(structured);
                }
                // Fire-and-forget for the same reason client_world_create is: refreshResources
                // re-reads every pack on the client thread and blocks it for far longer than a
                // scheduled task is allowed to take.
                context.onGameThreadAsync(new Runnable() {
                    @Override
                    public void run() {
                        Minecraft.getMinecraft().refreshResources();
                    }
                });

                JsonObject result = new JsonObject();
                result.addProperty("reloadStarted", true);
                return ToolResult.text("Reloading client resources. This takes a few seconds; the "
                    + "next tool call will wait for it to finish.")
                    .withStructured(result);
            })
            .build());
    }
}
