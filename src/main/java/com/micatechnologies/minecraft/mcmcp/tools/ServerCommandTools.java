package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.util.concurrent.Callable;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentString;

/**
 * Command execution and chat on the server endpoint.
 *
 * <p>Commands are the widest single capability MCMCP exposes, because "run a command" covers
 * everything the game's own command set can do. Three things keep that bounded:
 *
 * <ul>
 *   <li>Execution goes through {@link CapturingCommandSender}, which delegates
 *       {@code canUseCommand} to the real sender. Running as a player means running with exactly
 *       that player's permission level.</li>
 *   <li>{@code permissions.blockedCommands} refuses a configurable set outright. It is a backstop,
 *       not a boundary — command names can be spelled around — but it catches the obvious mistakes
 *       like {@code /stop}.</li>
 *   <li>Output is captured and returned, so a model can tell why a command failed instead of
 *       inferring it from a bare exit code.</li>
 * </ul>
 */
public final class ServerCommandTools {

    /** Output lines server_run_command returns unless asked for more, and the most it can be asked for. */
    private static final int DEFAULT_OUTPUT_LINES = 200;
    private static final int MAX_OUTPUT_LINES = 2000;

    /** Characters of output server_run_command returns, whatever the line count. */
    private static final int MAX_OUTPUT_CHARS = 64 * 1024;

    private ServerCommandTools() {
    }

    public static void register() {
        registerRunCommand();
        registerBroadcast();
        registerTellPlayer();
    }

    private static void registerRunCommand() {
        McpRegistry.registerTool(McpTool.named("server_run_command")
            .title("Run command")
            .description("Run a server command and return everything it printed. Give a command with "
                + "or without the leading slash.\n\n"
                + "By default the command runs with full server authority (console level). Pass "
                + "'asPlayer' to run it as that player instead, with their permission level and their "
                + "position as the command's origin — which is what you want for anything using "
                + "relative coordinates or @s.\n\n"
                + "'succeeded' is Minecraft's own verdict: false when the command returned 0, or "
                + "when a mod cancelled it before it ran ('cancelled', e.g. a permissions mod). "
                + "'error' is set only when it failed with an error message, which includes a "
                + "no-op — /blockdata writing a value that is already set fails with 'The data tag "
                + "did not change'. /setblock with a block state replaces the tile entity and loses "
                + "its data; change tile-entity data with /blockdata, or server_set_block's nbt. "
                + "SNBT has no \\n escape: for a line break inside a string, put a literal line feed "
                + "in the command.\n\n"
                + "To find out why a command stalls the server, pass profile: {}. The result adds tickMs, "
                + "commandMs and a stack sample of the command (see game_cpu_sample), and waits up to 60 s "
                + "for a slow command rather than timing out.\n\n"
                + "For a mod command that reads its sender's own position, give at with asPlayer: the "
                + "player is moved there for the command only and put back (position, rotation, flying) "
                + "in the same tick, even if it fails, and movedFrom says where from. Its chunk is loaded.")
            .schema(JsonSchema.object()
                .string("command", "The command to run, e.g. 'time set day' or '/give Steve stone 64'.")
                .string("asPlayer", "Username to run the command as. Omit to run with console "
                    + "authority. Refused while another agent holds that player's lease (server_player_lease).")
                .string(ServerPlayerLeaseTools.LEASE_TOKEN, ServerPlayerLeaseTools.LEASE_TOKEN_DESCRIPTION)
                .object("profile", CommandProfiling.DESCRIPTION, CommandProfiling.schema())
                .property("at", ServerBulkTools.atSchema("With asPlayer: run the command with the player "
                    + "moved here, and put them back after it."))
                .integer("maxOutputLines", "Output lines returned. Default " + DEFAULT_OUTPUT_LINES + ", and at "
                    + "most " + MAX_OUTPUT_CHARS / 1024 + " KB in all; outputTruncated says how many lines were "
                    + "dropped.", 1, MAX_OUTPUT_LINES)
                .required("command")
                .build())
            .serverOnly()
            .destructive()
            .handler(context -> {
                String denied = context.refusal(Capability.COMMANDS, McmcpConfig.isAllowCommands(),
                    "Command execution is disabled by "
                        + "permissions.allowCommands in the MCMCP config.");
                if (denied != null) {
                    return ToolResult.error(denied);
                }

                final String rawCommand = context.requireString("command");
                final String given = rawCommand.startsWith("/") ? rawCommand.substring(1) : rawCommand;
                final String fixed = CommandBatch.withModeBeforeTag(given);
                final String command = fixed != null ? fixed : given;
                if (command.trim().isEmpty()) {
                    return ToolResult.error("The command is empty.");
                }
                if (McmcpConfig.isCommandBlocked(command)) {
                    return ToolResult.error("The command '" + command.split(" ")[0] + "' is on the "
                        + "blocked list in permissions.blockedCommands.");
                }

                final String asPlayer = context.getString("asPlayer", null);
                // A command run as a player borrows that player: their position with 'at', their chat,
                // their inventory for a mod command. Another agent's lease on them is refused here as it
                // is for an item use (#217); a command run as the console borrows nobody.
                ToolResult leased = ServerPlayerLeaseTools.refusal(context, asPlayer);
                if (leased != null) {
                    return leased;
                }
                final double[] at;
                try {
                    at = CommandBatch.parseAt(context.getArguments().get("at"), "at", WorldHeight.tallestServer());
                }
                catch (IllegalArgumentException malformed) {
                    return ToolResult.error(malformed.getMessage());
                }
                if (at == null) {
                    return runOne(context, command, asPlayer, null, fixed != null);
                }
                if (asPlayer == null || asPlayer.trim().isEmpty()) {
                    return ToolResult.error("'at' moves the player the command runs as, so it needs asPlayer. "
                        + "The console has no position to move: give the command its coordinates, or name a "
                        + "player.");
                }
                // The player stands there for the command, so its chunk is loaded first, as
                // server_run_commands loads its commands' chunks (#127).
                int dimension = context.onGameThread(() -> {
                    MinecraftServer server = ServerThreadBridge.server();
                    EntityPlayerMP player = server == null ? null : server.getPlayerList().getPlayerByUsername(asPlayer);
                    if (player == null) {
                        throw new IllegalStateException("No player named '" + asPlayer + "' is connected.");
                    }
                    return player.dimension;
                });
                int[] block = CommandBatch.blockOf(at);
                java.util.Set<Long> chunks = com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys.box(
                    block[0] - CommandTargets.MARGIN, block[2] - CommandTargets.MARGIN,
                    block[0] + CommandTargets.MARGIN, block[2] + CommandTargets.MARGIN);
                // In a cubic world, the cubes the player stands in there, feet and head (#252).
                return ServerChunkTools.withChunks(context, dimension, chunks, true, false,
                    WorldHeight.cubicChunksInstalled()
                        ? com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.blocks(block[1] - 1, block[1] + 2)
                        : null,
                    outcome -> runOne(context, command, asPlayer, at, fixed != null));
            })
            .build());
    }

