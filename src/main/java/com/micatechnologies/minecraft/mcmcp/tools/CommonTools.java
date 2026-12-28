package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.McmcpConstants;
import com.micatechnologies.minecraft.mcmcp.McmcpIdentity;
import com.micatechnologies.minecraft.mcmcp.game.McmcpPaths;
import com.micatechnologies.minecraft.mcmcp.game.McmcpProcess;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.logging.LogCapture;
import com.micatechnologies.minecraft.mcmcp.logging.LogRedaction;
import com.micatechnologies.minecraft.mcmcp.logging.LogRing;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.protocol.McpProtocol;
import java.io.File;
import java.util.List;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModContainer;

/**
 * Tools available on both endpoints, plus the registration entry point for the server-side set.
 *
 * <p>What lands here rather than in a side-specific class is anything that reads MCMCP's own state
 * or the game installation, as opposed to the running world: what the endpoint can do, which mods
 * are loaded, what the log says. All of it works identically on a client and a dedicated server.
 */
public final class CommonTools {

    private CommonTools() {
    }

    public static void register() {
        registerEndpointInfo();
        registerModList();
        registerReadLog();
        registerSetLogLevel();
        RegistryDumpTools.register();
        FileResults.register();
        InboxTools.register();
        PerformanceTools.register();
        GameEventTools.register();

        ServerWorldTools.register();
        ServerBuildTools.register();
        ServerChunkTools.register();
        ServerRegionTools.register();
        ServerWatchTools.register();
        ServerBulkTools.register();
        ServerTileEntityTools.register();
        ServerEntityTools.register();
        ServerEntityNbtTools.register();
        ServerChiselTools.register();
        ServerInteractTools.register();
        ServerItemUseBatch.register();
        ServerAreaTools.register();
        ServerPregenTools.register();
        ServerRegionImportTools.register();
        ServerRegionExportTools.register();
        ServerApplyOps.register();
        ServerTargetTools.register();
        ServerSpaceTools.register();
        ServerComponentTools.register();
        ServerComponentTools.registerBuild();
        ServerPlanTools.register();
        ServerVoidTools.register();
        ServerLightTools.register();
        ServerComponentTools.registerStair();
        ServerTileEntityReloadTools.register();
        ServerWireTools.register();
        ServerChunkRefreshTools.register();
        ServerCameraChunkTools.register();
        ServerCopyTools.register();
        ServerBiomeTools.register();
        ServerBiomeWriteTools.register();
        ServerPlayerLeaseTools.register();
        ServerJobTools.register();
        ServerTestTools.register();
        StorageTools.register();
        ServerPlayerTools.register();
        ServerCommandTools.register();
        ServerLifecycleTools.register();
    }

