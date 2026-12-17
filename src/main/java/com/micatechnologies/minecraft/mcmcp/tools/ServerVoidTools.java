package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.regions.VoidFinder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

/**
 * {@code server_find_voids}: the air and liquid buried under the ground of a box, as bodies with their
 * size, place, cover and what they touch (#230). The rules are {@link VoidFinder}'s; this reads the box
 * into its grid, a slice of game-thread time at a time, and never touches a chunk that is not loaded
 * (a read loads or generates it): with {@code load} the box is held a piece at a time, as any read.
 *
 * <p>Read-only. A body's {@code fill} is a plan for the ordinary write tools, which check, pace and
 * undo it, not a write of its own.
 */
public final class ServerVoidTools {

    /** Natural ground: what a body may touch without touching a build. Patterns, as BlockSets reads them. */
    static final List<String> NATURAL = Arrays.asList("stone", "dirt", "grass", "gravel", "sand", "sandstone",
        "red_sandstone", "clay", "mud", "*_ore", "minecraft:bedrock", "minecraft:obsidian", "minecraft:mycelium",
        "minecraft:hardened_clay", "minecraft:stained_hardened_clay", "minecraft:snow", "minecraft:ice",
        "minecraft:packed_ice", "minecraft:monster_egg", "minecraft:netherrack", "minecraft:soul_sand",
        "minecraft:end_stone", "minecraft:grass_path", "minecraft:farmland");

    static final int DEFAULT_MAX_BODIES = 50;
    static final int MAX_BODIES = 500;
    static final int MAX_FILL_BOXES = 256;
    /** How long one game-thread slice may run. */
    private static final long SLICE_NANOS = 25_000_000L;