    private static ToolResult runOne(final ToolContext context, final String command, final String asPlayer,
                                     @javax.annotation.Nullable final double[] at, final boolean modeInserted)
        throws Exception {
        // /fill and /clone leave undo points like server_set_blocks does: {dimension, area,
        // before map}, filled in on the game thread when the command is one of those.
        final UndoPoints.Recorder recorder = ServerUndoTools.start(context, false);
        final Object[] undo = new Object[3];
        // The command's output, complete once the capture (when it ran as the player) is done.
        final CapturingCommandSender[] collected = new CapturingCommandSender[1];
        final java.util.concurrent.CompletableFuture<?>[] captured = new java.util.concurrent.CompletableFuture<?>[1];
        final CommandProfiling profiling = CommandProfiling.start(context);
        try {
            Callable<JsonObject> task = new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    MinecraftServer server = ServerThreadBridge.server();
                    if (server == null) {
                        throw new IllegalStateException("No Minecraft server is running");
                    }

                    ICommandSender origin = server;
                    if (asPlayer != null && !asPlayer.isEmpty()) {
                        EntityPlayerMP player = server.getPlayerList().getPlayerByUsername(asPlayer);
                        if (player == null) {
                            throw new IllegalStateException("No player named '" + asPlayer
                                + "' is connected.");
                        }
                        origin = player;
                    }

                    CapturingCommandSender sender = new CapturingCommandSender(origin);
                    // Moved for the command only, and put back in this same task whatever it does
                    // (#127). The move and the restore count in commandMs, as the command's own.
                    long moveNanos = System.nanoTime();
                    final PlayerAt moved = at == null ? null : PlayerAt.move((EntityPlayerMP) origin, at);
                    moveNanos = System.nanoTime() - moveNanos;
                    final String[] restoreNote = new String[1];
                    final boolean[] restored = {moved == null};
                    PlayerChatCapture capture = null;
                    CommandRunner.Outcome outcome;
                    try {
                        CommandUndo.Snapshot snapshot = recorder == null ? null
                            : CommandUndo.before(sender, command, recorder);
                        if (snapshot != null) {
                            int[] area = snapshot.area();
                            undo[0] = snapshot.world.provider.getDimension();
                            undo[1] = area;
                            undo[2] = area == null ? null : UndoPoints.drawArea(snapshot.world, area);
                        }
                        collected[0] = sender;
                        // As the player itself where its connection allows, so a command that needs
                        // its sender to be a player works; its chat comes back here instead (#64).
                        capture = origin instanceof EntityPlayerMP
                            ? PlayerChatCapture.attach((EntityPlayerMP) origin) : null;
                        long startedNanos = 0L;
                        if (profiling != null) {
                            profiling.begin();
                            startedNanos = System.nanoTime();
                        }
                        try {
                            if (capture != null) {
                                capture.into(sender, CommandText.deliversToPlayer(command));
                                try {
                                    outcome = CommandRunner.run(server, origin, origin, command);
                                }
                                finally {
                                    captured[0] = capture.detach();
                                }
                            }
                            else {
                                outcome = CommandRunner.run(server, origin, sender, command);
                            }
                        }
                        finally {
                            if (!restored[0]) {
                                restored[0] = true;
                                restoreNote[0] = moved.restore();
                            }
                            if (profiling != null) {
                                profiling.record(0, command, System.nanoTime() - startedNanos + moveNanos);
                                profiling.end();
                            }
                        }
                        if (snapshot != null) {
                            snapshot.recordChanges(recorder);
                        }
                    }
                    finally {
                        // Put back even when the undo snapshot threw before the command ran.
                        if (!restored[0]) {
                            restored[0] = true;
                            restoreNote[0] = moved.restore();
                        }
                    }

                    JsonObject json = new JsonObject();
                    json.addProperty("command", command);
                    if (modeInserted) {
                        json.addProperty("warning", "'replace' was put before the data tag: vanilla reads that "
                            + "slot as replace|keep|destroy and drops a tag there while reporting success.");
                    }
                    json.addProperty("ranAs", asPlayer == null ? "server console" : asPlayer);
                    String why = com.micatechnologies.minecraft.mcmcp.companion.CompanionPolicy.ranAsSelfNote(
                        context.getPrincipal(), asPlayer);
                    if (why != null) {
                        json.addProperty("ranAsWhy", why);
                    }
                    if (capture != null && CommandText.deliversToPlayer(command)) {
                        // Said, so a model does not read the output as the message having gone nowhere.
                        json.addProperty("deliveredTo", asPlayer + "'s chat as well as the output");
                    }
                    // Minecraft's convention: 0 means the command did not succeed. It is not an
                    // error code — the reason, when there is one, is in the captured output.
                    json.addProperty("result", outcome.result);
                    json.addProperty("succeeded", outcome.succeeded());
                    if (outcome.cancelled) {
                        json.addProperty("cancelled", true);
                        json.addProperty("error", CommandRunner.cancelledMessage(origin, capture != null));
                    }
                    if (moved != null) {
                        json.add("movedFrom", moved.movedFrom());
                        if (restoreNote[0] != null) {
                            json.addProperty("restore", restoreNote[0]);
                        }
                    }
                    return json;
                }
            };
            JsonObject result = profiling == null ? context.onGameThread(task)
                : context.onGameThread(task, CommandProfiling.GAME_THREAD_TIMEOUT_MILLIS);