    /**
     * Reports what this endpoint is and what it is permitted to do.
     *
     * <p>The most valuable tool in the set for a model's first call, and the reason the config's
     * permission switches disable tools with an error rather than by hiding them: a model that can
     * read the permission state up front stops planning around capabilities it does not have,
     * instead of discovering each one through a failed call.
     */
    private static void registerEndpointInfo() {
        McpRegistry.registerTool(McpTool.named("mcmcp_endpoint_info")
            .title("Endpoint info")
            .description("Describe this MCMCP endpoint: which game instance it belongs to, which side "
                + "of the game it runs on, which MCP protocol versions it speaks, and which capability "
                + "groups the operator has enabled or disabled. Call this first — several tool "
                + "families can be turned off in configuration, and this reports which. The instance "
                + "id and name identify which running game you are attached to, and the process id "
                + "and start time identify which running *process*, which is what tells two games "
                + "launched from one directory apart.")
            .schema(JsonSchema.noArguments())
            .readOnly()
            .closedWorld()
            .offGameThread()
            .handler(context -> {
                JsonObject info = new JsonObject();
                info.addProperty("mod", McmcpConstants.MOD_NAME);
                info.addProperty("modVersion", McmcpConstants.MOD_VERSION);
                info.addProperty("minecraftVersion", "1.12.2");
                info.addProperty("side", context.getSide().id());
                info.addProperty("gameAvailable", context.getGameThread().isAvailable());

                // Which game this is. Reported even on a direct HTTP connection, where the caller
                // already knows, because the alternative is a model that can only tell instances
                // apart when it happens to have come through an orchestrator. The secret is not
                // here and must never be: this result goes into a model's context.
                McmcpIdentity identity = McmcpConfig.identity();
                JsonObject instance = new JsonObject();
                instance.addProperty("id", identity.getInstanceId());
                instance.addProperty("name", identity.getInstanceName());
                info.add("instance", instance);

                // Which *process* this is, which the instance id deliberately does not say: the id
                // lives in the config file, so two games launched from one directory share it. When
                // a stale game is still holding the port, these three fields are the only thing in
                // MCMCP's whole surface that tells the two apart -- and 'startedAt' is what makes
                // "this endpoint predates my last build" answerable without a process listing.
                info.add("process", McmcpProcess.toJson());

                JsonArray protocols = new JsonArray();
                for (String version : McpProtocol.supportedVersions()) {
                    protocols.add(version);
                }
                info.add("supportedProtocolVersions", protocols);
                info.addProperty("negotiatedProtocolVersion", context.getSession().getProtocolVersion());

                JsonObject permissions = new JsonObject();
                permissions.addProperty("commands", McmcpConfig.isAllowCommands());
                permissions.addProperty("playerControl", McmcpConfig.isAllowPlayerControl());
                permissions.addProperty("inventoryChanges", McmcpConfig.isAllowInventoryChanges());
                permissions.addProperty("worldEdits", McmcpConfig.isAllowWorldEdits());
                permissions.addProperty("screenshots", McmcpConfig.isAllowScreenshots());
                permissions.addProperty("logAccess", McmcpConfig.isAllowLogAccess());
                permissions.addProperty("chat", McmcpConfig.isAllowChat());
                permissions.addProperty("processControl", McmcpConfig.isAllowProcessControl());
                info.add("permissions", permissions);

                JsonObject limits = new JsonObject();
                limits.addProperty("maxScanRadius", McmcpConfig.getMaxScanRadius());
                limits.addProperty("maxInputTicks", McmcpConfig.getMaxInputTicks());
                limits.addProperty("maxLogLines", McmcpConfig.getMaxLogLines());
                info.add("limits", limits);

                // How this endpoint relates to the companion. On a client: whether the server it is
                // playing on offers one, and why not when it does not. On a server: only whether it is
                // on — who else uses it is not this caller's business.
                if (context.getSide().isClient()) {
                    JsonObject companion = Mcmcp.proxy == null ? null : Mcmcp.proxy.companionStatus();
                    if (companion != null) {
                        info.add("companion", companion);
                    }
                }
                else {
                    JsonObject companion = new JsonObject();
                    companion.addProperty("enabled", McmcpConfig.isCompanionEnabled());
                    info.add("companion", companion);
                }

                return ToolResult.structured(info);
            })
            .build());
    }

