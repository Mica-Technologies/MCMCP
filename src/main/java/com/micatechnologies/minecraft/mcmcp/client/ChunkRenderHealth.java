package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.lang.reflect.Field;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * Whether the chunks round the player arrived and were drawn, and the two ways to put it right (#207).
 *
 * <p>After a long teleport the world round the player sometimes stays empty until someone presses
 * F3+A. Either the chunks never came, or they came and the renderer never built them: a long jump
 * moves the renderer's chunk grid without marking anything to rebuild, and a chunk whose data arrived
 * at the wrong moment is left with no mesh. The two need different cures, so they are counted apart:
 * an absent chunk is asked of the server again, an unbuilt section is rebuilt with
 * {@code RenderGlobal.loadRenderers()}, which is what F3+A calls.
 *
 * <p>A section counts as unbuilt when it holds blocks, is not waiting in the build queue, and its
 * compiled mesh is empty. A section of nothing but tile-entity-drawn blocks reads the same, so a few
 * are tolerated before anything is rebuilt.
 *
 * <p>Every MCMCP teleport, and any other jump of {@link #JUMP_BLOCKS} or more, is checked a few seconds
 * later and logged, and healed when {@code display.healChunksAfterTeleport} is on.
 *
 * <p>The grid's move is the usual cause, and it has a cheap cure of its own (#242):
 * {@link #remeshStranded} queues just the sections the move left with no mesh. Those were missed by
 * the first form of this check, which counted only sections holding blocks: a player hovering after a
 * screenshot trip is ringed by air sections, and an unbuilt air section hides everything behind it.
 */
public final class ChunkRenderHealth {

    /** A move this long in one tick is a teleport, not walking or flying. */
    static final double JUMP_BLOCKS = 64.0D;

    /** How long after a teleport the chunks round the player are checked. */
    static final long FIRST_CHECK_MILLIS = 6_000L;
    static final long SECOND_CHECK_MILLIS = 16_000L;

    /** How long after a teleport the sections a grid move left unbuilt are first queued (#242). */
    static final long EARLY_REMESH_MILLIS = 1_500L;

    /**
     * {@link #remeshStranded} round the render view: the player, or a detached camera while a screenshot
     * has one up. Client thread.
     */
    public static int remeshAtView(Minecraft mc) {
        net.minecraft.entity.Entity view = mc.getRenderViewEntity();
        if (view == null) {
            view = mc.player;
        }
        return view == null ? -1 : remeshStranded(mc, view.posX, view.posZ);
    }

    /** Chunks each side of the player's that a teleport check looks at. */
    static final int CHECK_RADIUS = 2;

    /** Section layers above and below the player's that are looked at. */
    static final int SECTION_RANGE = 2;

    private ChunkRenderHealth() {
    }

    /** What one check found. */
    public static final class Report {
        /** The radius a check uses when the caller has no reason to pick another. */
        public static final int DEFAULT_RADIUS = CHECK_RADIUS;

        public int columns;
        public int absent;
        public int sections;
        public int built;
        public int queued;
        public int unbuilt;
        /**
         * Sections, air included, in loaded chunks, with no mesh and nothing queued to build one: left
         * so by a move of the renderer's grid (#242). {@link #remeshStranded} queues them.
         */
        public int stranded;
        /** In a cubic world (#248): sections round the player whose cube has not arrived. */
        public int cubesAbsent;
        public boolean frustumReadable = true;

        /** Enough unbuilt sections that a rebuild is due, not a few tile-entity-only ones. */
        public boolean needsRebuild() {
            return unbuilt >= 3 && unbuilt * 4 >= sections;
        }

        public boolean healthy() {
            return absent == 0 && cubesAbsent == 0 && stranded == 0 && !needsRebuild();
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject();
            json.addProperty("chunksChecked", columns);
            json.addProperty("chunksAbsent", absent);
            if (cubesAbsent > 0) {
                json.addProperty("cubesAbsent", cubesAbsent);
            }
            json.addProperty("sectionsWithBlocks", sections);
            json.addProperty("sectionsBuilt", built);
            json.addProperty("sectionsQueued", queued);
            json.addProperty("sectionsUnbuilt", unbuilt);
            json.addProperty("sectionsStranded", stranded);
            if (!frustumReadable) {
                json.addProperty("note", "The renderer's chunk grid could not be read, so only arrival was checked.");
            }
            json.addProperty("healthy", healthy());
            return json;
        }
    }

    /** Checks the chunks within {@code radius} of the player. Client thread. */
    public static Report check(Minecraft mc, int radius) {
        Report report = new Report();
        if (mc.world == null || mc.player == null) {
            return report;
        }
        int centreX = MathHelper.floor(mc.player.posX) >> 4;
        int centreZ = MathHelper.floor(mc.player.posZ) >> 4;
        // The sections the world has (#248): 0 to 15 in vanilla, any in a cubic world.
        com.micatechnologies.minecraft.mcmcp.regions.YRange height =
            com.micatechnologies.minecraft.mcmcp.tools.WorldHeight.of(mc.world);
        boolean cubic = com.micatechnologies.minecraft.mcmcp.tools.WorldHeight.isCubic(mc.world);
        int centreY = MathHelper.clamp(MathHelper.floor(mc.player.posY) >> 4, height.minSection(), height.maxSection());
        int fromY = Math.max(height.minSection(), centreY - SECTION_RANGE);
        int toY = Math.min(height.maxSection(), centreY + SECTION_RANGE);
        int layers = toY - fromY + 1;
        int side = radius * 2 + 1;

        // The render chunk at each section of the box, from the renderer's own grid.
        RenderChunk[] grid = new RenderChunk[side * side * layers];
        ViewFrustum frustum = frustum(mc.renderGlobal);
        if (frustum == null || frustum.renderChunks == null) {
            report.frustumReadable = false;
        }
        else {
            for (RenderChunk renderChunk : frustum.renderChunks) {
                if (renderChunk == null) {
                    continue;
                }
                BlockPos at = renderChunk.getPosition();
                int dx = (at.getX() >> 4) - centreX + radius;
                int dz = (at.getZ() >> 4) - centreZ + radius;
                int sy = at.getY() >> 4;
                if (dx >= 0 && dx < side && dz >= 0 && dz < side && sy >= fromY && sy <= toY) {
                    grid[(dx * side + dz) * layers + sy - fromY] = renderChunk;
                }
            }
        }

        for (int dx = 0; dx < side; dx++) {
            for (int dz = 0; dz < side; dz++) {
                report.columns++;
                Chunk chunk = mc.world.getChunkProvider().getLoadedChunk(centreX + dx - radius, centreZ + dz - radius);
                if (chunk == null || chunk.isEmpty()) {
                    report.absent++;
                    continue;
                }
                if (!report.frustumReadable) {
                    continue;
                }
                for (int sy = fromY; sy <= toY; sy++) {
                    // A cubic world's blocks are in its cubes; its chunk's own sections are empty, which
                    // read as healthy with nothing to check (#248).
                    if (cubic && !com.micatechnologies.minecraft.mcmcp.tools.WorldHeight.sectionLoaded(mc.world,
                        chunk.x, sy, chunk.z)) {
                        report.cubesAbsent++;
                        continue;
                    }
                    ExtendedBlockStorage section =
                        com.micatechnologies.minecraft.mcmcp.tools.WorldHeight.section(mc.world, chunk, sy);
                    RenderChunk renderChunk = grid[(dx * side + dz) * layers + sy - fromY];
                    if (renderChunk != null && !renderChunk.needsUpdate()
                        && renderChunk.getCompiledChunk() == CompiledChunk.DUMMY) {
                        // Air included: an unbuilt air section stops the renderer's search as surely as
                        // a solid one, and a player hovering is surrounded by them (#242).
                        report.stranded++;
                    }
                    if (section == null || section.isEmpty()) {
                        continue;
                    }
                    report.sections++;
                    if (renderChunk == null || renderChunk.needsUpdate()) {
                        report.queued++;
                        continue;
                    }
                    CompiledChunk compiled = renderChunk.getCompiledChunk();
                    if (compiled == null || compiled == CompiledChunk.DUMMY || compiled.isEmpty()) {
                        report.unbuilt++;
                    }
                    else {
                        report.built++;
                    }
                }
            }
        }
        return report;
    }

    /** Rebuilds every chunk mesh, as F3+A does. Client thread. */
    public static void rebuild(Minecraft mc) {
        mc.renderGlobal.loadRenderers();
    }

    /**
     * Queues for building every render section a move of the renderer's grid left with no mesh and
     * nothing to build it (#242): the cheap, targeted half of F3+A. Client thread.
     *
     * <p>When the grid follows the view a long way, {@code ViewFrustum.updateChunkPositions} gives each
     * section that changes place a new position through {@code RenderChunk.setPosition}, which drops its
     * mesh ({@code stopCompileTask}: {@code CompiledChunk.DUMMY}) and does not mark it for building.
     * Vanilla counts on the chunk packet that arrives after the move to mark it. A section whose chunk
     * the client already held, or whose packet was taken while the grid still stood at the camera, is
     * left a {@code DUMMY} for good. {@code DUMMY} answers no to every visibility question, so the
     * renderer's search outwards from the player stops at it: a ring of these round the player, air
     * sections included, hides the whole world, and the player floats in a void until F3+A.
     *
     * <p>Only sections whose chunk is loaded here are queued; one whose chunk has not arrived is marked
     * by its packet when it does. Sections already built, or already marked, are left alone.
     *
     * @param centreX where the grid should be centred: the render view's position
     * @return how many sections were queued; -1 when the grid cannot be read, or has not yet followed
     *         the view to {@code centreX, centreZ} (try again after a frame)
     */
    public static int remeshStranded(Minecraft mc, double centreX, double centreZ) {
        if (mc.world == null) {
            return -1;
        }
        ViewFrustum frustum = frustum(mc.renderGlobal);
        if (frustum == null || frustum.renderChunks == null || frustum.renderChunks.length == 0) {
            return -1;
        }
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (RenderChunk renderChunk : frustum.renderChunks) {
            if (renderChunk == null) {
                continue;
            }
            BlockPos at = renderChunk.getPosition();
            minX = Math.min(minX, at.getX());
            maxX = Math.max(maxX, at.getX());
            minZ = Math.min(minZ, at.getZ());
            maxZ = Math.max(maxZ, at.getZ());
        }
        if (minX == Integer.MAX_VALUE
            || !GridCentre.centredOn(minX, maxX, MathHelper.floor(centreX))
            || !GridCentre.centredOn(minZ, maxZ, MathHelper.floor(centreZ))) {
            return -1;
        }
        int queued = 0;
        for (RenderChunk renderChunk : frustum.renderChunks) {
            if (renderChunk == null || renderChunk.needsUpdate() || renderChunk.getCompiledChunk() != CompiledChunk.DUMMY) {
                continue;
            }
            BlockPos at = renderChunk.getPosition();
            Chunk chunk = mc.world.getChunkProvider().getLoadedChunk(at.getX() >> 4, at.getZ() >> 4);
            if (chunk == null || chunk.isEmpty()) {
                continue;
            }
            renderChunk.setNeedsUpdate(false);
            queued++;
        }
        if (queued > 0) {
            // The search outwards from the player is redone only when something says so; a player
            // hovering still would otherwise keep the one that stopped at these sections.
            mc.renderGlobal.setDisplayListEntitiesDirty();
        }
        return queued;
    }

    /**
     * Sections with no mesh, not marked for building, that the builder would accept (#275): being
     * compiled at this moment, or left without a mesh by a build that was dropped. The build queue says
     * nothing of either. 0 when the grid cannot be read. Client thread.
     *
     * <p>Not counted: a section still marked, which the renderer has not reached because something hides
     * it; and one the builder refuses, being over 24 blocks from the player with a side neighbour's chunk
     * not here ({@code ChunkRenderWorker.processTask}), which would never finish.
     */
    public static int unfinishedSections(Minecraft mc) {
        ViewFrustum frustum = mc.world == null || mc.player == null ? null : frustum(mc.renderGlobal);
        if (frustum == null || frustum.renderChunks == null) {
            return 0;
        }
        BlockPos player = new BlockPos(mc.player);
        int unfinished = 0;
        for (RenderChunk renderChunk : frustum.renderChunks) {
            if (renderChunk == null || renderChunk.needsUpdate()
                || renderChunk.getCompiledChunk() != CompiledChunk.DUMMY) {
                continue;
            }
            BlockPos at = renderChunk.getPosition();
            int x = at.getX() >> 4;
            int z = at.getZ() >> 4;
            if (isHere(mc, x, z) && (at.add(8, 8, 8).distanceSq(player) <= 576.0D
                || isHere(mc, x - 1, z) && isHere(mc, x + 1, z) && isHere(mc, x, z - 1) && isHere(mc, x, z + 1))) {
                unfinished++;
            }
        }
        return unfinished;
    }

    private static boolean isHere(Minecraft mc, int chunkX, int chunkZ) {
        Chunk chunk = mc.world.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
        return chunk != null && !chunk.isEmpty();
    }

    /**
     * How the render section a camera stands in is: what a frame with nothing drawn is explained by
     * (#275). {@code chunkLoaded}: its chunk is on this client. {@code mesh}: {@code built},
     * {@code empty} (built, with nothing to draw), {@code queued} (marked for building),
     * {@code unbuilt} (no mesh and nothing coming), or {@code none} (outside the renderer's grid).
     * {@code inView}: the renderer's last search listed it to draw; left out for an empty
     * one, and when it cannot be read. Client thread.
     */
    public static JsonObject describeSection(Minecraft mc, double x, double y, double z) {
        JsonObject json = new JsonObject();
        int sx = MathHelper.floor(x) >> 4;
        int sy = MathHelper.floor(y) >> 4;
        int sz = MathHelper.floor(z) >> 4;
        json.addProperty("chunkLoaded", mc.world != null && isHere(mc, sx, sz));
        ViewFrustum frustum = frustum(mc.renderGlobal);
        if (frustum == null || frustum.renderChunks == null) {
            return json;
        }
        RenderChunk section = null;
        for (RenderChunk renderChunk : frustum.renderChunks) {
            BlockPos at = renderChunk == null ? null : renderChunk.getPosition();
            if (at != null && at.getX() >> 4 == sx && at.getY() >> 4 == sy && at.getZ() >> 4 == sz) {
                section = renderChunk;
                break;
            }
        }
        CompiledChunk compiled = section == null ? null : section.getCompiledChunk();
        String mesh = section == null ? "none" : section.needsUpdate() ? "queued"
            : compiled == CompiledChunk.DUMMY ? "unbuilt" : compiled.isEmpty() ? "empty" : "built";
        json.addProperty("mesh", mesh);
        // OptiFine leaves a section with nothing to draw off its list, which says nothing of the view.
        Boolean inView = section == null || "empty".equals(mesh) ? null : isListed(mc.renderGlobal, section);
        if (inView != null) {
            json.addProperty("inView", inView);
        }
        return json;
    }

    /** Whether the renderer's list of sections to draw holds this one; null when it cannot be read. */
    @Nullable
    private static Boolean isListed(RenderGlobal renderGlobal, RenderChunk section) {
        try {
            // Both by SRG name, which findField maps in a dev client. The entries' class is not public.
            java.util.List<?> listed = (java.util.List<?>) ObfuscationReflectionHelper
                .findField(RenderGlobal.class, "field_72755_R").get(renderGlobal);
            Field of = null;
            for (Object entry : listed) {
                if (of == null) {
                    of = ObfuscationReflectionHelper.findField(entry.getClass(), "field_178036_a");
                }
                if (of.get(entry) == section) {
                    return true;
                }
            }
            return false;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** What {@link #gridOrigin} returns when the renderer's grid cannot be read. */
    public static final long GRID_UNREADABLE = Long.MIN_VALUE;

    /**
     * Where the renderer's grid stands: the lowest section origin on X and Z, packed as
     * {@code x * 2^32 + z} in blocks. It changes whenever the grid moves, so a caller can tell whether
     * it has queued a grid's stranded sections at this place already. Client thread.
     *
     * @return the origin, or {@link #GRID_UNREADABLE}
     */
    public static long gridOrigin(Minecraft mc) {
        ViewFrustum frustum = frustum(mc.renderGlobal);
        if (frustum == null || frustum.renderChunks == null || frustum.renderChunks.length == 0) {
            return GRID_UNREADABLE;
        }
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        for (RenderChunk renderChunk : frustum.renderChunks) {
            if (renderChunk == null) {
                continue;
            }
            BlockPos at = renderChunk.getPosition();
            minX = Math.min(minX, at.getX());
            minZ = Math.min(minZ, at.getZ());
        }
        if (minX == Integer.MAX_VALUE) {
            return GRID_UNREADABLE;
        }
        return ((long) minX << 32) | (minZ & 0xFFFFFFFFL);
    }

    /**
     * Asks the server, through the companion, to send this player the chunks within {@code radius}
     * again. Blocks: never call it on the client thread.
     *
     * @return the server's structured answer, or null when there is no companion or it refused
     */
    @Nullable
    public static JsonObject requestResend(String player, int blockX, int blockZ, int radius,
                                           @Nullable JsonObject stamp) {
        JsonObject args = new JsonObject();
        args.addProperty("player", player);
        args.addProperty("x", blockX - radius * 16);
        args.addProperty("z", blockZ - radius * 16);
        args.addProperty("toX", blockX + radius * 16);
        args.addProperty("toZ", blockZ + radius * 16);
        try {
            JsonObject result = com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.callServerTool(
                "server_refresh_chunks", args, 30_000L, stamp);
            if (Json.getBoolean(result, "isError", false)) {
                return null;
            }
            return Json.getObject(result, "structuredContent");
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    @Nullable
    private static final java.lang.reflect.Method RENDERED_CHUNKS = renderedChunksMethod();

    @Nullable
    private static java.lang.reflect.Method renderedChunksMethod() {
        // RenderGlobal.getRenderedChunks (protected), F3's "C:" count. Both names, as for any protected
        // member: the SRG name in a released game, the MCP name in a dev client should the helper not
        // map it there.
        try {
            return ObfuscationReflectionHelper.findMethod(RenderGlobal.class, "func_184382_g", int.class);
        }
        catch (RuntimeException | LinkageError e) {
            // Tried by its MCP name below.
        }
        try {
            java.lang.reflect.Method method = RenderGlobal.class.getDeclaredMethod("getRenderedChunks");
            method.setAccessible(true);
            return method;
        }
        catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Mcmcp.LOGGER.warn("MCMCP: cannot read the renderer's drawn-section count; a screenshot that draws no "
                + "terrain will not be flagged blank", e);
            return null;
        }
    }

    /**
     * How many chunk sections the last frame drew terrain from: of the sections in view, those whose
     * compiled mesh holds anything (F3's "C:" count, {@code RenderGlobal.getRenderedChunks}). 0 is a
     * frame of sky and nothing else: no section in view had a mesh. Client thread; -1 when it cannot
     * be read in this game.
     *
     * <p>Chosen over the picture itself because a sky is a gradient, not one colour, and fog and weather
     * vary it; and over counting the chunks a view needed, because a section can be held and never
     * built. This counts exactly what the renderer drew from, after the frame.
     */
    public static int sectionsDrawn(Minecraft mc) {
        if (RENDERED_CHUNKS == null || mc.renderGlobal == null) {
            return -1;
        }
        try {
            return (Integer) RENDERED_CHUNKS.invoke(mc.renderGlobal);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    private static volatile Field frustumField;
    private static volatile boolean frustumMissing;

    @Nullable
    private static ViewFrustum frustum(RenderGlobal renderGlobal) {
        if (frustumMissing) {
            return null;
        }
        try {
            Field field = frustumField;
            if (field == null) {
                // The SRG name: findField maps it to the MCP name in a dev client, where fields keep those.
                field = ObfuscationReflectionHelper.findField(RenderGlobal.class, "field_175008_n");
                frustumField = field;
            }
            return (ViewFrustum) field.get(renderGlobal);
        }
        catch (RuntimeException | IllegalAccessException e) {
            frustumMissing = true;
            Mcmcp.LOGGER.warn("MCMCP: cannot read the renderer's chunk grid; chunk checks will cover arrival only", e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // After a teleport
    // ------------------------------------------------------------------

    /** The last teleport check, for {@code client_reload_chunks} to report. */
    @Nullable
    private static volatile JsonObject lastTeleportCheck;

    @Nullable
    public static JsonObject lastTeleportCheck() {
        return lastTeleportCheck;
    }

    private static final ExecutorService RESENDS = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MCMCP chunk resend");
        thread.setDaemon(true);
        return thread;
    });

    public static void register() {
        MinecraftForge.EVENT_BUS.register(new Watcher());
    }

    /** When a remesh at home was asked for and has not yet run; 0 when none is waiting. */
    private static volatile long remeshAskedAt;
    /** Counts the remeshes asked for that have run; {@link #remeshQueued} is the last one's count. */
    private static volatile long remeshesDone;
    private static volatile int remeshQueued;

    /** How long an asked-for remesh keeps trying for the grid to come home before it gives up. */
    private static final long REMESH_ASK_MILLIS = 15_000L;

    /**
     * Asks for {@link #remeshStranded} round the player once the render view is theirs again and the
     * grid has followed it home (#244). A remote camera moves the grid a long way and back with the
     * player standing still, so the jump watcher never sees it, and every section at home comes back
     * a {@code DUMMY}: without this the player's own view is void until F3+A. Asked from a
     * {@code finally}, it runs from the client tick even when the call that asked was cancelled.
     *
     * @return what to pass {@link #awaitRemeshAtHome}
     */
    public static long requestRemeshAtHome() {
        long ticket = remeshesDone;
        remeshAskedAt = System.currentTimeMillis();
        return ticket;
    }

    /**
     * Waits for the remesh asked for by {@link #requestRemeshAtHome} to run. Never on the client thread.
     *
     * @return how many sections it queued, or -1 when it had not run within {@code timeoutMillis}
     */
    public static int awaitRemeshAtHome(long ticket, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (remeshesDone == ticket) {
            if (System.currentTimeMillis() >= deadline) {
                return -1;
            }
            Thread.sleep(50L);
        }
        return remeshQueued;
    }

    /** Runs an asked-for remesh once the view is the player's and the grid is home. Client thread. */
    static void remeshIfAsked(Minecraft mc) {
        long asked = remeshAskedAt;
        if (asked == 0L) {
            return;
        }
        if (ClientCamera.isApplied()) {
            // Another screenshot's camera stands: its time is not this remesh's to give up on.
            remeshAskedAt = System.currentTimeMillis();
            return;
        }
        int queued = remeshAtView(mc);
        if (queued >= 0) {
            remeshAskedAt = 0L;
            remeshQueued = queued;
            remeshesDone++;
            if (queued > 0) {
                Mcmcp.LOGGER.info("MCMCP queued " + queued + " render sections a remote camera left unbuilt at home");
            }
        }
        else if (System.currentTimeMillis() - asked > REMESH_ASK_MILLIS) {
            remeshAskedAt = 0L;
            remeshQueued = -1;
            remeshesDone++;
        }
    }

    /** Notices a long jump and checks the chunks round the player twice after it. */
    public static final class Watcher {
        private double lastX = Double.NaN;
        private double lastZ = Double.NaN;
        private int lastDimension;
        private long jumpedAt;
        private double jumpBlocks;
        private int checksDone;
        private boolean resentOnce;
        private boolean rebuiltOnce;
        private boolean remeshedEarly;

        @SubscribeEvent
        public void onTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.player == null || mc.world == null) {
                lastX = Double.NaN;
                jumpedAt = 0L;
                return;
            }
            remeshIfAsked(mc);
            double x = mc.player.posX;
            double z = mc.player.posZ;
            int dimension = mc.player.dimension;
            if (!Double.isNaN(lastX)) {
                double moved = Math.sqrt((x - lastX) * (x - lastX) + (z - lastZ) * (z - lastZ));
                if (moved >= JUMP_BLOCKS || dimension != lastDimension) {
                    jumpedAt = System.currentTimeMillis();
                    jumpBlocks = moved;
                    checksDone = 0;
                    resentOnce = false;
                    rebuiltOnce = false;
                    remeshedEarly = false;
                }
            }
            lastX = x;
            lastZ = z;
            lastDimension = dimension;
            if (jumpedAt == 0L || checksDone >= 2) {
                return;
            }
            long since = System.currentTimeMillis() - jumpedAt;
            if (!remeshedEarly && since >= EARLY_REMESH_MILLIS && McmcpConfig.isHealChunksAfterTeleport()) {
                // Cheap, so done at once rather than waiting for the first check: by now the grid has
                // followed the player, and a section it left unbuilt will not be built by anything else.
                remeshedEarly = true;
                int queued = remeshAtView(mc);
                if (queued > 0) {
                    Mcmcp.LOGGER.info("MCMCP chunk check " + since / 1000L + " s after a " + Math.round(jumpBlocks)
                        + "-block jump: queued " + queued + " render sections the move left unbuilt");
                }
            }
            if (since < (checksDone == 0 ? FIRST_CHECK_MILLIS : SECOND_CHECK_MILLIS)) {
                return;
            }
            checksDone++;
            afterJump(mc, since);
        }

        private void afterJump(Minecraft mc, long since) {
            Report report = check(mc, CHECK_RADIUS);
            boolean heal = McmcpConfig.isHealChunksAfterTeleport();
            JsonObject json = report.toJson();
            json.addProperty("teleportBlocks", Math.round(jumpBlocks));
            json.addProperty("secondsAfter", since / 1000L);
            json.addProperty("at", System.currentTimeMillis());
            String action = "none";
            boolean remeshed = false;
            if (heal && report.stranded > 0) {
                int queued = remeshAtView(mc);
                if (queued > 0) {
                    action = "queued " + queued + " render sections the move left unbuilt";
                    // Those are being built now: a full rebuild on top is not due for what they explain.
                    remeshed = true;
                }
            }
            if (heal && report.needsRebuild() && !rebuiltOnce && !remeshed) {
                // Once per jump: a rebuild is a hitch, and one that did not help will not on a second go.
                rebuiltOnce = true;
                rebuild(mc);
                action = "rebuilt chunk meshes (F3+A)";
            }
            if (heal && report.absent > 0 && !resentOnce && mc.getIntegratedServer() == null && mc.getSession() != null) {
                resentOnce = true;
                final String player = mc.getSession().getUsername();
                final int bx = MathHelper.floor(mc.player.posX);
                final int bz = MathHelper.floor(mc.player.posZ);
                RESENDS.execute(() -> {
                    JsonObject resent = requestResend(player, bx, bz, CHECK_RADIUS, null);
                    Mcmcp.LOGGER.info("MCMCP chunk check: asked the server to resend the chunks round " + player
                        + (resent == null ? "; it could not (no companion access, or it refused)"
                        : ": " + Json.getInt(resent, "resent", 0) + " resent"));
                });
                action = "none".equals(action) ? "asked the server to resend the absent chunks"
                    : action + "; asked the server to resend the absent chunks";
            }
            json.addProperty("action", action);
            lastTeleportCheck = json;
            String line = "MCMCP chunk check " + since / 1000L + " s after a " + Math.round(jumpBlocks)
                + "-block jump: " + report.absent + " of " + report.columns + " chunks absent, " + report.unbuilt
                + " of " + report.sections + " sections unbuilt, " + report.queued + " queued, " + report.stranded
                + " left unbuilt by the grid's move; " + action;
            if (report.healthy()) {
                Mcmcp.LOGGER.debug(line);
            }
            else {
                Mcmcp.LOGGER.info(line);
            }
        }
    }
}
