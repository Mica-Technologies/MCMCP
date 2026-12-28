package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.LightSurvey;
import com.micatechnologies.minecraft.mcmcp.regions.VoxelGrid;
import com.micatechnologies.minecraft.mcmcp.regions.YRange;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

/** {@code server_find_dark}: which cells of a building are not lit, in one call (#267). */
public final class ServerLightTools {

    private static final long SLICE_NANOS = 25_000_000L;

    /** Most cells one call looks at. */
    static final long MAX_CELLS = 4_194_304L;

    /** Most exact positions one call names. */
    static final int MAX_POSITIONS = 10_000;

    private ServerLightTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_find_dark")
            .title("Find dark cells")
            .description("Check that a place is lit: looks at the block light of every cell of a box a person can "
                + "stand in (this cell and the one above open, the one below not), and lists only those under "
                + "'below', as rows of x, y, z, blockLight, skyLight, with a histogram of all of them (index = "
                + "light 0-15) and the darkest. Block light only: sky light goes at night, so a cell under the "
                + "limit counts as dark by day too. 'positions' looks at exact cells instead of a box. If "
                + "'unsettledChunks' comes back, the stored light there was cut at a chunk border; "
                + "server_relight it before adding lamps. Read-only, at most " + MAX_CELLS + " cells a call.")
            .schema(ServerChunkTools.loadArgument(JsonSchema.object()
                .integer("x", "X of one corner.")
                .integer("y", "Y of one corner.")
                .integer("z", "Z of one corner.")
                .integer("toX", "X of the opposite corner. Default x.")
                .integer("toY", "Y of the opposite corner. Default y.")
                .integer("toZ", "Z of the opposite corner. Default z.")
                .array("positions", "Exact cells instead of a box: [[x, y, z], ...], at most " + MAX_POSITIONS + ".",
                    Json.obj("type", "array"))
                .integer("below", "Block light under this is dark. Default 8, under which mobs spawn.", 1, 15)
                .bool("standable", "Only cells a person can stand in. Default true. False looks at every cell that "
                    + "is not a full opaque block, floating air included.")
                .integer("limit", "Dark cells listed per page. Default 200.", 1, 2000)
                .integer("cursor", "Where to continue: 'next' from the previous page.", 0, Integer.MAX_VALUE)
                .integer("dimension", "Dimension id. Default 0."))
                .build())
            .serverOnly()
            .readOnly()
            .handler(ServerLightTools::find)
            .build());
    }

    private static ToolResult find(final ToolContext context) throws Exception {
        final int dimension = context.getInt("dimension", 0);
        final YRange height = WorldHeight.server(dimension);
        final boolean standable = context.getBoolean("standable", true);
        final LightSurvey survey = new LightSurvey(context.getBoundedInt("below", 8, 1, 15),
            Math.max(0, context.getInt("cursor", 0)), context.getBoundedInt("limit", 200, 1, 2000));
        if (context.has("positions")) {
            return findAt(context, dimension, height, standable, survey);
        }
        if (!context.has("x") || !context.has("y") || !context.has("z")) {
            return ToolResult.error("Give a box (x, y, z, toX, toY, toZ) or 'positions'.");
        }
        int x = context.requireInt("x");
        int y = context.requireInt("y");
        int z = context.requireInt("z");
        final int minX = Math.min(x, context.getInt("toX", x));
        final int maxX = Math.max(x, context.getInt("toX", x));
        final int minZ = Math.min(z, context.getInt("toZ", z));
        final int maxZ = Math.max(z, context.getInt("toZ", z));
        final int minY = Math.max(height.min, Math.min(y, context.getInt("toY", y)));
        final int maxY = Math.min(height.max, Math.max(y, context.getInt("toY", y)));
        if (maxY < minY) {
            return ToolResult.error("That box is wholly outside y " + height.describe() + ". Nothing was read.");
        }
        final long area = (maxX - (long) minX + 1L) * (maxZ - (long) minZ + 1L);
        // By division: an area of a whole world times its height would wrap.
        if (area > MAX_CELLS / (maxY - minY + 1L)) {
            return ToolResult.error("That box is over the " + MAX_CELLS + " cells one call looks at. Read it in "
                + "smaller boxes. Nothing was read.");
        }
        final long[] columnsRead = {0L};
        // One block wider for the light across a chunk border, one taller each way for floor and headroom.
        return ServerChunkTools.walk(context, dimension, minX, minZ, maxX, maxZ, 1, false,
            ServerChunkTools.cubesOfBox(context, height.clamp(minY - 1L), height.clamp(maxY + 1L)), tile -> {
            final int width = tile.maxX - tile.minX + 1;
            final long columns = (long) width * (tile.maxZ - tile.minZ + 1);
            long done = 0L;
            while (done < columns) {
                final long from = done;
                done = context.onGameThread(() -> {
                    Looker looker = new Looker(ServerWorldTools.requireWorld(dimension), height, standable, survey);
                    long started = System.nanoTime();
                    long at = from;
                    while (at < columns && (at == from || System.nanoTime() - started < SLICE_NANOS)) {
                        looker.column(tile.minX + (int) (at % width), tile.minZ + (int) (at / width), minY, maxY, false);
                        at++;
                    }
                    return at;
                });
                context.reportProgress(columnsRead[0] + done, area, "Looked at " + (columnsRead[0] + done) + " of "
                    + area + " columns");
            }
            columnsRead[0] += columns;
            return true;
        }, chunks -> finish(survey, chunks));
    }

    /** {@code positions} mode: the cells named, each looked at once a mention, in the order named. */
    private static ToolResult findAt(final ToolContext context, final int dimension, YRange height,
                                     final boolean standable, final LightSurvey survey) throws Exception {
        JsonArray named = Json.getArray(context.getArguments(), "positions");
        if (named == null || named.size() == 0 || named.size() > MAX_POSITIONS) {
            return ToolResult.error("'positions' is a list of 1 to " + MAX_POSITIONS + " cells, [[x, y, z], ...].");
        }
        final List<int[]> cells = new ArrayList<>(named.size());
        final Set<Long> chunks = new LinkedHashSet<>();
        CubeRequest.Builder cubes = ServerChunkTools.cubeBuilder(context);
        for (JsonElement element : named) {
            int[] cell = cell(element);
            if (cell == null) {
                return ToolResult.error("'positions' holds " + element + ", which is not [x, y, z]. Nothing was read.");
            }
            if (!height.contains(cell[1])) {
                return ToolResult.error("'positions' holds y " + cell[1] + ", outside this world's "
                    + height.describe() + ". Nothing was read.");
            }
            cells.add(cell);
            chunks.add(ChunkKeys.ofBlock(cell[0], cell[2]));
            if (cubes != null) {
                cubes.box(cell[0], height.clamp(cell[1] - 1L), cell[2], cell[0], height.clamp(cell[1] + 1L), cell[2]);
            }
        }
        return ServerChunkTools.withChunks(context, dimension, chunks, context.getBoolean("load", false), false,
            ServerChunkTools.built(cubes), outcome -> {
                int done = 0;
                while (done < cells.size()) {
                    final int from = done;
                    done = context.onGameThread(() -> {
                        Looker looker = new Looker(ServerWorldTools.requireWorld(dimension), height, standable, survey);
                        long started = System.nanoTime();
                        int at = from;
                        while (at < cells.size() && (at == from || System.nanoTime() - started < SLICE_NANOS)) {
                            int[] cell = cells.get(at++);
                            looker.column(cell[0], cell[2], cell[1], cell[1], true);
                        }
                        return at;
                    });
                }
                return finish(survey, ServerChunkTools.describeChunks(context, dimension, chunks, outcome, false));
            });
    }

    @Nullable
    private static int[] cell(JsonElement element) {
        try {
            if (element.isJsonObject()) {
                JsonObject at = element.getAsJsonObject();
                return new int[] {at.get("x").getAsInt(), at.get("y").getAsInt(), at.get("z").getAsInt()};
            }
            JsonArray at = element.getAsJsonArray();
            return at.size() != 3 ? null
                : new int[] {at.get(0).getAsInt(), at.get(1).getAsInt(), at.get(2).getAsInt()};
        }
        catch (RuntimeException notACell) {
            return null;
        }
    }

    private static ToolResult finish(LightSurvey survey, @Nullable JsonObject chunks) {
        JsonObject json = survey.toJson();
        if (chunks != null) {
            json.add("chunks", chunks);
        }
        return ToolResult.structured(json);
    }

    /** Looks at columns within one game-thread slice. Loaded chunks and cubes only. */
    private static final class Looker {

        private static final byte UNLOADED = -1;
        /** Nothing to bump into. */
        private static final byte OPEN = 0;
        /** Something a person stands on, not in. */
        private static final byte FLOOR = 1;
        /** A carpet or a thin plate: the person stands in this very cell. */
        private static final byte MAT = 2;
        /** Neither stood in nor on: water, lava. */
        private static final byte LIQUID = 3;
        /** A top this low, in sixteenths of a block, is a mat. */
        private static final int MAT_TOP = 2;

        private final WorldServer world;
        private final YRange height;
        private final boolean standable;
        private final LightSurvey survey;
        private final boolean cubic;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private final BlockPos.MutableBlockPos beside = new BlockPos.MutableBlockPos();
        @Nullable
        private Chunk chunk;

        Looker(WorldServer world, YRange height, boolean standable, LightSurvey survey) {
            this.world = world;
            this.height = height;
            this.standable = standable;
            this.survey = survey;
            this.cubic = WorldHeight.isCubic(world);
            WorldHeight.forgetCube();
        }

        void column(int x, int z, int minY, int maxY, boolean named) {
            if (chunk == null || chunk.x != x >> 4 || chunk.z != z >> 4) {
                chunk = world.getChunkProvider().getLoadedChunk(x >> 4, z >> 4);
            }
            if (chunk == null) {
                survey.unloaded += maxY - minY + 1L;
                return;
            }
            byte below = standable ? kind(x, minY - 1, z) : OPEN;
            byte here = standable ? kind(x, minY, z) : OPEN;
            for (int y = minY; y <= maxY; y++) {
                IBlockState state = state(chunk, x, y, z);
                if (standable) {
                    byte above = kind(x, y + 1, z);
                    boolean stands = here == MAT || here == OPEN && (below == FLOOR);
                    if (state == null) {
                        survey.unloaded++;
                    }
                    else if (stands && above == OPEN) {
                        look(state, x, y, z);
                    }
                    else if (named) {
                        survey.notStandable++;
                    }
                    below = here;
                    here = above;
                }
                else if (state == null) {
                    survey.unloaded++;
                }
                else if (named || !state.isOpaqueCube()) {
                    look(state, x, y, z);
                }
            }
        }

        private void look(IBlockState state, int x, int y, int z) {
            pos.setPos(x, y, z);
            int block = chunk.getLightFor(EnumSkyBlock.BLOCK, pos);
            int sky = world.provider.hasSkyLight() ? chunk.getLightFor(EnumSkyBlock.SKY, pos) : 0;
            if (survey.cell(x, y, z, block, sky) && cutAtBorder(state, x, y, z, block)) {
                survey.unsettled(x >> 4, z >> 4);
            }
        }

        /** Whether a cell on a chunk's edge has less light than the cell across it gives. */
        private boolean cutAtBorder(IBlockState state, int x, int y, int z, int own) {
            for (EnumFacing side : EnumFacing.HORIZONTALS) {
                int nx = x + side.getXOffset();
                int nz = z + side.getZOffset();
                if (nx >> 4 == x >> 4 && nz >> 4 == z >> 4) {
                    continue;
                }
                Chunk other = world.getChunkProvider().getLoadedChunk(nx >> 4, nz >> 4);
                if (other == null || state(other, nx, y, nz) == null) {
                    continue;
                }
                beside.setPos(nx, y, nz);
                if (LightSurvey.cut(own, other.getLightFor(EnumSkyBlock.BLOCK, beside),
                    state.getLightOpacity(world, pos))) {
                    return true;
                }
            }
            return false;
        }

        @Nullable
        private IBlockState state(Chunk in, int x, int y, int z) {
            return cubic ? WorldHeight.loadedState(world, in, x, y, z) : in.getBlockState(x & 15, y, z & 15);
        }

        private byte kind(int x, int y, int z) {
            if (!height.contains(y)) {
                return OPEN;
            }
            IBlockState state = state(chunk, x, y, z);
            if (state == null) {
                return UNLOADED;
            }
            if (state.getMaterial().isLiquid()) {
                return LIQUID;
            }
            pos.setPos(x, y, z);
            int[] top = {16};
            byte kind = ServerSpaceTools.classify(world, pos, state, Collections.emptySet(), top);
            if (kind != VoxelGrid.SOLID) {
                return OPEN;
            }
            return top[0] <= MAT_TOP ? MAT : FLOOR;
        }
    }
}
