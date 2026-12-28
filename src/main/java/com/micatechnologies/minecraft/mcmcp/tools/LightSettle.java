package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.CellKey;
import com.micatechnologies.minecraft.mcmcp.regions.LightEdges;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;

/**
 * Lights the cells a write could not, once it is done (#266): those with a chunk not loaded within 16
 * blocks, which vanilla's light update skips.
 *
 * <p>With {@code load: true} the chunks round them are held a group at a time, after the write has given
 * its own back, so a write needs no more room under the hold caps than it did. Without it, or where a
 * chunk was never generated or could not be held, the reply says how many cells were left and in which
 * chunks, so the caller can run {@code server_relight}. A failure here never fails the write.
 */
final class LightSettle {

    private static final long SLICE_NANOS = 25_000_000L;

    /** How long a call someone waits on spends on this; the rest is reported. A job takes what it needs. */
    private static final long MAX_CALL_NANOS = 45_000_000_000L;

    /** Chunks named in a reply. */
    private static final int LISTED_CHUNKS = 20;

    private LightSettle() {
    }

    static ToolResult finish(ToolContext context, ToolResult result) {
        LightEdges edges = context.lightEdges();
        if (context.getSide().isClient() || edges.isEmpty()) {
            return result;
        }
        long left = edges.takeNotKept();
        long settled = 0L;
        Set<Long> cut = new LinkedHashSet<>();
        final boolean load = context.getBoolean("load", false) && !result.isError();
        final long started = System.nanoTime();
        for (Map.Entry<Integer, List<CellKey>> entry : edges.take().entrySet()) {
            final int dimension = entry.getKey();
            int room = Math.max(9, ChunkLoadGovernor.readTileChunks(ChunkLoadGovernor.holdCallerOf(context)));
            List<LightEdges.Group> groups = LightEdges.groups(entry.getValue(), room);
            boolean stopped = !load;
            for (int i = 0; i < groups.size(); i++) {
                LightEdges.Group group = groups.get(i);
                final Set<CellKey> done = new LinkedHashSet<>();
                if (!stopped && !context.isJob() && System.nanoTime() - started > MAX_CALL_NANOS) {
                    stopped = true;
                }
                if (!stopped) {
                    try {
                        context.reportProgress(i, groups.size(), "Lighting " + group.cells.size()
                            + " cells beside chunks that were not loaded");
                        ToolResult held = ServerChunkTools.withChunks(context, dimension, group.chunks, true, true,
                            outcome -> {
                                light(context, dimension, group.cells, done);
                                return ToolResult.ok();
                            });
                        // Too busy to hold them: the next group would wait as long to be told the same.
                        stopped = held.isError();
                    }
                    catch (Exception e) {
                        // A cancel, an emergency stop, a busy server: the write itself stands and is reported.
                        Mcmcp.LOGGER.debug("MCMCP stopped lighting cells at chunk borders", e);
                        stopped = true;
                    }
                }
                settled += done.size();
                for (CellKey cell : group.cells) {
                    if (!done.contains(cell)) {
                        left++;
                        cut.add(ChunkKeys.ofBlock(cell.x, cell.z));
                    }
                }
            }
        }
        if (settled == 0L && left == 0L) {
            return result;
        }
        JsonObject light = new JsonObject();
        if (settled > 0L) {
            light.addProperty("settled", settled);
        }
        if (left > 0L) {
            light.addProperty("cutAtUnloaded", left);
            JsonArray listed = new JsonArray();
            for (long chunk : cut) {
                if (listed.size() >= LISTED_CHUNKS) {
                    light.addProperty("chunksNotListed", cut.size() - listed.size());
                    break;
                }
                JsonArray at = new JsonArray();
                at.add(ChunkKeys.x(chunk));
                at.add(ChunkKeys.z(chunk));
                listed.add(at);
            }
            light.add("chunks", listed);
            light.addProperty("note", "The light of these cells was not spread: a chunk within 16 blocks of them was "
                + "not loaded. server_relight with load: true over them and 16 blocks round repairs it"
                + (load ? "." : "; load: true on the write does it as part of the write."));
        }
        return result.withField("light", light);
    }

    /** From the worker: lights {@code cells} in slices, adding each one done to {@code done}. */
    private static void light(ToolContext context, int dimension, List<CellKey> cells, Set<CellKey> done) {
        // Every cell's own update first, which takes away the light of a source that is gone, then the
        // sources' light spread outward: in one pass the second source's darkness would be the first's.
        final int[] at = {0};
        while (at[0] < 2 * cells.size()) {
            context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                long started = System.nanoTime();
                do {
                    CellKey cell = cells.get(at[0] % cells.size());
                    boolean spreading = at[0] >= cells.size();
                    at[0]++;
                    BlockPos pos = new BlockPos(cell.x, cell.y, cell.z);
                    // Still not loaded: never generated, or a load that failed.
                    if (!world.isAreaLoaded(pos, 16, false)) {
                        continue;
                    }
                    if (spreading) {
                        spread(world, pos);
                        done.add(cell);
                    }
                    else {
                        world.checkLight(pos);
                    }
                }
                while (at[0] < 2 * cells.size() && System.nanoTime() - started < SLICE_NANOS);
                return null;
            });
        }
    }

    private static final int REACH = 15;
    private static final int SPAN = 2 * REACH + 1;

    /**
     * Raises block light to what the source at {@code pos} gives, out to where it ends. Vanilla's update
     * goes on only from cells it changes, so with the source's own side of a border already lit it stops
     * there and never reaches the other. This goes through cells that are right already. It only raises.
     */
    private static void spread(World world, BlockPos pos) {
        IBlockState source = world.getBlockState(pos);
        int level = Math.min(REACH, source.getLightValue(world, pos));
        if (level <= 1) {
            return;
        }
        raise(world, pos, level);
        byte[] best = new byte[SPAN * SPAN * SPAN];
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        best[index(0, 0, 0)] = (byte) level;
        queue.add(new int[] {0, 0, 0, level});
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        while (!queue.isEmpty()) {
            int[] from = queue.poll();
            if (best[index(from[0], from[1], from[2])] > from[3]) {
                continue;
            }
            for (EnumFacing facing : EnumFacing.values()) {
                int dx = from[0] + facing.getXOffset();
                int dy = from[1] + facing.getYOffset();
                int dz = from[2] + facing.getZOffset();
                int y = pos.getY() + dy;
                if (from[3] <= 1 || y < 0 || y > 255
                    || Math.abs(dx) > REACH || Math.abs(dy) > REACH || Math.abs(dz) > REACH) {
                    continue;
                }
                int index = index(dx, dy, dz);
                if (best[index] >= from[3] - 1) {
                    continue;
                }
                next.setPos(pos.getX() + dx, y, pos.getZ() + dz);
                if (!world.isBlockLoaded(next)) {
                    continue;
                }
                IBlockState state = world.getBlockState(next);
                int light = from[3] - Math.max(1, state.getLightOpacity(world, next));
                if (light <= best[index] || light <= 0) {
                    continue;
                }
                best[index] = (byte) light;
                raise(world, next, light);
                queue.add(new int[] {dx, dy, dz, light});
            }
        }
    }

    private static int index(int dx, int dy, int dz) {
        return ((dx + REACH) * SPAN + dy + REACH) * SPAN + dz + REACH;
    }

    private static void raise(World world, BlockPos pos, int level) {
        if (world.getLightFor(EnumSkyBlock.BLOCK, pos) < level) {
            world.setLightFor(EnumSkyBlock.BLOCK, pos.toImmutable(), level);
        }
    }
}