            PlayerChatCapture.await(captured[0]);
            CapturingCommandSender sender = collected[0];
            if (!result.has("cancelled") && !sender.getErrors().isEmpty()) {
                result.addProperty("error", String.join("\n", sender.getErrors()));
            }
            // Capped, as server_run_commands caps each command's (#219): one command can print megabytes
            // (a mod's dump, /help on a large pack), and all of it went into a context window twice,
            // as text and as structured content.
            java.util.List<String> printed = sender.getOutput();
            int maxLines = context.getBoundedInt("maxOutputLines", DEFAULT_OUTPUT_LINES, 1, MAX_OUTPUT_LINES);
            JsonArray lines = new JsonArray();
            int chars = 0;
            boolean cut = false;
            for (String line : printed) {
                if (lines.size() >= maxLines) {
                    break;
                }
                int room = MAX_OUTPUT_CHARS - chars;
                if (line.length() > room) {
                    // The line that crosses the limit is cut, not dropped: a single huge line must not
                    // come back as no output at all.
                    if (room > 0) {
                        lines.add(line.substring(0, room) + " ...(line cut)");
                        cut = true;
                    }
                    break;
                }
                lines.add(line);
                chars += line.length();
            }
            result.add("output", lines);
            int dropped = printed.size() - lines.size();
            if (dropped > 0) {
                result.addProperty("outputTruncated", dropped);
            }
            if (cut) {
                result.addProperty("outputCut", true);
            }

