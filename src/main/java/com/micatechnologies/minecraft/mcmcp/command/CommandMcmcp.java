package com.micatechnologies.minecraft.mcmcp.command;

import com.micatechnologies.minecraft.mcmcp.companion.server.CompanionServer;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.McmcpIdentity;
import com.micatechnologies.minecraft.mcmcp.link.LinkActivity;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import com.micatechnologies.minecraft.mcmcp.transport.McpEndpoint;
import com.micatechnologies.minecraft.mcmcp.transport.McpTransport;
import com.micatechnologies.minecraft.mcmcp.transport.ReverseTransport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.annotation.Nullable;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;

/**
 * {@code /mcmcp} — in-game control and diagnostics for the MCP endpoints.
 *
 * <p>Exists because the failure modes of an embedded network service are otherwise invisible from
 * inside the game. "Is it listening?", "did anything connect?", "what is my token?" and "pick up my
 * config edit" all have to be answerable without alt-tabbing to a log file, or the mod is
 * unpleasant to run.
 *
 * <p>{@code token} deliberately requires operator permission and never prints to chat on a shared
 * server — see {@link #handleToken}.
 */
public class CommandMcmcp extends CommandBase {

    private static final List<String> SUBCOMMANDS =
        Arrays.asList("status", "link", "tools", "sessions", "token", "reload", "restart", "stop", "companion", "chunks",
            "estop", "jobs", "kill", "notices", "lease");

    private static final List<String> COMPANION_SUBCOMMANDS =
        Arrays.asList("status", "list", "allow", "revoke", "regions", "on", "off");

    @Override
    public String getName() {
        return "mcmcp";
    }

    @Override
    public String getUsage(ICommandSender sender) {
        return "/mcmcp <status|link|tools|sessions|token|reload|restart|stop|companion|chunks|estop|jobs|kill|notices|lease>";
    }

    /**
     * Operator-only, in full.
     *
     * <p>Every subcommand either reveals the endpoint's address, reveals its token, or restarts it.
     * There is no read-only subset worth opening up on a shared server.
     */
    @Override
    public int getRequiredPermissionLevel() {
        return 2;
    }