    private ServerVoidTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_find_voids")
            .title("Find buried voids")
            .description("Find the air and liquid buried under the ground of a box: caves and pockets under "
                + "terrain, as connected bodies, largest first. A column's ground is the top of its highest run of "
                + "'groundRule' solid blocks (default 3), looking through air, liquid and the 'see' blocks (default "
                + "@vegetation), so a canopy or a pond is not ground. Each body: cells, liquidCells, box, "
                + "thinnestCover (blocks of ground over its shallowest point; 1 is right under the top block), "
                + "touchesOpenAir (a cave mouth rather than a sealed pocket), touchesBoxEdge (it may go on past "
                + "the box), and with 'classify' the non-natural blocks it touches (a build's basement). "
                + "'fillPlan' adds each body's cells as boxes [x0,y0,z0,x1,y1,z1] to fill with server_set_blocks "
                + "or server_apply_ops. Read-only; at most limits.maxPackedReadCells cells a call, so read a "
                + "large area in tiles of whole columns; 'load' holds the chunks a piece at a time.")
            .schema(ServerChunkTools.loadArgument(JsonSchema.object()
                .integer("x", "X of one corner.")
                .integer("y", "Y of one corner: below the deepest void you want found.")
                .integer("z", "Z of one corner.")
                .integer("toX", "X of the opposite corner.")
                .integer("toY", "Y of the opposite corner: above the highest ground.")
                .integer("toZ", "Z of the opposite corner.")
                .integer("groundRule", "How many solid blocks in a row make ground. Default 3.", 1, 16)
                .stringArray("see", "Blocks looked through when finding the ground, and counted as part of a void "
                    + "when buried: ids, patterns ('*leaves*', 'biomesoplenty:') or presets. Default ['@vegetation'].")
                .stringArray("natural", "More blocks to count as natural ground for 'classify', beside stone, "
                    + "dirt, grass, gravel, sand, sandstone, clay, ores, ice, snow and the like.")
                .integer("minCells", "The smallest body listed; smaller ones are only counted. Default 1.", 1,
                    Integer.MAX_VALUE)
                .integer("maxBodies", "The most bodies listed. Default " + DEFAULT_MAX_BODIES + ".", 1, MAX_BODIES)
                .bool("classify", "List the non-natural blocks each body touches. Default false.")
                .bool("fillPlan", "Add each listed body's cells as boxes, at most " + MAX_FILL_BOXES + " a body. "
                    + "Default false.")
                .integer("dimension", "Dimension id. Default 0.")
                .required("x", "y", "z", "toX", "toY", "toZ"))
                .build())
            .serverOnly()
            .readOnly()
            .handler(ServerVoidTools::find)
            .build());
    }

    private static ToolResult find(final ToolContext context) throws Exception {
        final int minX = Math.min(context.requireInt("x"), context.requireInt("toX"));
        final int maxX = Math.max(context.requireInt("x"), context.requireInt("toX"));
        final int minZ = Math.min(context.requireInt("z"), context.requireInt("toZ"));
        final int maxZ = Math.max(context.requireInt("z"), context.requireInt("toZ"));
        final com.micatechnologies.minecraft.mcmcp.regions.YRange height = WorldHeight.server(context.getInt("dimension", 0));
        final int minY = Math.max(height.min, Math.min(context.requireInt("y"), context.requireInt("toY")));
        final int maxY = Math.min(height.max, Math.max(context.requireInt("y"), context.requireInt("toY")));
        if (maxY < minY) {
            return ToolResult.error("That box is wholly outside y " + height.describe() + ". Nothing was read.");
        }
        final int sizeX = maxX - minX + 1;
        final int sizeY = maxY - minY + 1;
        final int sizeZ = maxZ - minZ + 1;
        long volume = (long) sizeX * sizeY * sizeZ;
        long cap = McmcpConfig.getMaxPackedReadCells();
        if (volume > cap) {
            return ToolResult.error("That box is " + volume + " cells, over the " + cap + " one call reads "
                + "(limits.maxPackedReadCells). Search it in tiles of whole columns (for 256 high, about "
                + (int) Math.sqrt(cap / Math.max(1, sizeY)) + " x " + (int) Math.sqrt(cap / Math.max(1, sizeY))
                + "); a void at a tile's edge says touchesBoxEdge. Nothing was read.");
        }
        final int dimension = context.getInt("dimension", 0);
        List<String> seeList = Json.getStringList(context.getArguments(), "see");
        if (!context.has("see")) {
            seeList = java.util.Collections.singletonList("@vegetation");
        }
        BlockSets.Resolved see = BlockSets.resolve(seeList);
        if (see.unknown != null) {
            return ToolResult.error(see.unknown.startsWith("@")
                ? "'see': no preset '" + see.unknown + "'. The presets are " + BlockSets.PRESETS + "."
                : BlockIds.describeUnknown(see.unknown, "see"));
        }
        List<String> naturalList = new ArrayList<>(NATURAL);
        naturalList.addAll(Json.getStringList(context.getArguments(), "natural"));
        BlockSets.Resolved natural = BlockSets.resolve(naturalList);
        if (natural.unknown != null) {
            return ToolResult.error(BlockIds.describeUnknown(natural.unknown, "natural"));
        }
        final Set<Block> seeBlocks = see.blocks;
        final Set<Block> naturalBlocks = natural.blocks;
        final boolean classify = context.getBoolean("classify", false);
        final boolean fillPlan = context.getBoolean("fillPlan", false);
        final int groundRule = context.getBoundedInt("groundRule", 3, 1, 16);
        final int minCells = Math.max(1, context.getInt("minCells", 1));
        final int maxBodies = context.getBoundedInt("maxBodies", DEFAULT_MAX_BODIES, 1, MAX_BODIES);

        final byte[] grid = new byte[(int) volume];
        // The state of each built cell, to name what a body touches.
        final int[] builtStates = classify ? new int[(int) volume] : null;
        final long[] lastReport = {System.nanoTime()};
        final long[] columnsRead = {0L};
        final long columns = (long) sizeX * sizeZ;
        // In a cubic world, load: true loads the saved cubes of the box's own y (#252).
        return ServerChunkTools.walk(context, dimension, minX, minZ, maxX, maxZ, 0, false,
            com.micatechnologies.minecraft.mcmcp.chunkload.CubeRequest.blocks(minY, maxY), tile -> {
            final int fromX = Math.max(minX, tile.minX);
            final int toX = Math.min(maxX, tile.maxX);
            final int fromZ = Math.max(minZ, tile.minZ);
            final int toZ = Math.min(maxZ, tile.maxZ);
            final int width = toX - fromX + 1;
            final long tileColumns = (long) width * (toZ - fromZ + 1);
            long done = 0L;
            while (done < tileColumns) {
                final long from = done;
                done = context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    long started = System.nanoTime();
                    long at = from;
                    Chunk chunk = null;
                    // A cubic world's chunk generates the cube a read names (#248): read loaded cubes only.
                    boolean cubic = WorldHeight.isCubic(world);
                    WorldHeight.forgetCube();
                    while (at < tileColumns && (at == from || System.nanoTime() - started < SLICE_NANOS)) {
                        int x = fromX + (int) (at % width);
                        int z = fromZ + (int) (at / width);
                        if (chunk == null || chunk.x != x >> 4 || chunk.z != z >> 4) {
                            chunk = world.getChunkProvider().getLoadedChunk(x >> 4, z >> 4);
                        }
                        for (int y = minY; y <= maxY; y++) {
                            int index = VoidFinder.index(x - minX, y - minY, z - minZ, sizeX, sizeZ);
                            if (chunk == null) {
                                grid[index] = VoidFinder.UNLOADED;
                                continue;
                            }
                            IBlockState state = cubic ? WorldHeight.loadedState(world, chunk, x, y, z)
                                : chunk.getBlockState(x & 15, y, z & 15);
                            if (state == null) {
                                grid[index] = VoidFinder.UNLOADED;
                                continue;
                            }
                            byte kind = kindOf(state, seeBlocks, naturalBlocks);
                            grid[index] = kind;
                            if (builtStates != null && kind == VoidFinder.BUILT) {
                                builtStates[index] = Block.getStateId(state);
                            }
                        }
                        at++;
                    }
                    return at;
                });
                if (System.nanoTime() - lastReport[0] >= 2_000_000_000L) {
                    lastReport[0] = System.nanoTime();
                    context.reportProgress(columnsRead[0] + done, columns, "Read " + (columnsRead[0] + done) + " of "
                        + columns + " columns");
                }
            }
            columnsRead[0] += tileColumns;
            return true;
        }, chunksBlock -> {
            VoidFinder.Result found = VoidFinder.find(grid, sizeX, sizeY, sizeZ, groundRule, minCells, maxBodies,
                fillPlan);
            JsonObject json = new JsonObject();
            JsonArray box = new JsonArray();
            for (int value : new int[] {minX, minY, minZ, maxX, maxY, maxZ}) {
                box.add(value);
            }
            json.add("box", box);
            json.addProperty("groundRule", groundRule);
            json.addProperty("bodiesFound", found.bodiesFound);
            json.addProperty("buriedCells", found.buriedCells);
            if (found.columnsWithoutGround > 0) {
                json.addProperty("columnsWithoutGround", found.columnsWithoutGround);
            }
            if (!see.unmatched.isEmpty()) {
                json.add("seeUnmatched", Json.arrayOfStrings(see.unmatched));
            }
            JsonArray bodies = new JsonArray();
            for (VoidFinder.Body body : found.bodies) {
                JsonObject item = new JsonObject();
                item.addProperty("cells", body.cells);
                if (body.liquidCells > 0) {
                    item.addProperty("liquidCells", body.liquidCells);
                }
                JsonArray bounds = new JsonArray();
                for (int value : new int[] {body.minX + minX, body.minY + minY, body.minZ + minZ, body.maxX + minX,
                    body.maxY + minY, body.maxZ + minZ}) {
                    bounds.add(value);
                }
                item.add("box", bounds);
                item.addProperty("thinnestCover", body.thinnestCover);
                item.addProperty("touchesOpenAir", body.touchesOpenAir);
                if (body.touchesBoxEdge) {
                    item.addProperty("touchesBoxEdge", true);
                }
                if (body.touchesUnloaded) {
                    item.addProperty("touchesUnloaded", true);
                }
                if (classify && !body.builtNeighbours.isEmpty()) {
                    Map<String, Integer> touched = new LinkedHashMap<>();
                    for (int at : body.builtNeighbours) {
                        touched.merge(ServerRegionTools.describe(builtStates[at]), 1, Integer::sum);
                    }
                    JsonObject built = new JsonObject();
                    for (Map.Entry<String, Integer> entry : touched.entrySet()) {
                        built.addProperty(entry.getKey(), entry.getValue());
                    }
                    item.add("touchesBuilt", built);
                }
                if (fillPlan) {
                    boolean[] truncated = {false};
                    JsonArray boxes = new JsonArray();
                    for (int[] cuboid : VoidFinder.boxes(body, sizeX, sizeZ, MAX_FILL_BOXES, truncated)) {
                        JsonArray one = new JsonArray();
                        one.add(cuboid[0] + minX);
                        one.add(cuboid[1] + minY);
                        one.add(cuboid[2] + minZ);
                        one.add(cuboid[3] + minX);
                        one.add(cuboid[4] + minY);
                        one.add(cuboid[5] + minZ);
                        boxes.add(one);
                    }
                    item.add("fill", boxes);
                    if (truncated[0]) {
                        item.addProperty("fillTruncated", true);
                    }
                }
                bodies.add(item);
            }
            json.add("bodies", bodies);
            if (found.bodiesFound > found.bodies.size()) {
                json.addProperty("notListed", found.bodiesFound - found.bodies.size());
            }
            if (fillPlan) {
                json.addProperty("fillNote", "Each 'fill' box is [x0, y0, z0, x1, y1, z1], corners inclusive, and "
                    + "together they are exactly the body's cells, liquid included, as they were when read. Fill "
                    + "them with server_apply_ops ['fill x0 y0 z0 x1 y1 z1 minecraft:dirt', ...]: dryRun first, "
                    + "then for real, which keeps an undo point.");
            }
            json.add("chunks", chunksBlock);
            return ToolResult.structured(json);
        });
    }

    /** Game thread. What a cell is to the finder. */
    static byte kindOf(IBlockState state, Set<Block> see, Set<Block> natural) {
        Material material = state.getMaterial();
        if (material == Material.AIR) {
            return VoidFinder.AIR;
        }
        if (material.isLiquid()) {
            return VoidFinder.LIQUID;
        }
        Block block = state.getBlock();
        // Nothing a person stands on (a torch, a rail, grass) is ground either.
        if (see.contains(block) || !material.blocksMovement()) {
            return VoidFinder.SEE;
        }
        return natural.contains(block) ? VoidFinder.NATURAL : VoidFinder.BUILT;
    }
}