            if (recorder != null && undo[0] != null) {
                ServerUndoTools.finish(context, recorder, "server_run_command", (Integer) undo[0],
                    (int[]) undo[1], (java.awt.image.BufferedImage) undo[2], result, null);
            }

            String output = result.has("cancelled") ? String.join("\n", result.get("error").getAsString(),
                    String.join("\n", com.micatechnologies.minecraft.mcmcp.json.Json.getStringList(result, "output"))).trim()
                : result.get("output").getAsJsonArray().size() == 0
                ? "(the command produced no output)"
                : String.join("\n", com.micatechnologies.minecraft.mcmcp.json.Json
                    .getStringList(result, "output"));
            if (dropped > 0 || cut) {
                output += "\n(" + (dropped > 0 ? dropped + " more line(s) not shown; " : "the last line was cut; ")
                    + "at most " + maxLines + " lines (maxOutputLines) and " + MAX_OUTPUT_CHARS / 1024
                    + " KB of output are returned)";
            }
            if (profiling != null) {
                profiling.finish(context, result);
                output += "\n\n" + CommandProfiling.summaryLine(result);
            }
            return ToolResult.text(output).withStructured(result);
        }
        finally {
            if (profiling != null) {
                profiling.stop();
            }
        }
    }

    private static void registerBroadcast() {
        McpRegistry.registerTool(McpTool.named("server_broadcast")
            .title("Broadcast message")
            .description("Send a chat message to every connected player. Use this to tell players what "
                + "is about to happen before acting on their world.")
            .schema(JsonSchema.object()
                .string("message", "The message text. Plain text; no formatting codes.")
                .required("message")
                .build())
            .serverOnly()
            .handler(context -> {
                String denied = context.refusal(Capability.CHAT, McmcpConfig.isAllowChat(),
                    "Chat is disabled by permissions.allowChat in the MCMCP "
                        + "config.");
                if (denied != null) {
                    return ToolResult.error(denied);
                }
                final String message = context.requireString("message");

                Integer recipients = context.onGameThread(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        MinecraftServer server = ServerThreadBridge.server();
                        if (server == null) {
                            throw new IllegalStateException("No Minecraft server is running");
                        }
                        server.getPlayerList().sendMessage(new TextComponentString(message));
                        return server.getCurrentPlayerCount();
                    }
                });
                return ToolResult.text("Broadcast to " + recipients + " player(s).");
            })
            .build());
    }

    private static void registerTellPlayer() {
        McpRegistry.registerTool(McpTool.named("server_tell_player")
            .title("Message a player")
            .description("Send a chat message to one connected player.")
            .schema(JsonSchema.object()
                .string("player", "Username of a connected player.")
                .string("message", "The message text.")
                .required("player", "message")
                .build())
            .serverOnly()
            .handler(context -> {
                String denied = context.refusal(Capability.CHAT, McmcpConfig.isAllowChat(),
                    "Chat is disabled by permissions.allowChat in the MCMCP "
                        + "config.");
                if (denied != null) {
                    return ToolResult.error(denied);
                }
                final String username = context.requireString("player");
                final String message = context.requireString("message");

                context.onGameThread(new Callable<Void>() {
                    @Override
                    public Void call() {
                        MinecraftServer server = ServerThreadBridge.server();
                        if (server == null) {
                            throw new IllegalStateException("No Minecraft server is running");
                        }
                        EntityPlayerMP player = server.getPlayerList().getPlayerByUsername(username);
                        if (player == null) {
                            throw new IllegalStateException("No player named '" + username
                                + "' is connected.");
                        }
                        player.sendMessage(new TextComponentString(message));
                        return null;
                    }
                });
                return ToolResult.text("Message sent to " + username + ".");
            })
            .build());
    }
}
