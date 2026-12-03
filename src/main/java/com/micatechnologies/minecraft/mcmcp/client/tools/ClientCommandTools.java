package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.client.ClientChatRecorder;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.CommandBatch;
import com.micatechnologies.minecraft.mcmcp.tools.CommandTargets;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import com.micatechnologies.minecraft.mcmcp.tools.NbtJson;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTException;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Running commands as the player and getting each one's answer back.
 *
 * <h2>How a reply is matched to its command</h2>
 *
 * A server's reply to a command is an ordinary chat packet with nothing tying it to the command
 * that caused it (see {@link ClientChatRecorder}). What does tie them is order: a server runs one
 * player's commands in the order they arrive and answers each before reading the next. So this sends
 * one command, collects the system lines that arrive until the replies stop, and only then sends the
 * next. Lines arriving before a command is sent belong to the one before it.
 *
 * <p>That is also its limit, and the tool says so: an unrelated system line — a server broadcast, a
 * plugin's announcement — that lands inside a command's window is attributed to it. Player chat is
 * left out, since no command reply is sent as chat.
 *
 * <h2>Success and failure</h2>
 *
 * A failed command is recognised by colour, not wording: vanilla colours every command failure red,
 * and so do WorldEdit, FAWE and ForgeEssentials. See {@link ClientChatRecorder#isErrorStyled}.
 */
@SideOnly(Side.CLIENT)
public final class ClientCommandTools {

    /** Most commands in one call. A longer build is several calls, resumed from nextIndex. */
    private static final int MAX_COMMANDS = 1000;

    /** How long one call may run before it stops and hands back nextIndex; inside a two-minute call. */
    private static final long MAX_RUN_MILLIS = 90_000L;

    /**
     * How long a command's reply is considered finished once no further line has come. A server
     * answers a command in one tick, so its lines arrive together; one tick and a little is enough.
     */
    private static final long QUIET_MILLIS = 60L;

    private static final long POLL_MILLIS = 5L;

    /** How far past its reply timeout a command's replies are still collected before it is left. */
    private static final long REPLY_OVERRUN_MILLIS = 2_000L;

    /**
     * Most reply lines kept for one command; the rest are counted in 'repliesDropped'. A server
     * broadcasting through a command's window would otherwise grow its list without end.
     */
    private static final int MAX_REPLIES = 50;

    private ClientCommandTools() {
    }

    public static void register() {
        ClientChatRecorder.register();
        registerRunCommands();
    }

    private static void registerRunCommands() {
        McpRegistry.registerTool(McpTool.named("client_run_commands")
            .title("Run commands")
            .description("Run a list of commands as the player, in order, and return what the "
                + "server answered to each. Use this for scripted building (/fill, /setblock, "
                + "/clone, /blockdata) instead of client_send_chat in a loop: each command's replies "
                + "come back with it, and failures are picked out.\n\n"
                + "Each command is sent once the previous one's reply has arrived. Its status is "
                + "'error' when the server answered in red (how vanilla, WorldEdit, FAWE and "
                + "ForgeEssentials report failure), 'ok' when it answered otherwise, 'no_reply' when "
                + "nothing came within reply_timeout_ms (normal when the sendCommandFeedback gamerule "
                + "is off), 'client' for a client-side command (its replies are what it printed), and "
                + "'refused', 'unloaded' or "
                + "'not_run' when it was not sent. A server broadcast arriving mid-command may be "
                + "counted as that command's reply.\n\n"
                + "Results list only commands that were not 'ok' unless all_results is true. One "
                + "call stops after about 90 seconds and returns nextIndex; call again with the rest. "
                + "A player who is not an operator is kicked for sending commands faster than about "
                + "one a tick; use delay_ms there.")
            .schema(JsonSchema.object()
                .stringArray("commands", "The commands, each starting with '/', at most "
                    + MAX_COMMANDS + " per call and 256 characters each.")
                .integer("delay_ms", "Extra pause after each command's reply. Default 0.", 0, 5000)
                .integer("reply_timeout_ms", "How long to wait for a command's first reply before "
                    + "calling it 'no_reply'. Default 1000.", 50, 10000)
                .bool("stop_on_error", "Stop at the first 'error' or 'unloaded' command. Default "
                    + "false.")
                .bool("check_loaded", "Before sending /fill, /setblock, /clone or /blockdata, check "
                    + "that the chunks it touches are loaded on this client, and mark it 'unloaded' "
                    + "without sending if not. Default false. The server may have chunks loaded "
                    + "that the client does not, so this can skip a command that would have worked.")
                .bool("all_results", "Also list the replies of commands that were 'ok'. Default "
                    + "false.")
                .required("commands")
                .build())
            .clientOnly()
            .destructive()
            .handler(context -> {
                final List<String> commands = Json.getStringList(context.getArguments(), "commands");
                if (commands.isEmpty()) {
                    return ToolResult.error("'commands' is empty; nothing to run.");
                }
                if (commands.size() > MAX_COMMANDS) {
                    return ToolResult.error("That is " + commands.size() + " commands; one call runs "
                        + "at most " + MAX_COMMANDS + ". Split the list.");
                }
                final int delayMillis = context.getBoundedInt("delay_ms", 0, 0, 5000);
                final int replyTimeout = context.getBoundedInt("reply_timeout_ms", 1000, 50, 10000);
                final boolean stopOnError = context.getBoolean("stop_on_error", false);
                final boolean checkLoaded = context.getBoolean("check_loaded", false);
                final boolean allResults = context.getBoolean("all_results", false);
                // Refused whole, not command by command: a batch where every entry says 'refused'
                // still reads as a successful call inside client_sequence (#181).
                if (ClientInputTools.chatHidden()) {
                    for (String command : commands) {
                        if (ClientInputTools.CHAT_HIDDEN.equals(
                            ClientInputTools.chatRefusal(command.trim()))) {
                            return ToolResult.error(ClientInputTools.CHAT_HIDDEN);
                        }
                    }
                }

                return ToolResult.structured(run(context, commands, delayMillis, replyTimeout,
                    stopOnError, checkLoaded, allResults));
            })
            .build());
    }

    private static JsonObject run(ToolContext context, List<String> commands, int delayMillis,
        int replyTimeout, boolean stopOnError, boolean checkLoaded, boolean allResults)
        throws Exception {

        long deadline = System.currentTimeMillis() + MAX_RUN_MILLIS;
        List<Outcome> outcomes = new ArrayList<>();
        Integer nextIndex = null;
        String stopReason = null;
        Outcome lastSent = null;
        List<Integer> modeInserted = new ArrayList<>();

        try (ClientChatRecorder.Capture chat = ClientChatRecorder.capture()) {
            for (int i = 0; i < commands.size(); i++) {
                if (context.getCancellation().isCancelled()) {
                    nextIndex = i;
                    stopReason = "cancelled";
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    nextIndex = i;
                    stopReason = "time limit for one call";
                    break;
                }
                // Every command, naming it: the reports are a few dozen bytes beside a command that takes
                // at least a tick, and "/fill … 12 of 40" is what someone watching wants to see.
                String next = commands.get(i).trim();
                context.reportProgress(i, commands.size(),
                    next.length() <= 80 ? next : next.substring(0, 80) + "…");

                // Anything still arriving belongs to the last command the server was sent.
                drain(chat, lastSent);

                final String given = commands.get(i).trim();
                final String withMode = CommandBatch.withModeBeforeTag(given);
                final String command = withMode != null ? withMode : given;
                Outcome outcome = new Outcome(i, command);
                if (withMode != null) {
                    modeInserted.add(i);
                }
                outcomes.add(outcome);

                if (!command.startsWith("/")) {
                    outcome.status = "refused";
                    outcome.replies.add("Not a command: it does not start with '/'. Send chat with "
                        + "client_send_chat.");
                    continue;
                }
                String refusal = ClientInputTools.chatRefusal(command);
                if (refusal != null) {
                    outcome.status = "refused";
                    outcome.replies.add(refusal);
                    continue;
                }

                long commandStart = System.currentTimeMillis();
                final List<ClientChatRecorder.Entry> printed = new ArrayList<>();
                String sent = context.onGameThread(new Callable<String>() {
                    @Override
                    public String call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        if (checkLoaded) {
                            String unloaded = unloadedTarget(mc, command);
                            if (unloaded != null) {
                                return unloaded;
                            }
                        }
                        // Lines already in the window are not this command's.
                        ClientChatRecorder.scanLocal(mc);
                        boolean local = ClientInputTools.sendAsPlayer(command);
                        if (local) {
                            // A client command runs here, now: what it printed is in the window (#157).
                            printed.addAll(ClientChatRecorder.scanLocal(mc));
                        }
                        return local ? "client" : "server";
                    }
                });
                if ("client".equals(sent)) {
                    outcome.status = "client";
                    for (ClientChatRecorder.Entry line : printed) {
                        outcome.replies.add(line.getText());
                        if (line.isError()) {
                            outcome.status = "error";
                        }
                    }
                } else if (!"server".equals(sent)) {
                    outcome.status = "unloaded";
                    outcome.replies.add(sent);
                } else {
                    lastSent = outcome;
                    collectReplies(context, chat, outcome, replyTimeout);
                }
                // Per command word, for the request journal: "/tp" and "/fill" are different costs.
                context.noteTiming("cmd:" + commandWord(command), System.currentTimeMillis() - commandStart);

                if (stopOnError && ("error".equals(outcome.status)
                    || "unloaded".equals(outcome.status))) {
                    nextIndex = i + 1;
                    stopReason = "stop_on_error";
                    break;
                }
                if (delayMillis > 0) {
                    Thread.sleep(delayMillis);
                }
            }
            // A last look for replies to the final command that arrived after its quiet window.
            Thread.sleep(QUIET_MILLIS);
            drain(chat, lastSent);
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        JsonArray results = new JsonArray();
        for (Outcome outcome : outcomes) {
            Integer count = counts.get(outcome.status);
            counts.put(outcome.status, count == null ? 1 : count + 1);
            boolean ok = "ok".equals(outcome.status);
            if (ok && !allResults) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("i", outcome.index);
            entry.addProperty("status", outcome.status);
            if (!ok) {
                entry.addProperty("command", outcome.command);
            }
            if (!outcome.replies.isEmpty()) {
                entry.add("replies", Json.arrayOfStrings(outcome.replies));
            }
            if (outcome.repliesDropped > 0) {
                entry.addProperty("repliesDropped", outcome.repliesDropped);
            }
            results.add(entry);
        }

        // The last word for someone watching: how the batch went, rather than the last command sent,
        // which reads as success when that command was the one that failed.
        StringBuilder summary = new StringBuilder().append(outcomes.size()).append(" ran");
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            summary.append(", ").append(entry.getValue()).append(' ').append(entry.getKey());
        }
        context.reportProgress(outcomes.size(), commands.size(), summary.toString());

        JsonObject json = new JsonObject();
        json.addProperty("total", commands.size());
        json.addProperty("ran", outcomes.size());
        JsonObject countJson = new JsonObject();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            countJson.addProperty(entry.getKey(), entry.getValue());
        }
        json.add("counts", countJson);
        if (nextIndex != null && nextIndex < commands.size()) {
            json.addProperty("nextIndex", nextIndex);
            json.addProperty("stopped", stopReason);
        }
        json.add("results", results);
        if (!modeInserted.isEmpty()) {
            json.addProperty("warning", CommandBatch.modeInsertedWarning(modeInserted));
        }
        return json;
    }

    /**
     * Waits for {@code outcome}'s replies: up to {@code timeout} for the first, then until no line
     * has come for {@link #QUIET_MILLIS}.
     */
    /** The command's first word, "/tp" from "/tp @p 1 2 3". */
    static String commandWord(String command) {
        int space = command.indexOf(' ');
        return space < 0 ? command : command.substring(0, space);
    }

    private static void collectReplies(ToolContext context, ClientChatRecorder.Capture chat,
        Outcome outcome, long timeout) throws InterruptedException {
        long start = System.currentTimeMillis();
        // The quiet rule alone never ends on a server that prints a system line every tick: the
        // worker stayed in here for good. Past this the command is taken as answered.
        long giveUp = start + timeout + REPLY_OVERRUN_MILLIS;
        long lastLine = -1L;
        while (true) {
            if (drain(chat, outcome)) {
                lastLine = System.currentTimeMillis();
            }
            long now = System.currentTimeMillis();
            if (lastLine < 0 ? now - start >= timeout : now - lastLine >= QUIET_MILLIS) {
                break;
            }
            // A cancel ends the wait, not the call: run() sees it before the next command and
            // reports where it stopped.
            if (now >= giveUp || context.getCancellation().isCancelled()) {
                break;
            }
            Thread.sleep(POLL_MILLIS);
        }
        if (outcome.status == null) {
            outcome.status = "no_reply";
        }
    }

    /**
     * Moves every captured system line into {@code outcome}, or drops it when there is none.
     *
     * @return whether any line counted
     */
    private static boolean drain(ClientChatRecorder.Capture chat, Outcome outcome) {
        boolean any = false;
        for (ClientChatRecorder.Entry entry; (entry = chat.poll()) != null; ) {
            if (!"SYSTEM".equals(entry.getType()) || outcome == null) {
                continue;
            }
            any = true;
            // Still read past the cap, for the red line that makes the command a failure.
            if (outcome.replies.size() < MAX_REPLIES) {
                outcome.replies.add(entry.getText());
            } else {
                outcome.repliesDropped++;
            }
            if (entry.isError()) {
                outcome.status = "error";
            } else if (outcome.status == null || "no_reply".equals(outcome.status)) {
                outcome.status = "ok";
            }
        }
        return any;
    }

    /** Why the command's target is not loaded here, or null. Client thread. */
    private static String unloadedTarget(Minecraft mc, String command) {
        BlockPos at = GameJson.blockPosOf(mc.player);
        for (int[] box : CommandTargets.boxes(command, new int[]{at.getX(), at.getY(), at.getZ()})) {
            for (int cx = box[0] >> 4; cx <= box[3] >> 4; cx++) {
                for (int cz = box[2] >> 4; cz <= box[5] >> 4; cz++) {
                    if (!GameJson.isLoaded(mc.world, new BlockPos(cx << 4, 0, cz << 4))) {
                        return "Chunk " + cx + ", " + cz + " (blocks " + (cx << 4) + ", "
                            + (cz << 4) + ") is not loaded on this client; not sent.";
                    }
                }
            }
        }
        return null;
    }

    private static final class Outcome {

        final int index;
        final String command;
        final List<String> replies = new ArrayList<>();
        /** Lines that arrived after {@link #MAX_REPLIES} were kept. */
        int repliesDropped;
        String status;

        Outcome(int index, String command) {
            this.index = index;
            this.command = command;
        }
    }

    // ------------------------------------------------------------------
    // The server's copy of a tile entity
    // ------------------------------------------------------------------

    /** How long to wait for /blockdata's answer. */
    private static final long BLOCKDATA_TIMEOUT_MILLIS = 3000L;

    /** Most of a tag the server sent that would not parse is handed back as 'raw'. */
    private static final int MAX_RAW_TAG_CHARS = 64 * 1024;

    /**
     * Why a read-only tool may not read the server's copy now, or null when it may. The read is a
     * command sent as the player, so it is held to what every tool that sends one is: not during an
     * emergency stop, and not while another agent holds the input exclusively.
     */
    @javax.annotation.Nullable
    static ToolResult serverReadRefusal(ToolContext context) {
        if (com.micatechnologies.minecraft.mcmcp.game.Estop.active()) {
            return ToolResult.error("nbt_source 'server' sends a /blockdata command as the player, which "
                + "an emergency stop refuses. nbt_source 'client' still reads. "
                + com.micatechnologies.minecraft.mcmcp.game.Estop.refusal())
                .withStructured(com.micatechnologies.minecraft.mcmcp.game.Estop.marker());
        }
        long now = System.currentTimeMillis();
        com.micatechnologies.minecraft.mcmcp.mcp.InputClaim claim =
            com.micatechnologies.minecraft.mcmcp.mcp.InputClaim.get();
        String busy = claim.refusalFor(context.getCaller(), now);
        if (busy != null) {
            JsonObject structured = new JsonObject();
            structured.add("busy", claim.busy(now));
            return ToolResult.error("nbt_source 'server' sends a /blockdata command as the player. " + busy)
                .withStructured(structured);
        }
        return null;
    }

    /**
     * The tile entity's tag as the <em>server</em> holds it, read by running
     * {@code /blockdata x y z {}} as the player.
     *
     * <p>Merging an empty tag changes nothing, and vanilla then answers "The data tag did not change:
     * {...}" with the whole tag as the message's argument. Reading that argument from the translated
     * message — rather than scraping the line out of chat — is what makes it structured, and it is
     * one line however long the tag is: the chat window's wrapping is what turned a large tag into
     * hundreds of lines (#32).
     *
     * @return the {@code blockEntity} object for {@code client_get_block}: {@code source}, and
     *         {@code nbt}, {@code present: false} or {@code error}; plus {@code chisel} for a
     *         Chisels &amp; Bits block
     */
    static JsonObject serverBlockEntity(ToolContext context, final BlockPos pos, boolean chiselGrid)
        throws Exception {
        JsonObject json = new JsonObject();
        json.addProperty("source", "server-blockdata");
        ServerTag read = readServerTag(context, pos);
        if (read.error != null) {
            json.addProperty("error", read.error);
            if (read.raw != null) {
                json.addProperty("raw", read.raw);
            }
        } else if (read.tag == null) {
            json.addProperty("present", false);
        } else {
            JsonObject nbt = NbtJson.toJson(read.tag).getAsJsonObject();
            json.add("nbt", nbt);
            GameJson.addChisel(json, nbt, read.tag, chiselGrid);
        }
        return json;
    }

    /** What {@link #readServerTag} found: a tag, no tile entity (all null), or an error. */
    static final class ServerTag {

        NBTTagCompound tag;
        String error;
        /** The server's text when it would not parse. */
        String raw;
    }

    static ServerTag readServerTag(ToolContext context, final BlockPos pos) throws Exception {
        final String command = "/blockdata " + pos.getX() + " " + pos.getY() + " " + pos.getZ()
            + " {}";
        ServerTag result = new ServerTag();
        String refusal = ClientInputTools.chatRefusal(command);
        if (refusal != null) {
            result.error = refusal;
            return result;
        }

        try (ClientChatRecorder.Capture chat = ClientChatRecorder.capture()) {
            boolean client = context.onGameThread(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return ClientInputTools.sendAsPlayer(command);
                }
            });
            if (client) {
                result.error = "The command did not reach the server: a client-side handler took it.";
                return result;
            }

            long deadline = System.currentTimeMillis() + BLOCKDATA_TIMEOUT_MILLIS;
            while (System.currentTimeMillis() < deadline) {
                for (ClientChatRecorder.Entry entry; (entry = chat.poll()) != null; ) {
                    if (!"SYSTEM".equals(entry.getType())) {
                        continue;
                    }
                    String key = entry.getTranslationKey();
                    String[] args = entry.getArguments();
                    if (("commands.blockdata.failed".equals(key)
                        || "commands.blockdata.success".equals(key)) && args.length > 0) {
                        try {
                            result.tag = JsonToNBT.getTagFromJson(args[0]);
                        } catch (NBTException e) {
                            result.error = "The server's tag could not be parsed: " + e.getMessage();
                            result.raw = args[0].length() <= MAX_RAW_TAG_CHARS ? args[0]
                                : args[0].substring(0, MAX_RAW_TAG_CHARS) + "…(+"
                                    + (args[0].length() - MAX_RAW_TAG_CHARS) + " chars)";
                        }
                        return result;
                    }
                    if ("commands.blockdata.notValid".equals(key)) {
                        return result;
                    }
                    if (entry.isError()) {
                        result.error = "/blockdata failed: " + entry.getText();
                        return result;
                    }
                }
                Thread.sleep(POLL_MILLIS * 4);
            }
            result.error = "No answer to " + command + " within " + BLOCKDATA_TIMEOUT_MILLIS + "ms.";
            return result;
        }
    }
}
