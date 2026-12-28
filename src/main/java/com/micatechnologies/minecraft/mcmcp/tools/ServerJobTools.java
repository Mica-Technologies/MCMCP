package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionPolicy;
import com.micatechnologies.minecraft.mcmcp.game.Estop;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.jobs.Job;
import com.micatechnologies.minecraft.mcmcp.jobs.JobManager;
import com.micatechnologies.minecraft.mcmcp.jobs.JobPace;
import com.micatechnologies.minecraft.mcmcp.jobs.JobParts;
import com.micatechnologies.minecraft.mcmcp.json.ArgumentNames;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolActivity;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import javax.annotation.Nullable;

/**
 * Background jobs (#73) and the emergency stop's agent-facing half.
 *
 * <p>A companion caller sees and controls only their own jobs; the endpoint sees all. Submitting checks
 * the caller's access to the tool the job will run, since the parts call it directly rather than
 * through the companion's filter.
 */
public final class ServerJobTools {

    /** Longest one status call waits; a client gives up on a call that says nothing for much longer. */
    static final int MAX_WAIT_SECONDS = 120;

    private ServerJobTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_job_submit")
            .title("Start a background job")
            .description("Start a long write or read as a background job and return its id at once: kind "
                + "'apply_ops' (server_apply_ops' arguments; any length), 'set_blocks' (server_set_blocks' "
                + "arguments; cells, blocks or a fill of any size), 'get_blocks' (server_get_blocks' arguments "
                + "over a box of any size; results come back as pages), 'find_blocks' and 'count_blocks' (those "
                + "tools' box arguments over an area of any width, with load: true; a page per 256 x 256 "
                + "blocks), 'surface' (server_get_blocks' box and 'ignore' for a surface read of any size; a page "
                + "per 256 x 256 columns, and the whole merged into one file named in the status's result.path), "
                + "'relight', 'test' (server_run_test's "
                + "arguments; its verdict is in server_job_status), or 'pregen' (server_pregen_chunks' "
                + "arguments over an area of any size; submit it again to resume), 'plan_view' (server_plan_view's "
                + "arguments, for a plan too wide to draw in one call; the image goes to the file named in the "
                + "status's result.path), 'build' (server_build's spec of any "
                + "size, expanded on submit and replayed as ops), 'import_regions' (server_import_regions' "
                + "arguments with 'regions' [[rx, rz], ...], or every region file of the source when left out; a "
                + "part a region, all sharing one backup), 'export_regions' (server_export_regions' arguments of "
                + "any size; a part a region) or 'regen_chunks' (server_regen_chunks' arguments of any size). "
                + "The server splits it into "
                + "ordinary calls and works through them at its own pace, pausing while it struggles. Poll "
                + "server_job_status; the job survives your script or client restarting, and its chunk holds are "
                + "its own.")
            .schema(JsonSchema.object()
                .enumeration("kind", "What to run.", "apply_ops", "set_blocks", "get_blocks", "find_blocks",
                    "count_blocks", "surface", "relight", "test", "pregen", "plan_view", "build", "import_regions",
                    "export_regions", "regen_chunks")
                .property("args", Json.obj("type", "object"))
                .string("label", "A name to know it by in lists and the orchestrator.")
                .integer("waitForSlot", "Seconds to wait for a free job slot (4 per agent, 8 per player, 16 per "
                    + "server) instead of being refused. Default 0.", 0, MAX_WAIT_SECONDS)
                .property("pace", JsonSchema.object()
                    .number("minTps", "The job waits while the server's TPS is below this.", 1.0D, JobPace.MAX_FLOOR)
                    .number("aloneMinTps", "A lower floor for while nobody is online but ignorePlayers.", 1.0D,
                        JobPace.MAX_FLOOR)
                    .stringArray("ignorePlayers", "Players who do not count as online for aloneMinTps, such as the "
                        + "one you drive.")
                    .required("minTps")
                    .describe("Run gently: writes start small, grow while the TPS holds and halve when it drops. "
                        + "Status shows the floor in force and what it waits for. Health limits still apply on top.")
                    .build())
                .required("kind", "args")
                .build())
            .serverOnly()
            .destructive()
            .offGameThread()
            .handler(ServerJobTools::submit)
            .build());

        McpRegistry.registerTool(McpTool.named("server_job_status")
            .title("Read a job's status")
            .description("A background job's state (queued, running, paused, done, failed, cancelled, "
                + "interrupted), parts done of parts, percent, eta, totals summed over its parts, and for an "
                + "op replay 'lastOp', the last op finished: resume an interrupted job from lastOp + 1. A "
                + "get_blocks, find_blocks, count_blocks or surface job's results are pages: pass 'page' to read one. "
                + "budgetWaitMs is how long it has waited for the write budget, which is pacing and no "
                + "fault. 'wait' holds the call until "
                + "the job's state changes (it finishes, fails, pauses...) or that many seconds pass: one "
                + "call instead of a poll per few seconds.")
            .schema(JsonSchema.object()
                .string("id", "The job id.")
                .integer("page", "A page of a read job's results to return, from 0.", 0, 1_000_000)
                .integer("wait", "Seconds to wait for the job's state to change before answering. Default 0.",
                    0, MAX_WAIT_SECONDS)
                .required("id")
                .build())
            .serverOnly()
            .readOnly()
            .offGameThread()
            .handler(ServerJobTools::status)
            .build());

        McpRegistry.registerTool(McpTool.named("server_job_list")
            .title("List jobs")
            .description("Your background jobs, newest last, with each one's state and progress. Jobs are kept "
                + "30 minutes after they end, and interrupted ones a day. 'calls' lists your tool calls still "
                + "running on the server (ids call-N), including ones your client stopped waiting for: cancel "
                + "one with server_job_cancel to free its chunk holds.")
            .schema(JsonSchema.object().build())
            .serverOnly()
            .readOnly()
            .offGameThread()
            .handler(ServerJobTools::list)
            .build());

        for (final String verb : new String[] {"cancel", "pause", "resume"}) {
            McpRegistry.registerTool(McpTool.named("server_job_" + verb)
                .title(Character.toUpperCase(verb.charAt(0)) + verb.substring(1) + " a job")
                .description("cancel".equals(verb)
                    ? "Cancel a background job, or one of your running tool calls by its call-N id from "
                        + "server_job_list (a call your client gave up on still runs, and holds its chunks, until "
                        + "it ends). It stops at its next step; what it already wrote stays, with its undo points."
                    : "pause".equals(verb)
                        ? "Pause a background job at its next step, keeping its place."
                        : "Resume a job you paused, or one an emergency stop paused once the stop is lifted.")
                .schema(JsonSchema.object().string("id", "The job id.").required("id").build())
                .serverOnly()
                .idempotent()
                .offGameThread()
                .handler(context -> control(context, verb))
                .build());
        }

        McpRegistry.registerTool(McpTool.named("server_estop")
            .title("Emergency stop")
            .description("Stop everything MCMCP is doing to this server's world, at once: every call that "
                + "changes the world or moves a player is refused, running calls stop at their next step, every "
                + "job pauses, and connected clients' MCMCP stops driving their players. Use it when something "
                + "is going wrong faster than you can fix it. Only an operator can lift it (/mcmcp estop "
                + "reset); this tool cannot.")
            .schema(JsonSchema.object()
                .string("reason", "What went wrong, for the operator who lifts it.")
                .required("reason")
                .build())
            .serverOnly()
            .idempotent()
            .offGameThread()
            .handler(context -> {
                Principal principal = context.getPrincipal();
                String by = principal.isCompanion() ? principal.getPlayerName() + " (agent)" : "an agent";
                if (Estop.active()) {
                    return ToolResult.text("MCMCP is already emergency-stopped. " + Estop.refusal());
                }
                Estop.set(by, context.getString("reason", ""));
                Mcmcp.LOGGER.warn("MCMCP EMERGENCY STOP by " + by + ": " + context.getString("reason", ""));
                return ToolResult.text("Emergency stop set. An operator lifts it with /mcmcp estop reset.");
            })
            .build());
    }

    /** Which blocks are two cells, for the cutting of a write into parts. */
    private static final JobParts.Halves HALVES = new JobParts.Halves() {
        @Override
        public int[] ofBlock(com.google.gson.JsonElement block) {
            try {
                return TwoPartBlocks.otherHalf(ServerBulkTools.parseEntry(block).state);
            }
            catch (RuntimeException e) {
                // Refused with its reason when its part runs.
                return null;
            }
        }

        @Override
        public int[] ofOp(com.micatechnologies.minecraft.mcmcp.regions.CommandOps.Op op) {
            try {
                net.minecraft.block.Block block = BlockIds.resolve(op.block);
                return block == null ? null : TwoPartBlocks.otherHalf(op.data == null ? block.getDefaultState()
                    : net.minecraft.command.CommandBase.convertArgToBlockState(block, op.data));
            }
            catch (Exception e) {
                return null;
            }
        }
    };

    private static ToolResult submit(ToolContext context) {
        if (Estop.active()) {
            return ToolResult.error(Estop.refusal()).withStructured(Estop.marker());
        }
        String kind = context.getString("kind", "");
        String asked = kind;
        String toolName = JobParts.toolFor(kind);
        if (toolName == null) {
            return ToolResult.error("'kind' is one of " + JobParts.kindList() + ".");
        }
        McpTool tool = McpRegistry.tool(toolName, McmcpSide.SERVER);
        if (tool == null) {
            return ToolResult.error(toolName + " is not available on this server.");
        }
        Principal principal = context.getPrincipal();
        if (principal.isCompanion()) {
            String callClass = CompanionPolicy.classOf(toolName);
            if (callClass == null || !principal.has(callClass)) {
                return ToolResult.error("A " + kind + " job runs " + toolName + ", and your companion access does not "
                    + "include '" + callClass + "' calls.");
            }
        }
        JsonObject args = Json.getObject(context.getArguments(), "args");
        if (args == null) {
            return ToolResult.error("'args' is the arguments " + toolName + " would take, as an object.");
        }
        if (principal.isCompanion()) {
            // As the dispatcher admits a direct call: load, and whom the arguments may name.
            String refused = CompanionPolicy.admit(principal, toolName, args);
            if (refused != null) {
                return ToolResult.error(refused);
            }
        }
        if ("build".equals(asked)) {
            // A spec needs the world's components to expand, so it is expanded here, once, and the job is
            // an ordinary op replay from then on: split, paced and resumable like any other.
            JsonObject replay = new JsonObject();
            try {
                replay.add("ops", Json.arrayOfStrings(com.micatechnologies.minecraft.mcmcp.building.BuildProgram.expand(args,
                    name -> {
                        try {
                            return ServerTargetTools.store().union(name);
                        }
                        catch (java.io.IOException e) {
                            return null;
                        }
                    }, Integer.MAX_VALUE)));
            }
            catch (com.micatechnologies.minecraft.mcmcp.building.BuildProgram.SpecException e) {
                return ToolResult.error(e.getMessage() + " Nothing was submitted.");
            }
            for (String key : new String[] {"dimension", "dryRun", "saveTarget", "replaceTarget", "load", "undo",
                "neighbourUpdates"}) {
                if (args.has(key)) {
                    replay.add(key, args.get(key));
                }
            }
            args = replay;
            kind = "apply_ops";
        }
        String unknown = ArgumentNames.describeUnknown(toolName, tool.getInputSchema(), args);
        if (unknown != null) {
            return ToolResult.error(unknown);
        }
        if ("export_regions".equals(kind) && !args.has("name")) {
            // Every part adds to one export folder.
            args = JobParts.copy(args);
            args.addProperty("name", "export-" + System.currentTimeMillis());
        }
        if ("import_regions".equals(kind) || "regen_chunks".equals(kind)) {
            // Settled once here, since splitting is pure: every part adds to one backup, which server_undo
            // restores as a whole, and an import with no 'regions' takes every region file its source holds.
            args = JobParts.copy(args);
            if ("import_regions".equals(kind) && !args.has("regions")) {
                String listing = ServerRegionImportTools.listSourceRegions(context, args);
                if (listing != null) {
                    return ToolResult.error(listing);
                }
            }
            if ("apply".equals(Json.getString(args, "mode", "dryRun")) && Json.getBoolean(args, "backup", true)
                && !args.has("backupId")) {
                args.addProperty("backupId", RegionFiles.newBackupId());
            }
        }
        final JobPace pace;
        try {
            if (context.has("pace") && Json.getObject(context.getArguments(), "pace") == null) {
                return ToolResult.error("'pace' is an object: {minTps, aloneMinTps, ignorePlayers}.");
            }
            pace = JobPace.parse(Json.getObject(context.getArguments(), "pace"));
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage() + " Nothing was submitted.");
        }
        int maxWrite = McmcpConfig.getMaxWriteCells();
        int volume = McmcpConfig.getMaxBlockVolume();
        // Write parts no bigger than the writes-per-minute budget, so a job paces to it a part at a
        // time (#131) rather than one oversized part waiting for the whole minute to clear.
        long perMinute = McmcpConfig.getWriteCellsPerMinutePerCaller();
        JobParts.Limits limits = new JobParts.Limits(Math.min(maxWrite, perMinute),
            Math.min((long) maxWrite * 4L, perMinute), (long) volume * 32L, (long) volume * 32L, volume, 4_194_304L,
            WorldHeight.server(Json.getInt(args, "dimension", 0)));
        Job job;
        long slotDeadline = System.currentTimeMillis() + context.getBoundedInt("waitForSlot", 0, 0, MAX_WAIT_SECONDS) * 1000L;
        while (true) {
            try {
                job = JobManager.submit(kind, tool, args, context.getString("label", null),
                    principal.isCompanion() ? principal.getPlayerName() : "endpoint",
                    ChunkLoadGovernor.callerOf(principal), context.callerKey(), context.getSession(), limits,
                    HALVES, pace);
                break;
            }
            catch (JobManager.SlotsFull full) {
                if (System.currentTimeMillis() + JobManager.RETRY_AFTER_MILLIS > slotDeadline) {
                    JsonObject busy = new JsonObject();
                    busy.addProperty("retryAfterMs", JobManager.RETRY_AFTER_MILLIS);
                    busy.add("holders", Json.arrayOfStrings(full.holders));
                    return ToolResult.error(full.getMessage()).withStructured(Json.obj("busy", busy));
                }
                try {
                    context.getCancellation().throwIfCancelled();
                    context.reportProgress(0, 1, "Waiting for a job slot");
                    Thread.sleep(JobManager.RETRY_AFTER_MILLIS);
                }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return ToolResult.error("Interrupted while waiting for a job slot; nothing was submitted.");
                }
            }
            catch (IllegalArgumentException e) {
                return ToolResult.error(e.getMessage());
            }
        }
        JsonObject json = job.toJson(false);
        int serverFloor = McmcpConfig.getHealthHoldJobsBelowTps();
        json.addProperty("note", "Poll server_job_status with this id."
            + (pace != null && pace.lowestFloor() < serverFloor ? " This server holds every job below " + serverFloor
                + " TPS (health.holdJobsBelowTps), so a lower floor has no effect." : ""));
        return ToolResult.structured(json);
    }

    private static ToolResult status(ToolContext context) throws InterruptedException {
        Job job = owned(context);
        if (job == null) {
            return ToolResult.error("You have no job '" + context.getString("id", "") + "'.");
        }
        int wait = context.getBoundedInt("wait", 0, 0, MAX_WAIT_SECONDS);
        if (wait > 0 && !job.state().settled()) {
            // In one-second slices, so a cancelled call stops waiting within a second.
            Job.State from = job.state();
            long end = System.currentTimeMillis() + wait * 1000L;
            while (job.state() == from && System.currentTimeMillis() < end) {
                context.getCancellation().throwIfCancelled();
                job.awaitStateChange(from, Math.min(1000L, end - System.currentTimeMillis()));
                context.reportProgress((System.currentTimeMillis() - (end - wait * 1000L)) / 1000.0D, wait,
                    "Waiting on job " + job.id);
            }
        }
        JsonObject json = job.toJson(true);
        if (context.has("page")) {
            int index = context.getInt("page", 0);
            Job.Page page = job.page(index);
            if (page == null) {
                return ToolResult.error("Job " + job.id + " has " + job.pageCount() + " page(s) so far; page " + index
                    + " is not one of them.");
            }
            json.addProperty("page", index);
            json.add("content", page.content);
        }
        return ToolResult.structured(json);
    }

    private static ToolResult list(ToolContext context) {
        JsonArray jobs = new JsonArray();
        String key = ChunkLoadGovernor.callerOf(context.getPrincipal());
        boolean all = !context.getPrincipal().isCompanion();
        for (Job job : JobManager.jobs()) {
            if (all || job.ownerKey.equals(key)) {
                jobs.add(job.toJson(false));
            }
        }
        JsonObject json = new JsonObject();
        json.add("jobs", jobs);
        // Calls too (#229): a client that backgrounds a long call and then drops it may never send a
        // cancel, and the call goes on loading chunks on the player's budget with nothing to stop it.
        JsonArray calls = new JsonArray();
        long now = System.currentTimeMillis();
        for (ToolActivity.RunningCall call : ToolActivity.running()) {
            if (call.getSide() != McmcpSide.SERVER || call.getId() == context.getActivityCall()
                || !call.visibleTo(context.getPrincipal())) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("id", call.handle());
            entry.addProperty("tool", call.getTool());
            entry.addProperty("runningSeconds", Math.max(0L, (now - call.getStartedMillis()) / 1000L));
            if (call.getWho() != null) {
                entry.addProperty("who", call.getWho());
            }
            if (call.getMessage() != null) {
                entry.addProperty("progress", call.getMessage());
            }
            if (call.cancelRequested()) {
                entry.addProperty("cancelRequested", true);
            }
            calls.add(entry);
        }
        if (calls.size() > 0) {
            json.add("calls", calls);
        }
        if (Estop.active()) {
            json.addProperty("estop", Estop.refusal());
        }
        return ToolResult.structured(json);
    }

    /** Cancels a running tool call by its call-N id, if it is the asker's to cancel. */
    private static ToolResult cancelCall(ToolContext context, String id, String verb) {
        ToolActivity.RunningCall call = ToolActivity.byHandle(id);
        if (call == null || call.getSide() != McmcpSide.SERVER || !call.visibleTo(context.getPrincipal())) {
            return ToolResult.error("You have no running call '" + id + "': it has ended, or is not yours. "
                + "server_job_list lists your running calls.");
        }
        if (!"cancel".equals(verb)) {
            return ToolResult.error("A tool call can be cancelled, not paused or resumed. Run long work as a job "
                + "(server_job_submit) to be able to pause it.");
        }
        if (call.getId() == context.getActivityCall()) {
            return ToolResult.error("That is this call.");
        }
        if (!call.cancel("cancelled by " + context.callerLabel() + " with server_job_cancel")) {
            return ToolResult.error("Call " + id + " (" + call.getTool() + ") cannot be cancelled from here.");
        }
        JsonObject json = new JsonObject();
        json.addProperty("id", id);
        json.addProperty("tool", call.getTool());
        json.addProperty("cancelRequested", true);
        json.addProperty("note", "It stops at its next step, and its temporary chunk hold is released as it "
            + "ends; server_job_list shows it until then. What it already wrote stays, with its undo point.");
        return ToolResult.structured(json);
    }

    private static ToolResult control(ToolContext context, String verb) {
        String id = context.getString("id", "");
        if (id.startsWith(ToolActivity.CALL_PREFIX)) {
            return cancelCall(context, id, verb);
        }
        Job job = owned(context);
        if (job == null) {
            return ToolResult.error("You have no job '" + context.getString("id", "") + "'.");
        }
        boolean ok;
        switch (verb) {
            case "cancel":
                ok = job.cancel();
                break;
            case "pause":
                ok = job.pause(Job.Hold.OWNER);
                break;
            default:
                if (Estop.active()) {
                    return ToolResult.error(Estop.refusal()).withStructured(Estop.marker());
                }
                // An owner may lift what they and an emergency stop set, not an operator's pause.
                if (job.isPausedBy(Job.Hold.OPERATOR) && context.getPrincipal().isCompanion()) {
                    job.resume(Job.Hold.OWNER);
                    return ToolResult.error("An operator paused job " + job.id + "; an operator resumes it with "
                        + "/mcmcp jobs resume " + job.id + ".");
                }
                job.resume(Job.Hold.OWNER);
                ok = job.resume(Job.Hold.OPERATOR);
                break;
        }
        if (!ok) {
            return ToolResult.error("Job " + job.id + " has already ended (" + job.state().id() + ").");
        }
        return ToolResult.structured(job.toJson(false));
    }

    @Nullable
    private static Job owned(ToolContext context) {
        Job job = JobManager.get(context.getString("id", ""));
        if (job == null) {
            return null;
        }
        Principal principal = context.getPrincipal();
        return !principal.isCompanion() || job.ownerKey.equals(ChunkLoadGovernor.callerOf(principal)) ? job : null;
    }
}