    @Override
    public List<String> getTabCompletions(MinecraftServer server, ICommandSender sender, String[] args,
                                          @Nullable BlockPos targetPos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, SUBCOMMANDS);
        }
        if (args.length == 2 && "notices".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, "chat", "actionbar", "summary", "off", "default");
        }
        if (args.length == 2 && "companion".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, COMPANION_SUBCOMMANDS);
        }
        if (args.length == 2 && "lease".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, "hold", "release", "status");
        }
        if (args.length == 3 && "lease".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, server.getOnlinePlayerNames());
        }
        if (args.length == 3 && "companion".equalsIgnoreCase(args[0])
            && ("allow".equalsIgnoreCase(args[1]) || "revoke".equalsIgnoreCase(args[1]))) {
            return getListOfStringsMatchingLastWord(args, server.getOnlinePlayerNames());
        }
        if (args.length == 3 && "companion".equalsIgnoreCase(args[0]) && "regions".equalsIgnoreCase(args[1])) {
            return getListOfStringsMatchingLastWord(args, "allow", "revoke");
        }
        if (args.length == 4 && "companion".equalsIgnoreCase(args[0]) && "regions".equalsIgnoreCase(args[1])) {
            return getListOfStringsMatchingLastWord(args, server.getOnlinePlayerNames());
        }
        return new ArrayList<>();
    }

    @Override
    public void execute(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        if (args.length == 0) {
            throw new WrongUsageException(getUsage(sender));
        }

        switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
            case "status":
                handleStatus(sender);
                break;
            case "link":
                handleLink(sender);
                break;
            case "tools":
                handleTools(sender);
                break;
            case "sessions":
                handleSessions(sender);
                break;
            case "token":
                handleToken(sender);
                break;
            case "companion":
                handleCompanion(server, sender, args);
                break;
            case "chunks":
                handleChunks(sender, args);
                break;
            case "estop":
                handleEstop(sender, args);
                break;
            case "jobs":
                handleJobs(sender, args);
                break;
            case "notices":
                handleNotices(sender, args);
                break;
            case "kill":
                handleKill(sender, args);
                break;
            case "lease":
                handleLease(server, sender, args);
                break;
            case "reload":
                McmcpConfig.reload();
                CompanionServer.accessChanged();
                reply(sender, TextFormatting.GREEN, "MCMCP config reloaded. Network settings take effect "
                    + "on '/mcmcp restart'.");
                break;
            case "restart":
                Mcmcp.restartEndpoints();
                reply(sender, TextFormatting.GREEN, "MCMCP endpoints restarted.");
                handleStatus(sender);
                break;
            case "stop":
                Mcmcp.shutdownEndpoints();
                reply(sender, TextFormatting.YELLOW, "MCMCP endpoints stopped. Use '/mcmcp restart' to "
                    + "bring them back.");
                break;
            default:
                throw new WrongUsageException(getUsage(sender));
        }
    }

    /**
     * Whether this command came from an MCMCP tool call rather than a person. Both checks: a console
     * command runs with a capturing sender, a player's runs as the player itself (#64).
     */
    private static boolean fromToolCall(ICommandSender sender) {
        return sender instanceof com.micatechnologies.minecraft.mcmcp.tools.CapturingCommandSender
            || com.micatechnologies.minecraft.mcmcp.tools.CommandRunner.inToolCall();
    }

    /**
     * {@code /mcmcp notices [chat|actionbar|summary|off|default]}: how this operator sees agent activity
     * notices (#177). Each operator chooses for themselves, so one who wants their chat back can mute
     * the lines without turning them off for everyone. Stored with the player, so it lasts.
     */
    private void handleNotices(ICommandSender sender, String[] args) {
        if (!(sender instanceof net.minecraft.entity.player.EntityPlayerMP)) {
            reply(sender, TextFormatting.RED, "Notices are chosen per player; run this in game. The default "
                + "for everyone is companion.notifyMode in the MCMCP config.");
            return;
        }
        net.minecraft.entity.player.EntityPlayerMP player = (net.minecraft.entity.player.EntityPlayerMP) sender;
        if (args.length < 2) {
            String mine = CompanionServer.noticeModeOf(player);
            reply(sender, TextFormatting.GRAY, "Agent notices for you: " + mine
                + (CompanionServer.hasOwnNoticeMode(player) ? "" : " (the server's default)")
                + ". /mcmcp notices chat|actionbar|summary|off|default");
            return;
        }
        String wanted = args[1].toLowerCase(java.util.Locale.ROOT);
        if (!CompanionServer.setNoticeMode(player, wanted)) {
            reply(sender, TextFormatting.RED, "Use chat, actionbar, summary, off or default.");
            return;
        }
        reply(sender, TextFormatting.GREEN, "Agent notices for you: " + CompanionServer.noticeModeOf(player) + ".");
    }

    /**
     * {@code /mcmcp companion status|list|allow <player>|revoke <player>|regions allow|revoke <player>|on|off}.
     *
     * <p>Changing who may use the companion is refused when the command arrives through an MCMCP tool
     * call. An agent with command access, running as an operator, could otherwise widen its own reach or
     * hand access to another player — the same reason the orchestrator keeps approvals out of its
     * tools. These are for a person at the console or in the game.
     */
    private void handleCompanion(MinecraftServer server, ICommandSender sender, String[] args)
        throws CommandException {
        String sub = args.length < 2 ? "status" : args[1].toLowerCase(java.util.Locale.ROOT);
        // "regions" with no allow|revoke after it is refused too: it is a change, or a mistyped one.
        boolean changes = "allow".equals(sub) || "revoke".equals(sub) || "on".equals(sub) || "off".equals(sub)
            || "regions".equals(sub);
        if (changes && fromToolCall(sender)) {
            // Thrown, so the tool call that ran it is reported as failed.
            throw new CommandException("Changing who may use the MCMCP companion is for a person at "
                + "the console or in the game, not for a tool call.");
        }
        if (changes && !sender.canUseCommand(3, getName())) {
            reply(sender, TextFormatting.RED, "Changing the MCMCP companion needs operator level 3.");
            return;
        }
        switch (sub) {
            case "status":
            case "list": {
                com.google.gson.JsonObject status = CompanionServer.status();
                reply(sender, TextFormatting.AQUA, "MCMCP companion: " + (McmcpConfig.isCompanionEnabled() ? "on" : "off"));
                List<String> allowed = McmcpConfig.getCompanionAllowedPlayers();
                reply(sender, TextFormatting.WHITE, "  Allowed (" + allowed.size() + "): "
                    + (allowed.isEmpty() ? "nobody" : describeAllowed(server, allowed)));
                for (com.google.gson.JsonElement entry : status.getAsJsonArray("players")) {
                    com.google.gson.JsonObject player = entry.getAsJsonObject();
                    reply(sender, TextFormatting.GRAY, "  " + player.get("player").getAsString() + ": "
                        + player.get("classes") + ", " + player.get("sessions").getAsInt() + " session(s), "
                        + player.get("runningCalls").getAsInt() + " running");
                }
                List<String> regionHolders = McmcpConfig.getCompanionRegionPlayers();
                reply(sender, TextFormatting.WHITE, "  Whole-chunk (regions) via this list (" + regionHolders.size()
                    + "): " + (regionHolders.isEmpty() ? "nobody" : describeAllowed(server, regionHolders))
                    + " (a permission mod may grant it as well; a connected player's classes are listed above)");
                break;
            }
            case "regions": {
                String action = args.length < 3 ? "" : args[2].toLowerCase(java.util.Locale.ROOT);
                if (args.length < 4 || !("allow".equals(action) || "revoke".equals(action))) {
                    throw new WrongUsageException("/mcmcp companion regions <allow|revoke> <player>");
                }
                String id = resolvePlayer(server, args[3]);
                List<String> holders = new ArrayList<>(McmcpConfig.getCompanionRegionPlayers());
                boolean present = holders.removeIf(entry -> entry.trim().equalsIgnoreCase(id)
                    || entry.trim().equalsIgnoreCase(args[3]));
                if ("allow".equals(action)) {
                    holders.add(id);
                }
                McmcpConfig.setCompanionRegionPlayers(holders);
                CompanionServer.accessChanged();
                if ("allow".equals(action)) {
                    reply(sender, TextFormatting.GREEN, args[3] + " may replace, export and regenerate whole chunks "
                        + "through the MCMCP companion"
                        + (McmcpConfig.getCompanionAllowedPlayers().isEmpty() ? ", once they are allowed too "
                        + "(/mcmcp companion allow " + args[3] + ")." : "."));
                }
                else {
                    reply(sender, present ? TextFormatting.GREEN : TextFormatting.GRAY, present
                        ? args[3] + " may no longer replace, export or regenerate whole chunks through the MCMCP "
                        + "companion (unless a permission mod grants it)."
                        : args[3] + " was not on the companion regions list.");
                }
                break;
            }
            case "allow":
            case "revoke": {
                if (args.length < 3) {
                    throw new WrongUsageException("/mcmcp companion " + sub + " <player>");
                }
                String id = resolvePlayer(server, args[2]);
                List<String> allowed = new ArrayList<>(McmcpConfig.getCompanionAllowedPlayers());
                boolean present = allowed.removeIf(entry -> entry.trim().equalsIgnoreCase(id)
                    || entry.trim().equalsIgnoreCase(args[2]));
                if ("allow".equals(sub)) {
                    allowed.add(id);
                }
                McmcpConfig.setCompanionAllowedPlayers(allowed);
                CompanionServer.accessChanged();
                if ("allow".equals(sub)) {
                    reply(sender, TextFormatting.GREEN, args[2] + " may use the MCMCP companion"
                        + (McmcpConfig.isCompanionEnabled() ? "." : ", once it is turned on (/mcmcp companion on)."));
                }
                else {
                    reply(sender, present ? TextFormatting.GREEN : TextFormatting.GRAY, present
                        ? args[2] + " may no longer use the MCMCP companion; anything they had running was stopped."
                        : args[2] + " was not on the companion allowlist.");
                }
                break;
            }
            case "on":
            case "off":
                McmcpConfig.setCompanionEnabled("on".equals(sub));
                CompanionServer.accessChanged();
                reply(sender, TextFormatting.GREEN, "MCMCP companion turned " + sub + ".");
                break;
            default:
                throw new WrongUsageException("/mcmcp companion <status|list|allow|revoke|regions|on|off>");
        }
    }

    /**
     * {@code /mcmcp estop [reason]}, {@code /mcmcp estop reset}, {@code /mcmcp estop status}.
     *
     * <p>Setting the stop works from anywhere, a tool call included. Lifting it is for a person: an
     * agent able to run commands as an operator must not be able to undo its own stop.
     */
    private void handleEstop(ICommandSender sender, String[] args) throws CommandException {
        String sub = args.length < 2 ? "" : args[1].toLowerCase(java.util.Locale.ROOT);
        if ("reset".equals(sub) || "lift".equals(sub)) {
            if (fromToolCall(sender)) {
                throw new CommandException("Lifting the MCMCP emergency stop is for a person at the console "
                    + "or in the game, not for a tool call.");
            }
            if (com.micatechnologies.minecraft.mcmcp.game.Estop.lift()) {
                Mcmcp.LOGGER.warn("MCMCP emergency stop lifted by " + sender.getName() + ".");
                reply(sender, TextFormatting.GREEN, "MCMCP emergency stop lifted. Jobs it paused stay paused: "
                    + "/mcmcp jobs resume <id|all>.");
            }
            else {
                reply(sender, TextFormatting.GRAY, "MCMCP is not emergency-stopped.");
            }
            return;
        }
        if ("status".equals(sub)) {
            handleEstopStatus(sender);
            return;
        }
        String reason = args.length < 2 ? "" : String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        if (com.micatechnologies.minecraft.mcmcp.game.Estop.active()) {
            reply(sender, TextFormatting.YELLOW, com.micatechnologies.minecraft.mcmcp.game.Estop.refusal());
            return;
        }
        com.micatechnologies.minecraft.mcmcp.game.Estop.set(sender.getName(), reason);
        Mcmcp.LOGGER.warn("MCMCP EMERGENCY STOP by " + sender.getName() + ": " + reason);
        reply(sender, TextFormatting.RED, "MCMCP emergency-stopped. Writes are refused, jobs paused, clients told. "
            + "'/mcmcp estop status' shows what was running; '/mcmcp estop reset' lifts it.");
        handleEstopStatus(sender);
    }

    /** What MCMCP is doing on this server and for whom: the stop, running calls, jobs, sessions. */
    private void handleEstopStatus(ICommandSender sender) {
        com.micatechnologies.minecraft.mcmcp.game.Estop.Stop stop = com.micatechnologies.minecraft.mcmcp.game.Estop.current();
        reply(sender, stop == null ? TextFormatting.GREEN : TextFormatting.RED, stop == null
            ? "MCMCP is not emergency-stopped."
            : "MCMCP is emergency-stopped by " + stop.by + " (" + stop.reason + ").");
        List<com.micatechnologies.minecraft.mcmcp.mcp.ToolActivity.RunningCall> calls =
            com.micatechnologies.minecraft.mcmcp.mcp.ToolActivity.running();
        reply(sender, TextFormatting.AQUA, "Running calls (" + calls.size() + "):");
        for (com.micatechnologies.minecraft.mcmcp.mcp.ToolActivity.RunningCall call : calls) {
            reply(sender, TextFormatting.GRAY, "  " + call.getTool() + " by " + call.getWho() + ", "
                + (System.currentTimeMillis() - call.getStartedMillis()) / 1000L + " s"
                + (call.getSessionId() == null ? "" : ", session " + call.getSessionId()));
        }
        handleJobs(sender, new String[] {"jobs", "list"});
        handleSessions(sender);
        reply(sender, TextFormatting.GRAY, "Stop one with /mcmcp kill session <id> | player <name>, or /mcmcp jobs kill <id>.");
    }

    /** {@code /mcmcp jobs [list|pause|resume|kill] [id|all]}. */
    private void handleJobs(ICommandSender sender, String[] args) {
        String sub = args.length < 2 ? "list" : args[1].toLowerCase(java.util.Locale.ROOT);
        List<com.micatechnologies.minecraft.mcmcp.jobs.Job> jobs = com.micatechnologies.minecraft.mcmcp.jobs.JobManager.jobs();
        if ("list".equals(sub)) {
            reply(sender, TextFormatting.AQUA, "MCMCP jobs (" + jobs.size() + "):");
            for (com.micatechnologies.minecraft.mcmcp.jobs.Job job : jobs) {
                com.google.gson.JsonObject status = job.toJson(false);
                reply(sender, TextFormatting.GRAY, "  " + job.id + " " + job.kind + (job.label == null ? "" : " '" + job.label + "'")
                    + " by " + job.owner + ": " + job.state().id() + ", " + status.get("percent").getAsString() + "%"
                    + (status.has("pausedBy") ? " (paused by " + status.get("pausedBy") + ")" : ""));
            }
            return;
        }
        if (args.length < 3) {
            reply(sender, TextFormatting.RED, "/mcmcp jobs " + sub + " <id|all>");
            return;
        }
        if ("resume".equals(sub) && com.micatechnologies.minecraft.mcmcp.game.Estop.active()) {
            reply(sender, TextFormatting.RED, "Lift the emergency stop first: /mcmcp estop reset.");
            return;
        }
        int done = 0;
        for (com.micatechnologies.minecraft.mcmcp.jobs.Job job : jobs) {
            if (!"all".equalsIgnoreCase(args[2]) && !job.id.equals(args[2])) {
                continue;
            }
            boolean ok;
            switch (sub) {
                case "pause":
                    ok = job.pause(com.micatechnologies.minecraft.mcmcp.jobs.Job.Hold.OPERATOR);
                    break;
                case "resume":
                    job.resume(com.micatechnologies.minecraft.mcmcp.jobs.Job.Hold.OWNER);
                    job.resume(com.micatechnologies.minecraft.mcmcp.jobs.Job.Hold.ESTOP);
                    ok = job.resume(com.micatechnologies.minecraft.mcmcp.jobs.Job.Hold.OPERATOR);
                    break;
                case "kill":
                case "cancel":
                    ok = job.cancel();
                    break;
                default:
                    reply(sender, TextFormatting.RED, "/mcmcp jobs <list|pause|resume|kill> <id|all>");
                    return;
            }
            if (ok) {
                done++;
            }
        }
        reply(sender, done > 0 ? TextFormatting.GREEN : TextFormatting.GRAY, sub + ": " + done + " job(s).");
    }

    /** {@code /mcmcp kill session <id>} closes one MCP session; {@code kill player <name>} a player's companion. */
    /**
     * {@code /mcmcp lease hold <player> [minutes] [reason]|release <player>|status <player>}: a person
     * takes a player away from the agents for a while, as an agent takes a lease. No agent can take it
     * over, not even with force, and an agent cannot take or end one through a tool call.
     */
    private void handleLease(MinecraftServer server, ICommandSender sender, String[] args) throws CommandException {
        String sub = args.length < 2 ? "status" : args[1].toLowerCase(java.util.Locale.ROOT);
        String player = args.length < 3
            ? (sender instanceof EntityPlayer ? sender.getName() : "")
            : args[2];
        if (player.isEmpty()) {
            reply(sender, TextFormatting.RED, "/mcmcp lease hold <player> [minutes] [reason] | release <player> | "
                + "status <player>");
            return;
        }
        if (("hold".equals(sub) || "release".equals(sub)) && fromToolCall(sender)) {
            throw new CommandException("Holding or ending a lease as a person is for a person at the console "
                + "or in the game, not for a tool call. Agents use server_player_lease.");
        }
        switch (sub) {
            case "hold": {
                int minutes = 60;
                int reasonFrom = 3;
                if (args.length > 3) {
                    try {
                        minutes = Integer.parseInt(args[3]);
                        reasonFrom = 4;
                    }
                    catch (NumberFormatException e) {
                        // No number: the rest is the reason.
                    }
                }
                minutes = Math.max(1, Math.min(24 * 60, minutes));
                String reason = args.length > reasonFrom
                    ? String.join(" ", Arrays.copyOfRange(args, reasonFrom, args.length)) : "";
                reply(sender, TextFormatting.GREEN, com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools
                    .personHold(server, player, sender.getName(), minutes, reason));
                break;
            }
            case "release":
                reply(sender, TextFormatting.GREEN, com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools
                    .personRelease(server, player, sender.getName()));
                break;
            case "status": {
                com.google.gson.JsonObject status = com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools
                    .personStatus(server, player);
                if (!status.get("leased").getAsBoolean()) {
                    reply(sender, TextFormatting.GRAY, "Nobody holds " + player + "'s lease ("
                        + status.get("waiting").getAsInt() + " waiting).");
                    break;
                }
                reply(sender, TextFormatting.AQUA, player + " is leased by " + status.get("holder").getAsString()
                    + (status.has("purpose") ? " (" + status.get("purpose").getAsString() + ")" : "")
                    + " for " + status.get("heldForSeconds").getAsLong() + " s so far, "
                    + status.get("secondsLeft").getAsInt() + " s left; " + status.get("waiting").getAsInt()
                    + " waiting.");
                break;
            }
            default:
                reply(sender, TextFormatting.RED, "/mcmcp lease hold <player> [minutes] [reason] | release <player> | "
                    + "status <player>");
        }
    }

    private void handleKill(ICommandSender sender, String[] args) {
        if (args.length < 3) {
            reply(sender, TextFormatting.RED, "/mcmcp kill <session <id>|player <name>>");
            return;
        }
        if ("player".equalsIgnoreCase(args[1])) {
            boolean closed = CompanionServer.closeSessions(args[2]);
            reply(sender, closed ? TextFormatting.GREEN : TextFormatting.GRAY, closed
                ? "Closed " + args[2] + "'s companion sessions; their calls are cancelled. They reconnect on their "
                    + "next call unless their access is revoked (/mcmcp companion revoke)."
                : args[2] + " has no companion sessions.");
            return;
        }
        if ("session".equalsIgnoreCase(args[1])) {
            for (McpEndpoint endpoint : Mcmcp.allEndpoints()) {
                if (endpoint.getSessions().get(args[2]) != null) {
                    endpoint.getSessions().remove(args[2]);
                    reply(sender, TextFormatting.GREEN, "Closed session " + args[2] + " on the " + endpoint.getSide().id()
                        + " endpoint; its calls are cancelled.");
                    return;
                }
            }
            reply(sender, TextFormatting.GRAY, "No session " + args[2] + ".");
            return;
        }
        reply(sender, TextFormatting.RED, "/mcmcp kill <session <id>|player <name>>");
    }

    /**
     * {@code /mcmcp chunks [release <id>|all]}: what MCMCP holds loaded, how the server is doing, and a
     * way for an operator to give any of it back.
     */
    private void handleChunks(ICommandSender sender, String[] args) {
        if (args.length >= 3 && "release".equalsIgnoreCase(args[1])) {
            if ("all".equalsIgnoreCase(args[2])) {
                com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.releaseAll("an operator ran /mcmcp chunks release all");
                reply(sender, TextFormatting.GREEN, "Released every chunk MCMCP held.");
            }
            else {
                com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.release(args[2], "an operator ran /mcmcp chunks release");
                reply(sender, TextFormatting.GREEN, "Released " + args[2] + ".");
            }
            return;
        }
        com.google.gson.JsonObject status = com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.status(null);
        reply(sender, TextFormatting.AQUA, "MCMCP chunk loading: " + status.get("state").getAsString()
            + " (mean tick " + status.get("meanTickMs").getAsDouble() + " ms, heap after GC "
            + status.get("heapPercentAfterGc").getAsLong() + "%)");
        reply(sender, TextFormatting.WHITE, "  Holding " + status.get("heldChunks").getAsInt() + " of "
            + status.get("maxHeldChunks").getAsInt() + " chunks; " + status.get("loadsLastMinute").getAsInt()
            + " loads in the last minute; " + status.get("waitingRequests").getAsInt() + " waiting");
        if (status.get("lingeringChunks").getAsInt() > 0) {
            reply(sender, TextFormatting.WHITE, "  " + status.get("lingeringChunks").getAsInt() + " of at most "
                + status.get("maxLingeringChunks").getAsInt() + " camera chunks still loaded after use, for up to "
                + status.get("lingeringSecondsLeft").getAsLong() + " s more (chunks.lingerMaxChunks; "
                + "/mcmcp chunks release all unloads them)");
        }
        for (com.google.gson.JsonElement entry : status.getAsJsonArray("holds")) {
            com.google.gson.JsonObject hold = entry.getAsJsonObject();
            reply(sender, TextFormatting.GRAY, "  " + hold.get("id").getAsString() + ": "
                + hold.get("chunks").getAsInt() + " chunks in dim " + hold.get("dimension").getAsInt() + " for "
                + (hold.has("ownerLabel") ? hold.get("ownerLabel").getAsString() : hold.get("owner").getAsString())
                + ", " + hold.get("expiresInSeconds").getAsLong() + " s left");
        }
    }

    /** A player's UUID from the online list or the profile cache, or the name as given when unknown. */
    private static String resolvePlayer(MinecraftServer server, String name) {
        net.minecraft.entity.player.EntityPlayerMP online = server.getPlayerList().getPlayerByUsername(name);
        if (online != null) {
            return online.getUniqueID().toString();
        }
        com.mojang.authlib.GameProfile profile = server.getPlayerProfileCache().getGameProfileForUsername(name);
        return profile != null && profile.getId() != null ? profile.getId().toString() : name;
    }

    /** The allowlist with names where the profile cache knows them. */
    private static String describeAllowed(MinecraftServer server, List<String> allowed) {
        List<String> names = new ArrayList<>();
        for (String entry : allowed) {
            String name = entry;
            try {
                com.mojang.authlib.GameProfile profile = server.getPlayerProfileCache()
                    .getProfileByUUID(java.util.UUID.fromString(entry.trim()));
                if (profile != null && profile.getName() != null) {
                    name = profile.getName();
                }
            }
            catch (IllegalArgumentException notAUuid) {
                // A name not yet resolved; shown as it is.
            }
            names.add(name);
        }
        return String.join(", ", names);
    }

    private void handleStatus(ICommandSender sender) {
        // Identity first, and shown even when nothing is running. With several games open at once it
        // is the only thing that says which one is answering, and "which instance am I looking at"
        // has to be answerable before any of the rest means anything.
        McmcpIdentity identity = McmcpConfig.identity();
        reply(sender, TextFormatting.AQUA, "MCMCP instance: " + identity.getInstanceName()
            + " (" + identity.getInstanceId() + ")");

        // A dedicated server in companion mode runs no endpoint at all, and that is the point; say
        // what it does run before the endpoint list says "nothing".
        net.minecraft.server.MinecraftServer server = sender.getServer();
        if (server != null && server.isDedicatedServer()) {
            com.google.gson.JsonObject companion = CompanionServer.status();
            int allowed = companion.get("allowedPlayers").getAsInt();
            int connected = companion.getAsJsonArray("players").size();
            reply(sender, McmcpConfig.isCompanionEnabled() ? TextFormatting.GREEN : TextFormatting.GRAY,
                "Companion: " + (McmcpConfig.isCompanionEnabled()
                    ? "on, " + allowed + " allowed, " + connected + " connected"
                    : "off"));
        }

        List<McpEndpoint> endpoints = Mcmcp.allEndpoints();
        if (endpoints.isEmpty()) {
            reply(sender, server != null && server.isDedicatedServer() ? TextFormatting.GRAY : TextFormatting.RED,
                "No MCMCP endpoint is running.");
            reply(sender, TextFormatting.GRAY, "Client endpoint enabled: "
                + McmcpConfig.isClientEndpointEnabled() + ", server endpoint enabled: "
                + McmcpConfig.isServerEndpointEnabled() + ". Check the game log for bind errors.");
            return;
        }

        for (McpEndpoint endpoint : endpoints) {
            reply(sender, TextFormatting.WHITE, "  " + endpoint.getSide().id() + " — "
                + endpoint.getSessions().count() + " session(s), "
                + McpRegistry.tools(endpoint.getSide()).size() + " tool(s)");

            // Per transport, because "the endpoint is up" is no longer one fact. An instance whose
            // port was taken but whose orchestrator link is fine is a working instance; one whose
            // port is fine but whose link is down is a different problem entirely.
            for (McpTransport transport : endpoint.transports()) {
                boolean up = transport.isRunning();
                String detail = transport instanceof ReverseTransport
                    ? ((ReverseTransport) transport).describeState()
                    : (up ? "listening" : "not running");
                reply(sender, up ? TextFormatting.GREEN : TextFormatting.GRAY,
                    "    " + transport.describeKind() + " " + transport.describeTarget()
                        + " — " + detail);
            }

            if (!endpoint.getSettings().isRequireAuth()) {
                reply(sender, TextFormatting.RED, "    HTTP authentication is DISABLED.");
            }
            if (endpoint.getSettings().isExposedBeyondLoopback()) {
                reply(sender, TextFormatting.RED, "    Bound beyond loopback and reachable from the "
                    + "network.");
            }
        }
    }

    /**
     * Reports the orchestrator link in detail.
     *
     * <p>Separate from {@code status} because the answers point in different directions and someone
     * chasing one is not chasing the other. "Nothing is listening" wants the app started; "waiting
     * to be approved" wants a dialog clicked; "the secret does not match" will never fix itself and
     * wants the instance approved again.
     */
    private void handleLink(ICommandSender sender) {
        McmcpIdentity identity = McmcpConfig.identity();
        reply(sender, TextFormatting.AQUA, "MCMCP orchestrator link for " + identity.getInstanceName()
            + " (" + identity.getInstanceId() + "):");

        if (!McmcpConfig.isOrchestratorLinkEnabled()) {
            reply(sender, TextFormatting.GRAY, "  Disabled. Set "
                + "orchestrator.enableOrchestratorLink=true in config/mcmcp.cfg, then '/mcmcp restart'.");
            return;
        }

        boolean found = false;
        for (McpEndpoint endpoint : Mcmcp.allEndpoints()) {
            for (McpTransport transport : endpoint.transports()) {
                if (!(transport instanceof ReverseTransport)) {
                    continue;
                }
                found = true;
                ReverseTransport link = (ReverseTransport) transport;
                reply(sender, link.getState().isConnected() ? TextFormatting.GREEN : TextFormatting.YELLOW,
                    "  " + endpoint.getSide().id() + " -> " + link.describeTarget()
                        + ": " + link.describeState());
                String assigned = link.getAssignedName();
                if (assigned != null) {
                    reply(sender, TextFormatting.GRAY, "    Named as " + assigned
                        + " in the orchestrator.");
                }
            }
        }
        if (!found) {
            reply(sender, TextFormatting.RED, "  Enabled in the config, but no link is running. "
                + "Try '/mcmcp restart', and check the game log.");
        }
        LinkActivity.Task task = LinkActivity.current();
        reply(sender, TextFormatting.GRAY, task == null
            ? "  No task from the orchestrator."
            : "  Agent's task: " + task);
    }

    private void handleTools(ICommandSender sender) {
        List<McpEndpoint> endpoints = Mcmcp.allEndpoints();
        if (endpoints.isEmpty()) {
            reply(sender, TextFormatting.RED, "No MCMCP endpoint is running.");
            return;
        }
        for (McpEndpoint endpoint : endpoints) {
            reply(sender, TextFormatting.AQUA, endpoint.getSide().id() + " endpoint tools:");
            for (com.micatechnologies.minecraft.mcmcp.mcp.McpTool tool
                : McpRegistry.tools(endpoint.getSide())) {
                reply(sender, TextFormatting.GRAY, "  " + tool.getName());
            }
        }
    }

    private void handleSessions(ICommandSender sender) {
        List<McpEndpoint> endpoints = Mcmcp.allEndpoints();
        if (endpoints.isEmpty()) {
            reply(sender, TextFormatting.RED, "No MCMCP endpoint is running.");
            return;
        }
        for (McpEndpoint endpoint : endpoints) {
            reply(sender, TextFormatting.AQUA, endpoint.getSide().id() + " endpoint sessions:");
            if (endpoint.getSessions().count() == 0) {
                reply(sender, TextFormatting.GRAY, "  (none connected)");
                continue;
            }
            for (McpSession session : endpoint.getSessions().all()) {
                long ageSeconds = (System.currentTimeMillis() - session.getCreatedAtMillis()) / 1000L;
                reply(sender, TextFormatting.GRAY, "  " + session.describeClient()
                    + " — protocol " + session.getProtocolVersion()
                    + ", up " + ageSeconds + "s"
                    + ", " + session.getSubscriptions().size() + " subscription(s)"
                    + (session.isInitialized() ? "" : ", NOT INITIALIZED"));
            }
        }
    }

    /**
     * Shows the bearer token.
     *
     * <p>Never printed into chat text that could be seen by anyone else: on a dedicated server the
     * token is only revealed to a player who runs the command themselves, and it is delivered as a
     * click-to-copy component so it does not sit in chat history. Console senders get it plainly —
     * a console operator already has the config file.
     */
    private void handleToken(ICommandSender sender) {
        if (!McmcpConfig.isAllowCommands() && sender instanceof EntityPlayer) {
            // Not a security control, a consistency one: if command tools are off the operator is
            // running a locked-down instance, and the token still lives in config/mcmcp.cfg.
            reply(sender, TextFormatting.YELLOW, "Command tools are disabled; read the token from "
                + "config/mcmcp.cfg.");
            return;
        }

        String token = McmcpConfig.getAuthToken();
        if (token.isEmpty()) {
            reply(sender, TextFormatting.YELLOW, "Authentication is disabled, so there is no token. "
                + "Any process that can reach the endpoint can control this game.");
            return;
        }

        if (sender instanceof EntityPlayer) {
            TextComponentString message = new TextComponentString("[MCMCP] Click to copy your API token");
            message.getStyle()
                .setColor(TextFormatting.AQUA)
                .setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, token))
                .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                    new TextComponentString("Puts the token in your chat box. Anyone holding it can "
                        + "control your game — do not paste it into chat.")));
            sender.sendMessage(message);
        }
        else {
            reply(sender, TextFormatting.AQUA, "MCMCP token: " + token);
        }
    }

    private static void reply(ICommandSender sender, TextFormatting colour, String message) {
        TextComponentString component = new TextComponentString(message);
        component.getStyle().setColor(colour);
        sender.sendMessage(component);
    }
}