    /**
     * Lists loaded mods.
     *
     * <p>Not trivia. On a modded instance, "can I craft this", "why is this block here" and "what
     * does this item do" all depend on which mods are present, and a model that knows the pack can
     * reason about content it has never seen a tool for.
     */
    private static void registerModList() {
        McpRegistry.registerTool(McpTool.named("game_list_mods")
            .title("List loaded mods")
            .description("List every mod loaded in this game instance, with id, name and version. Use "
                + "this to understand what content and mechanics exist in the current modpack.")
            .schema(JsonSchema.noArguments())
            .readOnly()
            .closedWorld()
            .offGameThread()
            .handler(context -> {
                JsonArray mods = new JsonArray();
                for (ModContainer container : Loader.instance().getModList()) {
                    JsonObject mod = new JsonObject();
                    mod.addProperty("id", container.getModId());
                    mod.addProperty("name", container.getName());
                    mod.addProperty("version", container.getDisplayVersion());
                    mods.add(mod);
                }
                JsonObject result = new JsonObject();
                result.addProperty("count", mods.size());
                result.add("mods", mods);
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * Tails the game log.
     *
     * <p>The single most useful debugging tool in the set. A crash, a mod's error message, a failed
     * command and a mixin that did not apply all end up here and nowhere a model could otherwise
     * see them.
     */
    private static void registerReadLog() {
        McpRegistry.registerTool(McpTool.named("game_read_log")
            .title("Read game log")
            .description("Read the tail of the game's log file (logs/latest.log). Use this to diagnose "
                + "errors, confirm that an action had an effect, or read output that never reached the "
                + "chat window. Supports a case-insensitive substring filter, which searches further "
                + "back through the file than an unfiltered read. Rolled logs (logs/2026-11-19-1.log.gz) "
                + "are decompressed, and a filter searches the whole of one; list: true names the files "
                + "in logs/ with their sizes and times, to find the one covering a time. With 'logger', "
                + "reads instead what game_set_log_level captured from that logger, DEBUG lines included.")
            .schema(JsonSchema.object()
                .integer("lines", "How many log lines to return, newest last.", 1, 5000)
                .string("filter", "Case-insensitive substring; only matching lines are returned.")
                .string("file", "Log file name inside the logs/ directory, gzipped or not. Defaults to "
                    + "latest.log. Path separators are rejected.")
                .bool("list", "List the files in logs/ instead, newest first: name, bytes, modified time.")
                .string("logger", "A logger game_set_log_level is capturing (or captured): read its lines "
                    + "from memory, not a file.")
                .integer("since", "With 'logger': the 'next' value a previous read returned, for only the "
                    + "lines after it, oldest first. Without it, the newest lines.")
                .build())
            .readOnly()
            .closedWorld()
            .offGameThread()
            .handler(context -> {
                String denied = context.refusal(Capability.LOG_ACCESS, McmcpConfig.isAllowLogAccess(),
                    "Log access is disabled by permissions.allowLogAccess in the MCMCP config.");
                if (denied != null) {
                    return ToolResult.error(denied);
                }
                // A player reading a server's log through the companion gets it with addresses masked
                // (#195): the log names where every player connected from.
                final boolean masked = context.getPrincipal().isCompanion();

                int lineCount = context.getBoundedInt("lines", 100, 1, McmcpConfig.getMaxLogLines());
                String filter = context.getString("filter", null);
                String logger = context.getString("logger", null);
                if (logger != null && !logger.trim().isEmpty()) {
                    if (masked) {
                        return ToolResult.error("'logger' reads a capture game_set_log_level started, which the "
                            + "companion does not serve. Read the log file: leave 'logger' out.");
                    }
                    return readCaptured(logger.trim(), context.has("since") ? (long) context.getInt("since", 0) : null,
                        lineCount, filter);
                }
                if (context.getBoolean("list", false)) {
                    return listLogs(masked);
                }
                String fileName = context.getString("file", "latest.log");

                // Reject any path syntax outright rather than trying to sanitise it. This tool takes
                // a caller-supplied file name and reads it off disk; "logs/../../.ssh/id_rsa" is the
                // obvious attack and a name-only rule is the version of the check that cannot be
                // subtly wrong.
                if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
                    return ToolResult.error("The 'file' argument must be a plain file name inside the "
                        + "logs directory, with no path separators.");
                }

                File logFile = new File(McmcpPaths.logsDirectory(), fileName);
                if (!logFile.isFile()) {
                    return ToolResult.error("No log file named '" + fileName + "' exists in "
                        + (masked ? "the server's logs directory." : McmcpPaths.logsDirectory().getAbsolutePath())
                        + " list: true names the files there.");
                }

                List<String> lines;
                boolean cutToSize;
                try {
                    // Bounded per line and in all: a log line can be a megabyte of stack trace or packet
                    // dump, and 5,000 of them were returned whole.
                    McmcpPaths.Tail tail = McmcpPaths.tail(logFile, lineCount, filter,
                        masked ? LogRedaction::maskAddresses : null, MAX_LOG_LINE_CHARS, MAX_LOG_TEXT_CHARS,
                        context.getCancellation()::isCancelled);
                    // Thrown here, outside the read: as an IOException it would be reported as a file
                    // that could not be read.
                    context.getCancellation().throwIfCancelled();
                    lines = tail.lines;
                    cutToSize = tail.cutToSize;
                }
                catch (java.io.IOException unreadable) {
                    // Never "0 lines matching" for a file that could not be read: that reads as "it is not
                    // there" when the truth is "it could not be looked at" (#213).
                    return ToolResult.error("Could not read logs/" + logFile.getName() + " as text: "
                        + unreadable.getMessage());
                }

                // Text and nothing else, with the metadata as a header line rather than as structured
                // content. It was once both — the lines as text, and {file, returnedLines, filter}
                // alongside — to avoid paying for every line twice. But a client is entitled to read
                // structuredContent as the whole answer when there is one, and the ones that do
                // showed "returnedLines: 1" and no line. See ToolResult.withStructured.
                //
                // Text rather than the JSON ToolResult.structured would produce: a log excerpt is
                // read as text, and JSON-escaping every line makes it materially harder to read for
                // no gain.
                boolean filtered = filter != null && !filter.isEmpty();
                StringBuilder text = new StringBuilder("# ")
                    .append(masked ? "logs/" + logFile.getName() : logFile.getAbsolutePath())
                    .append(" — ").append(lines.size()).append(lines.size() == 1 ? " line" : " lines");
                if (filtered) {
                    text.append(" matching \"").append(filter).append('"');
                }
                if (masked) {
                    text.append(" · network addresses masked");
                }
                if (cutToSize) {
                    text.append(" · cut to the newest ").append(MAX_LOG_TEXT_CHARS / 1024)
                        .append(" KB: older lines were left out; narrow it with 'filter' or fewer 'lines'");
                }
                if (lines.isEmpty()) {
                    text.append(filtered ? "\n(no lines match)" : "\n(the file is empty)");
                }
                for (String line : lines) {
                    text.append('\n').append(line);
                }
                return ToolResult.text(text.toString());
            })
            .build());
    }

    /** The most of one log line game_read_log returns; the rest is counted in a note on the line. */
    private static final int MAX_LOG_LINE_CHARS = 4096;

    /** The most text one game_read_log call returns; older lines are left out past it. */
    private static final int MAX_LOG_TEXT_CHARS = 256 * 1024;

    /** At most this many files are listed by game_read_log {list: true}; a server keeps months of logs. */
    private static final int MAX_LISTED_LOGS = 200;

    /** game_read_log {list: true}: the logs directory, newest first. */
    private static ToolResult listLogs(boolean masked) {
        File directory = McmcpPaths.logsDirectory();
        List<McmcpPaths.LogFile> files = McmcpPaths.listLogs(directory, MAX_LISTED_LOGS + 1);
        JsonObject result = new JsonObject();
        result.addProperty("directory", masked ? "logs/" : directory.getAbsolutePath());
        JsonArray list = new JsonArray();
        java.text.SimpleDateFormat iso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.ROOT);
        for (int i = 0; i < Math.min(files.size(), MAX_LISTED_LOGS); i++) {
            McmcpPaths.LogFile file = files.get(i);
            JsonObject entry = new JsonObject();
            entry.addProperty("name", file.name);
            entry.addProperty("bytes", file.bytes);
            entry.addProperty("modified", iso.format(new java.util.Date(file.modifiedMillis)));
            if (file.gzip) {
                entry.addProperty("gzip", true);
            }
            list.add(entry);
        }
        result.add("files", list);
        if (files.size() > MAX_LISTED_LOGS) {
            result.addProperty("truncated", "Only the newest " + MAX_LISTED_LOGS + " are listed.");
        }
        result.addProperty("note", "A rolled log (name-N.log.gz) holds what was written up to its modified time, "
            + "after the previous one's. Read one with file: '<name>'.");
        return ToolResult.structured(result);
    }

    /** game_read_log's 'logger' read: a capture's ring, as text, with the cursor in the header. */
    private static ToolResult readCaptured(String logger, Long since, int lineCount, String filter) {
        LogRing ring = LogCapture.ring(logger);
        if (ring == null) {
            return ToolResult.error("Nothing is capturing '" + logger + "'. Call game_set_log_level with logger '"
                + logger + "' and level 'DEBUG' first; lines are kept from then on.");
        }
        LogRing.Page page = ring.read(since, lineCount, filter);
        boolean filtered = filter != null && !filter.isEmpty();
        StringBuilder text = new StringBuilder("# logger ").append(logger).append(" — ").append(page.entries.size())
            .append(page.entries.size() == 1 ? " line" : " lines");
        if (filtered) {
            text.append(" matching \"").append(filter).append('"');
        }
        text.append(" · next: ").append(page.next);
        text.append(LogCapture.isActive(logger) ? " · capturing" : " · capture ended, level put back");
        if (page.missed > 0) {
            text.append(" · ").append(page.missed).append(" earlier lines were overwritten (the ring keeps ")
                .append(LogCapture.RING_LINES).append(')');
        }
        if (page.more) {
            text.append(" · more follow: read again with since ").append(page.next);
        }
        if (page.entries.isEmpty()) {
            text.append(filtered ? "\n(no lines match)" : "\n(no lines yet)");
        }
        for (LogRing.Entry entry : page.entries) {
            String line = entry.format();
            text.append('\n').append(line.length() <= MAX_LOG_LINE_CHARS ? line
                : line.substring(0, MAX_LOG_LINE_CHARS) + "…(+" + (line.length() - MAX_LOG_LINE_CHARS) + " chars)");
        }
        return ToolResult.text(text.toString());
    }

    /**
     * Raises a logger's level for a while and keeps its lines for game_read_log (#136). DEBUG traces
     * (a mod's spoken announcements, a network handshake) never reach latest.log, and the packaged
     * game writes no debug.log, so this is the only way to read them without a restart.
     */
    private static void registerSetLogLevel() {
        McpRegistry.registerTool(McpTool.named("game_set_log_level")
            .title("Capture a logger's output")
            .description("Set a log4j logger (a mod's logger name, e.g. 'rcmc-tts') to DEBUG or another level "
                + "for a while, and keep what it writes in memory for game_read_log {logger}. No restart; "
                + "the level is put back when the time runs out, or now with level 'default'. A capture also "
                + "takes the logger's children ('rcmc' takes 'rcmc.tts'). Lines may also land in the game's "
                + "own log files, depending on its log configuration.")
            .schema(JsonSchema.object()
                .string("logger", "The logger's name, as it appears in [brackets] in the log.")
                .enumeration("level", "The level to set, or 'default' to put it back now.", "TRACE", "DEBUG",
                    "INFO", "WARN", "ERROR", "default")
                .integer("durationSeconds", "How long until the level is put back. Default "
                    + LogCapture.DEFAULT_SECONDS + ".", LogCapture.MIN_SECONDS, LogCapture.MAX_SECONDS)
                .required("logger", "level")
                .build())
            .idempotent()
            .closedWorld()
            .offGameThread()
            .handler(context -> {
                if (!McmcpConfig.isAllowLogAccess()) {
                    return ToolResult.error("Log access is disabled by permissions.allowLogAccess in the "
                        + "MCMCP config.");
                }
                String logger = context.getString("logger", "").trim();
                if (logger.isEmpty()) {
                    return ToolResult.error("Name the logger: 'logger' is its name as the log shows it in "
                        + "brackets, e.g. 'rcmc-tts'. The root logger is not taken.");
                }
                String asked = context.getString("level", "").trim();
                JsonObject json = new JsonObject();
                json.addProperty("logger", logger);
                if ("default".equalsIgnoreCase(asked)) {
                    json.addProperty("restored", LogCapture.stop(logger));
                }
                else {
                    String level = LogCapture.parseLevel(asked);
                    if (level == null) {
                        return ToolResult.error("'level' is TRACE, DEBUG, INFO, WARN, ERROR or 'default'.");
                    }
                    int seconds = context.getBoundedInt("durationSeconds", LogCapture.DEFAULT_SECONDS,
                        LogCapture.MIN_SECONDS, LogCapture.MAX_SECONDS);
                    String refused = LogCapture.start(logger, level, seconds);
                    if (refused != null) {
                        return ToolResult.error(refused);
                    }
                    json.addProperty("level", level);
                    json.addProperty("secondsLeft", seconds);
                    json.addProperty("read", "game_read_log {logger: '" + logger + "'}, then pass back its 'next' "
                        + "as since for only the newer lines.");
                }
                json.add("captures", LogCapture.describe());
                return ToolResult.structured(json);
            })
            .build());
    }
}
