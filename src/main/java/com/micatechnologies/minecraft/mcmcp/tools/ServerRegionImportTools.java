package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.anvil.AnvilRegionFile;
import com.micatechnologies.minecraft.mcmcp.anvil.ChunkDigest;
import com.micatechnologies.minecraft.mcmcp.anvil.ChunkSelection;
import com.micatechnologies.minecraft.mcmcp.anvil.IdRemap;
import com.micatechnologies.minecraft.mcmcp.anvil.IdTable;
import com.micatechnologies.minecraft.mcmcp.anvil.ImportTally;
import com.micatechnologies.minecraft.mcmcp.anvil.NaturalBlocks;
import com.micatechnologies.minecraft.mcmcp.anvil.RegionManifest;
import com.micatechnologies.minecraft.mcmcp.anvil.UploadPieces;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.game.ServerLoad;
import com.micatechnologies.minecraft.mcmcp.game.ServerTickRecorder;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;

/**
 * {@code server_import_regions} and {@code server_regen_chunks}: whole chunks replaced on a running
 * server (#260), from Anvil region files prepared elsewhere or from the world's own generator.
 *
 * <h2>Two ways a chunk is written</h2>
 *
 * <ul>
 *   <li><b>In place</b>, for a chunk that is loaded: its sections, biomes, light and tile entities
 *       are swapped in the live {@code Chunk}, and the players who have it are sent it again. Only
 *       when nobody is watching it, unless the caller asked to replace under players.</li>
 *   <li><b>Beside the world</b> ("detached"), for a chunk that is not loaded and that no player is
 *       near: a new {@code Chunk} is built, never put in the loaded map, and handed to the world's own
 *       saver, which writes it in the server's own format (an id extender's included). Never while a
 *       player is near (Forge loads chunks for players off the server thread, and a save landing under
 *       such a load is lost), never when Forge's dormant chunk cache is on (it can hand an old chunk
 *       object back over the save), and never for a saved chunk with entities in it (those are
 *       loaded and written in place, so the entities stay).</li>
 * </ul>
 *
 * <p>Before each chunk is replaced, its old NBT goes into a backup of its own,
 * {@code <world>/mcmcp-undo-regions/<id>/}, which {@code server_undo} restores and nothing deletes on
 * its own. After the writes, each chunk is read back and its digest compared with the source's.
 *
 * <p>A chunk with a player near is not skipped: it waits and is tried again each second, and what is
 * still waiting when the call ends is listed with who is near, for the caller to call again. A chunk
 * already as the source has it reads as unchanged and costs nothing, so calling again is cheap.
 */
public final class ServerRegionImportTools {

    static final int MAX_WAIT_SECONDS = 600;
    /** Chunks one regeneration call covers; more is a job. */
    static final int MAX_REGEN_CHUNKS = 256;
    /** A chunk coordinate past this is past the world's edge. */
    static final int MAX_CHUNK_COORD = 1_875_000;
    /** Loaded chunks serialized in one server-thread task. */
    private static final int SCAN_SLICE = 4;
    /** Chunks loaded through the governor at once, for an in-place write. */
    private static final int LOAD_BATCH = 16;
    private static final int MAX_LISTED_NAMES = 20;

    private ServerRegionImportTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_import_regions")
            .title("Import region files")
            .description("Replace whole chunks of the running world with chunks from Anvil region files (r.X.Z.mca) "
                + "made elsewhere, without a restart: one region file a call (server_job_submit kind "
                + "'import_regions' for more). Block and biome ids are mapped to this server's by name, from the "
                + "source's registry.json (or blocks.json/biomes.json, or its level.dat); a block or biome this "
                + "server lacks refuses the import before anything is written. mode 'dryRun' (the default) only "
                + "reports chunks changed/new/unchanged, blocks by mod and tile entities that would be lost. "
                + "mode 'apply' backs up every chunk it replaces (server_undo lists and restores the backup), "
                + "writes at the server's pace, and reads each chunk back to verify it. keep 'refuse' (default) "
                + "refuses when a chunk holds blocks that are not natural terrain, 'skip' leaves those chunks; "
                + "'only' never touches a chunk reaching past its bounds. Chunks a player is near wait; those "
                + "still waiting are returned as pendingChunks with who is near: call again, and the chunks "
                + "already done read as unchanged. Entities in the files are not imported; the world's are left "
                + "alone. Not in a Cubic Chunks world.")
            .schema(JsonSchema.object()
                .property("source", described("object", "Where the files are: {\"inbox\": \"<group>\"} (uploaded "
                    + "with game_put_file), {\"dir\": \"<absolute path on the game's machine>\"} (not through the "
                    + "companion) or {\"backup\": \"<id>\"} (an earlier import's backup, to undo it)."))
                .property("region", regionSchema("The region file, [rx, rz] for r.rx.rz.mca. Needed when the source "
                    + "holds more than one."))
                .property("regions", regionsSchema("For a job: the region files to import, one part each. A direct "
                    + "call takes one."))
                .property("registry", described("object", "{\"file\": \"<name in the source>\"}: a JSON table "
                    + "({\"blocks\": {name: id}, \"biomes\": {...}} or flat {name: id}) or a level.dat. Default: "
                    + "registry.json, then blocks.json (+ biomes.json), then level.dat."))
                .integer("dimension", "Dimension id. Default 0.")
                .property("chunks", chunkBoxSchema())
                .property("only", onlySchema())
                .enumeration("mode", "dryRun (default) reports; apply writes.", "dryRun", "apply")
                .enumeration("keep", "A chunk holding blocks that are not natural terrain: refuse the call (default), "
                    + "skip the chunk, or off.", "refuse", "skip", "off")
                .stringArray("natural", "More blocks that count as natural: names or patterns like 'mod:*'.")
                .enumeration("nearPlayers", "A chunk a player is watching: wait (default) or replace it under them.",
                    "wait", "replace")
                .integer("waitSeconds", "How long to keep retrying chunks a player is near. Default 60.", 0,
                    MAX_WAIT_SECONDS)
                .enumeration("light", "source: the file's light and heights; recompute: sky light and heights "
                    + "worked out here, the rest relit by the game. Default: source where the file says its light "
                    + "is done.", "auto", "source", "recompute")
                .property("expect", described("object", "{\"manifest\": \"<file in the source>\"}: an export's "
                    + "manifest. A chunk whose world digest differs from it (built on since) follows onChanged."))
                .enumeration("onChanged", "With expect: skip (default), refuse or replace a chunk changed since the "
                    + "export.", "skip", "refuse", "replace")
                .bool("backup", "apply: back up every chunk replaced, for server_undo. Default true.")
                .bool("verify", "apply: read each written chunk back and compare. Default true.")
                .string("backupId", "Add to this backup (a job's parts share one). Normally left out.")
                .build())
            .serverOnly()
            .destructive()
            .idempotent()
            .handler(ServerRegionImportTools::importRegions)
            .build());

        McpRegistry.registerTool(McpTool.named("server_regen_chunks")
            .title("Regenerate chunks")
            .description("Put chunks back as the world's own generator makes them, for clearing a broken generator "
                + "patch: up to " + MAX_REGEN_CHUNKS + " chunks a call (server_job_submit kind 'regen_chunks' for "
                + "more). Chunks never generated are left alone. Same safety as server_import_regions: mode dryRun "
                + "(default) or apply, a backup server_undo restores, keep 'refuse' (default) for chunks holding "
                + "blocks that are not natural terrain, and chunks a player is near wait. Terrain only: "
                + "populate: true leaves population (trees, ores, mod decoration) to the game's own pass the next "
                + "time the chunk loads beside its neighbours, which writes up to 16 blocks into the +x and +z "
                + "neighbours, as all population does.")
            .schema(JsonSchema.object()
                .integer("dimension", "Dimension id. Default 0.")
                .property("chunks", chunkBoxSchema())
                .enumeration("mode", "dryRun (default) reports; apply writes.", "dryRun", "apply")
                .enumeration("keep", "As server_import_regions. Default refuse.", "refuse", "skip", "off")
                .stringArray("natural", "More blocks that count as natural: names or patterns like 'mod:*'.")
                .bool("populate", "Leave the chunks unpopulated, for the game's own population pass. Default false.")
                .enumeration("nearPlayers", "As server_import_regions.", "wait", "replace")
                .integer("waitSeconds", "As server_import_regions. Default 60.", 0, MAX_WAIT_SECONDS)
                .bool("backup", "apply: back up every chunk replaced. Default true.")
                .string("backupId", "Add to this backup (a job's parts share one). Normally left out.")
                .required("chunks")
                .build())
            .serverOnly()
            .destructive()
            .handler(ServerRegionImportTools::regen)
            .build());
    }

    /** A property schema of one type with a description. */
    static JsonObject described(String type, String description) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", type);
        schema.addProperty("description", description);
        return schema;
    }

    static JsonObject regionSchema(String description) {
        JsonObject schema = described("array", description);
        schema.add("items", Json.obj("type", "integer"));
        schema.addProperty("minItems", 2);
        schema.addProperty("maxItems", 2);
        return schema;
    }

    /** A list of [rx, rz]. */
    static JsonObject regionsSchema(String description) {
        JsonObject schema = described("array", description);
        schema.add("items", regionSchema("[rx, rz]"));
        schema.addProperty("maxItems", 1024);
        return schema;
    }

    static JsonObject chunkBoxSchema() {
        return JsonSchema.object()
            .describe("A box of chunks, in CHUNK coordinates (block >> 4).")
            .integer("x", "Chunk x of one corner.")
            .integer("z", "Chunk z of one corner.")
            .integer("toX", "Chunk x of the other corner. Defaults to x.")
            .integer("toZ", "Chunk z of the other corner. Defaults to z.")
            .required("x", "z")
            .build();
    }

    private static JsonObject onlySchema() {
        return JsonSchema.object()
            .describe("A mask in BLOCK coordinates: only chunks lying wholly inside are touched. Each bound optional.")
            .integer("minX", "Least x.")
            .integer("maxX", "Greatest x.")
            .integer("minZ", "Least z.")
            .integer("maxZ", "Greatest z.")
            .build();
    }

    // ------------------------------------------------------------------
    // Arguments
    // ------------------------------------------------------------------

    /** What a call asked for. */
    static final class Options {
        boolean apply;
        String keep = "refuse";
        NaturalBlocks natural = NaturalBlocks.of(Collections.<String>emptyList());
        boolean replaceUnderPlayers;
        int waitSeconds = 60;
        String light = "auto";
        boolean backup = true;
        boolean verify = true;
        int dimension;
        @Nullable
        int[] chunkBox;
        @Nullable
        Integer[] only;
        String onChanged = "skip";
        @Nullable
        String backupId;
        boolean populate;
        String tool = "server_import_regions";
    }

    static Options options(JsonObject args, String tool) {
        Options o = new Options();
        o.tool = tool;
        String mode = Json.getString(args, "mode", "dryRun");
        if (!"dryRun".equals(mode) && !"apply".equals(mode)) {
            throw new IllegalArgumentException("'mode' is dryRun or apply.");
        }
        o.apply = "apply".equals(mode);
        o.keep = oneOf(args, "keep", "refuse", "refuse", "skip", "off");
        o.natural = NaturalBlocks.of(Json.getStringList(args, "natural"));
        o.replaceUnderPlayers = "replace".equals(oneOf(args, "nearPlayers", "wait", "wait", "replace"));
        o.waitSeconds = Math.max(0, Math.min(MAX_WAIT_SECONDS, Json.getInt(args, "waitSeconds", 60)));
        o.light = oneOf(args, "light", "auto", "auto", "source", "recompute");
        o.backup = Json.getBoolean(args, "backup", true);
        o.verify = Json.getBoolean(args, "verify", true);
        o.dimension = Json.getInt(args, "dimension", 0);
        o.onChanged = oneOf(args, "onChanged", "skip", "skip", "refuse", "replace");
        o.populate = Json.getBoolean(args, "populate", false);
        o.backupId = Json.getString(args, "backupId", null);
        if (o.backupId != null && !RegionFiles.isBackupId(o.backupId)) {
            throw new IllegalArgumentException("'backupId' is an id a backup was given, like r1791392863587.");
        }
        JsonObject box = Json.getObject(args, "chunks");
        if (box != null) {
            if (!box.has("x") || !box.has("z")) {
                throw new IllegalArgumentException("'chunks' is {x, z, toX, toZ} in chunk coordinates.");
            }
            int x = Json.getInt(box, "x", 0);
            int z = Json.getInt(box, "z", 0);
            o.chunkBox = new int[] {x, z, Json.getInt(box, "toX", x), Json.getInt(box, "toZ", z)};
            for (int value : o.chunkBox) {
                if (Math.abs(value) > MAX_CHUNK_COORD) {
                    throw new IllegalArgumentException("'chunks' is in CHUNK coordinates (block >> 4), within "
                        + MAX_CHUNK_COORD + " of 0; " + value + " is past the world's edge.");
                }
            }
        }
        JsonObject only = Json.getObject(args, "only");
        if (only != null) {
            o.only = new Integer[4];
            String[] names = {"minX", "maxX", "minZ", "maxZ"};
            for (int i = 0; i < 4; i++) {
                if (only.has(names[i])) {
                    o.only[i] = Json.getInt(only, names[i], 0);
                }
            }
        }
        // Refuses an empty mask here, in the caller's words, before anything is read.
        ChunkSelection.of(o.chunkBox, o.only);
        return o;
    }

    private static String oneOf(JsonObject args, String key, String fallback, String... allowed) {
        String value = Json.getString(args, key, fallback);
        for (String option : allowed) {
            if (option.equals(value)) {
                return value;
            }
        }
        throw new IllegalArgumentException("'" + key + "' is one of " + String.join(", ", allowed) + ".");
    }

    /** Why this caller may not run a region tool now, or null. */
    @Nullable
    static String accessRefusal(ToolContext context, boolean writes) {
        if (!McmcpConfig.isRegionImportEnabled() && writes) {
            return "Whole-chunk writes are off on this server (regions.enableRegionImport in the MCMCP config).";
        }
        Principal principal = context.getPrincipal();
        if (principal.isCompanion()) {
            // The dispatcher and a job's submit admit by class; this is for the paths that reach here another
            // way (a restore through server_undo).
            return principal.has(Principal.CLASS_REGIONS) ? null : "Whole-chunk region work needs the "
                + "mcmcp.companion." + Principal.CLASS_REGIONS + " permission node, which your access does not "
                + "include.";
        }
        if (writes && !McmcpConfig.isAllowWorldEdits()) {
            return "Writing to the world is disabled by permissions.allowWorldEdits in the MCMCP config.";
        }
        return null;
    }

    // ------------------------------------------------------------------
    // The world, once a call
    // ------------------------------------------------------------------

    /** What the call needs to know about the world, read on the server thread and holding no world object. */
    static final class Setup {
        @Nullable
        String refusal;
        boolean hasSky;
        int viewDistance;
        /** Whether a saved chunk may be written beside the world: the saver is visible and the dormant cache off. */
        boolean detachedForSaved;
        File worldDirectory;
        final Map<Integer, String> blockNames = new HashMap<>();
        final Map<String, Integer> blockIds = new HashMap<>();
        final Map<String, Integer> biomeIds = new HashMap<>();
        boolean extendedBiomes;
        int chunksPerTick;
    }

    static Setup setup(ToolContext context, final int dimension) {
        return context.onGameThread(() -> {
            Setup s = new Setup();
            WorldServer world;
            try {
                world = ServerWorldTools.requireWorld(dimension);
            }
            catch (IllegalStateException e) {
                s.refusal = e.getMessage() + ".";
                return s;
            }
            if (WorldHeight.isCubic(world)) {
                s.refusal = "Dimension " + dimension + " is a Cubic Chunks world, which keeps its blocks in cubes, not "
                    + "Anvil region files: whole-chunk import, export and regeneration do not apply to it.";
                return s;
            }
            ChunkProviderServer provider = world.getChunkProvider();
            if (!(provider.chunkLoader instanceof AnvilChunkLoader) || !RegionChunks.canSerialize()) {
                s.refusal = "This world's chunks are not saved by the game's own Anvil saver, or MCMCP cannot reach it, "
                    + "so whole chunks cannot be read or written here.";
                return s;
            }
            if (world.disableLevelSaving) {
                s.refusal = "Saving is off in dimension " + dimension + " (save-off): a chunk written beside the world "
                    + "would not reach disk. Turn saving on (save-on) and try again.";
                return s;
            }
            s.hasSky = world.provider.hasSkyLight();
            MinecraftServer server = world.getMinecraftServer();
            s.viewDistance = server == null ? 10 : server.getPlayerList().getViewDistance();
            s.detachedForSaved = RegionChunks.dormantCacheSize() == 0
                && ServerBiomeTools.beingSavedOf(provider) != null;
            s.worldDirectory = ServerWorldTools.requireWorld(0).getSaveHandler().getWorldDirectory();
            for (Block block : Block.REGISTRY) {
                ResourceLocation name = Block.REGISTRY.getNameForObject(block);
                if (name != null) {
                    int id = Block.getIdFromBlock(block);
                    s.blockNames.put(id, name.toString());
                    s.blockIds.put(name.toString(), id);
                }
            }
            for (net.minecraft.world.biome.Biome biome : net.minecraft.world.biome.Biome.REGISTRY) {
                if (biome.getRegistryName() != null) {
                    s.biomeIds.put(biome.getRegistryName().toString(), net.minecraft.world.biome.Biome.getIdForBiome(biome));
                }
            }
            s.extendedBiomes = ServerBiomeWriteTools.extenderPresent();
            s.chunksPerTick = McmcpConfig.getRegionChunksPerTick();
            return s;
        });
    }

    // ------------------------------------------------------------------
    // server_import_regions
    // ------------------------------------------------------------------

    private static ToolResult importRegions(ToolContext context) throws Exception {
        Options o;
        try {
            o = options(context.getArguments(), "server_import_regions");
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        String refused = accessRefusal(context, o.apply);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        JsonObject source = Json.getObject(context.getArguments(), "source");
        if (source == null) {
            return ToolResult.error("'source' says where the region files are: {\"inbox\": \"<group>\"}, "
                + "{\"dir\": \"<path>\"} or {\"backup\": \"<id>\"}.");
        }
        Setup s = setup(context, o.dimension);
        if (s.refusal != null) {
            return ToolResult.error(s.refusal);
        }
        File folder;
        boolean fromBackup = false;
        try {
            if (source.has("inbox")) {
                String group = Json.getString(source, "inbox", null);
                String bad = UploadPieces.nameRefusal("inbox", group);
                if (bad != null) {
                    return ToolResult.error(bad);
                }
                folder = new File(new File(RegionFiles.inboxRoot(), InboxTools.ownerOf(context)), group);
            }
            else if (source.has("dir")) {
                if (context.getPrincipal().isCompanion()) {
                    return ToolResult.error("A folder on the server's disk is not a source through the companion: "
                        + "send the files with game_put_file and use {\"inbox\": \"<group>\"}.");
                }
                folder = new File(Json.getString(source, "dir", ""));
                if (!folder.isAbsolute()) {
                    return ToolResult.error("'source.dir' is an absolute path on the game's machine.");
                }
            }
            else if (source.has("backup")) {
                String id = Json.getString(source, "backup", null);
                if (!RegionFiles.isBackupId(id)) {
                    return ToolResult.error("'source.backup' is a region backup's id, as server_undo op list gives it.");
                }
                folder = new File(RegionFiles.backupRoot(s.worldDirectory), id);
                fromBackup = true;
            }
            else {
                return ToolResult.error("'source' is {\"inbox\": ...}, {\"dir\": ...} or {\"backup\": ...}.");
            }
        }
        catch (RuntimeException e) {
            return ToolResult.error("'source' could not be read: " + e.getMessage());
        }
        if (!folder.isDirectory()) {
            return ToolResult.error("There is no source folder at " + folder + " on the game's machine.");
        }
        Map<String, File> files = RegionFiles.regionFiles(folder);
        if (files.isEmpty()) {
            return ToolResult.error("The source holds no region files (r.X.Z.mca), in it or in its region folder.");
        }
        int[] region;
        try {
            region = regionArgument(context.getArguments());
        }
        catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException e) {
            return ToolResult.error(e.getMessage() == null ? "'region' is [rx, rz]." : e.getMessage());
        }
        File regionFile;
        if (region == null) {
            if (files.size() != 1) {
                return ToolResult.error("The source holds " + files.size() + " region files; name one with 'region' "
                    + "[rx, rz], or submit a job of kind import_regions with 'regions'.");
            }
            regionFile = files.values().iterator().next();
            region = AnvilRegionFile.coordinates(regionFile.getName());
        }
        else {
            regionFile = files.get("r." + region[0] + "." + region[1] + ".mca");
            if (regionFile == null) {
                return ToolResult.error("The source has no r." + region[0] + "." + region[1] + ".mca.");
            }
        }

        IdTable table;
        try {
            table = registryOf(folder, Json.getObject(context.getArguments(), "registry"));
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        catch (IOException e) {
            return ToolResult.error("The source's registry could not be read: " + e.getMessage());
        }
        RegionManifest expect = null;
        JsonObject expectArg = Json.getObject(context.getArguments(), "expect");
        if (expectArg != null && !fromBackup) {
            String name = Json.getString(expectArg, "manifest", null);
            String bad = UploadPieces.nameRefusal("expect.manifest", name);
            if (bad != null) {
                return ToolResult.error(bad);
            }
            try {
                expect = RegionFiles.readManifestFile(new File(folder, name));
            }
            catch (IllegalArgumentException | IOException e) {
                return ToolResult.error("The expect manifest could not be read: " + e.getMessage());
            }
            if (expect == null) {
                return ToolResult.error("There is no '" + name + "' in the source.");
            }
        }
        if (fromBackup) {
            // A restore puts back exactly what was there: nothing is kept, nothing compared with an export.
            o.keep = "off";
        }
        Outcome outcome = run(context, o, s, new FileSource(regionFile, region, table, s, o), region, expect);
        return outcome.toResult();
    }

    @Nullable
    static int[] regionArgument(JsonObject args) {
        JsonArray region = Json.getArray(args, "region");
        if (region == null) {
            JsonArray regions = Json.getArray(args, "regions");
            if (regions != null && regions.size() == 1 && regions.get(0).isJsonArray()) {
                region = regions.get(0).getAsJsonArray();
            }
            else if (regions != null && regions.size() > 1) {
                throw new IllegalArgumentException("A direct call imports one region; for " + regions.size()
                    + " submit a job of kind import_regions.");
            }
        }
        if (region == null) {
            return null;
        }
        if (region.size() != 2) {
            throw new IllegalArgumentException("'region' is [rx, rz].");
        }
        return new int[] {region.get(0).getAsInt(), region.get(1).getAsInt()};
    }

    /** The source's id table: the one named, else registry.json, blocks.json (+ biomes.json), level.dat. */
    static IdTable registryOf(File folder, @Nullable JsonObject registry) throws IOException {
        if (registry != null && registry.has("file")) {
            String name = Json.getString(registry, "file", null);
            String bad = UploadPieces.nameRefusal("registry.file", name);
            if (bad != null) {
                throw new IllegalArgumentException(bad);
            }
            File named = new File(folder, name);
            if (!named.isFile()) {
                throw new IllegalArgumentException("There is no registry file '" + name + "' in the source.");
            }
            IdTable table = RegionFiles.readRegistry(named);
            // A flat blocks table names no biomes: a biomes.json beside it does.
            File biomes = new File(folder, "biomes.json");
            if (table.biomes().isEmpty() && !"biomes.json".equals(name) && biomes.isFile()) {
                return new IdTable(table.blocks(), RegionFiles.readRegistry(biomes).blocks());
            }
            return table;
        }
        File json = new File(folder, RegionFiles.REGISTRY);
        if (json.isFile()) {
            return RegionFiles.readRegistry(json);
        }
        File blocks = new File(folder, "blocks.json");
        if (blocks.isFile()) {
            IdTable table = RegionFiles.readRegistry(blocks);
            File biomes = new File(folder, "biomes.json");
            if (biomes.isFile()) {
                IdTable biomeTable = RegionFiles.readRegistry(biomes);
                return new IdTable(table.blocks(), biomeTable.blocks());
            }
            return table;
        }
        File level = new File(folder, "level.dat");
        if (level.isFile()) {
            return RegionFiles.readRegistry(level);
        }
        throw new IllegalArgumentException("The source carries no registry (registry.json, blocks.json or level.dat), "
            + "so its block ids cannot be matched to this server's by name. Add one, or name it with "
            + "registry: {\"file\": ...}.");
    }

    // ------------------------------------------------------------------
    // server_regen_chunks
    // ------------------------------------------------------------------

    private static ToolResult regen(ToolContext context) throws Exception {
        Options o;
        try {
            o = options(context.getArguments(), "server_regen_chunks");
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
        o.light = "recompute";
        o.verify = false;
        String refused = accessRefusal(context, o.apply);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        if (o.chunkBox == null) {
            return ToolResult.error("'chunks' is the box of chunks to regenerate, {x, z, toX, toZ} in chunk coordinates.");
        }
        long count = ChunkSelection.count(o.chunkBox[0], o.chunkBox[1], o.chunkBox[2], o.chunkBox[3]);
        if (count > MAX_REGEN_CHUNKS) {
            return ToolResult.error("That box is " + count + " chunks; one call regenerates at most " + MAX_REGEN_CHUNKS
                + ". Submit it as server_job_submit kind 'regen_chunks' with these arguments.");
        }
        Setup s = setup(context, o.dimension);
        if (s.refusal != null) {
            return ToolResult.error(s.refusal);
        }
        Outcome outcome = run(context, o, s, new GeneratorSource(context, o), null, null);
        return outcome.toResult();
    }

    // ------------------------------------------------------------------
    // Where chunks come from
    // ------------------------------------------------------------------

    /** The chunks a call may write, and what goes into each. */
    interface ChunkSource {
        /** The chunks the call covers, in order, with their counts in {@code tally}. */
        List<Long> chunks(ImportTally tally);

        /** Whether chunks have a digest to compare with the world's (an import does; a regeneration does not). */
        boolean compares();

        /**
         * Scans a chunk: its digest and counts, nothing built. Null when it is malformed or not mapped,
         * which {@code tally} records.
         */
        @Nullable
        RegionChunks.Incoming scan(long key, ImportTally tally) throws Exception;

        /** Builds what goes into a chunk. Null when it cannot be (recorded as a failure by the caller). */
        @Nullable
        RegionChunks.Incoming build(long key) throws Exception;

        /** The registry refusal found by scanning, or null. */
        @Nullable
        String refusal();

        boolean biomeTable();

        int changedIds();

        void close();
    }

    /** Chunks of one region file. */
    static final class FileSource implements ChunkSource {
        private final File file;
        private final int[] region;
        private final RegionChunks.Decoder decoder;
        private final boolean biomeTable;
        private final IdRemap blocks;
        private final IdRemap biomes;
        @Nullable
        private AnvilRegionFile reader;
        private ChunkSelection selection;

        FileSource(File file, int[] region, IdTable table, Setup s, Options o) {
            this.file = file;
            this.region = region;
            this.blocks = new IdRemap("block", table.blocks(), name -> s.blockIds.getOrDefault(name, -1));
            this.biomes = new IdRemap("biome", table.biomes(), name -> s.biomeIds.getOrDefault(name, -1));
            this.biomeTable = !table.biomes().isEmpty();
            this.decoder = new RegionChunks.Decoder(blocks, biomes, s.hasSky, o.light, s.extendedBiomes, s.blockNames);
            this.selection = ChunkSelection.of(o.chunkBox, o.only);
        }

        private AnvilRegionFile reader() throws IOException {
            if (reader == null) {
                reader = new AnvilRegionFile(file);
            }
            return reader;
        }

        @Override
        public List<Long> chunks(ImportTally tally) {
            List<Long> keys = new ArrayList<>();
            AnvilRegionFile open;
            try {
                open = reader();
            }
            catch (IOException e) {
                throw new IllegalArgumentException(file.getName() + " is not a region file: " + e.getMessage());
            }
            tally.inFile = open.count();
            for (int lz = 0; lz < AnvilRegionFile.SIDE; lz++) {
                for (int lx = 0; lx < AnvilRegionFile.SIDE; lx++) {
                    int x = region[0] * AnvilRegionFile.SIDE + lx;
                    int z = region[1] * AnvilRegionFile.SIDE + lz;
                    if (open.has(lx, lz) && selection.selects(x, z)) {
                        keys.add(ChunkKeys.of(x, z));
                    }
                }
            }
            tally.selected = keys.size();
            return keys;
        }

        @Override
        public boolean compares() {
            return true;
        }

        private byte[] bytes(long key) throws IOException {
            int x = ChunkKeys.x(key);
            int z = ChunkKeys.z(key);
            return reader().read(x & 31, z & 31);
        }

        @Override
        @Nullable
        public RegionChunks.Incoming scan(long key, ImportTally tally) {
            int x = ChunkKeys.x(key);
            int z = ChunkKeys.z(key);
            try {
                byte[] bytes = bytes(key);
                if (bytes == null) {
                    throw new RegionChunks.Malformed("its slot is empty");
                }
                RegionChunks.Incoming in = decoder.decode(bytes, x, z, false, tally);
                tally.tileEntitiesIncoming += in.tiles.size();
                return in.mapped ? in : null;
            }
            catch (IOException | RegionChunks.Malformed e) {
                tally.malformed++;
                ImportTally.list(tally.malformedChunks, x, z, "reason", e.getMessage());
                return null;
            }
        }

        @Override
        @Nullable
        public RegionChunks.Incoming build(long key) throws Exception {
            byte[] bytes = bytes(key);
            if (bytes == null) {
                return null;
            }
            RegionChunks.Incoming in = decoder.decode(bytes, ChunkKeys.x(key), ChunkKeys.z(key), true, null);
            return in.mapped ? in : null;
        }

        @Override
        @Nullable
        public String refusal() {
            List<String> reasons = new ArrayList<>();
            if (!blocks.complete()) {
                reasons.add(blocks.missingCount() + " block id(s) the chunks use have no block of that name on this "
                    + "server: " + String.join(", ", blocks.missing(MAX_LISTED_NAMES)));
            }
            if (!biomes.complete()) {
                reasons.add(biomes.missingCount() + " biome id(s) the chunks use have no biome of that name on this "
                    + "server: " + String.join(", ", biomes.missing(MAX_LISTED_NAMES)));
            }
            if (!decoder.badStates.isEmpty()) {
                reasons.add("these block states are not states of their block on this server: "
                    + String.join(", ", first(decoder.badStates)));
            }
            if (!decoder.badBiomes.isEmpty()) {
                reasons.add("these biomes cannot be held here: " + String.join(", ", first(decoder.badBiomes)));
            }
            return reasons.isEmpty() ? null : String.join("; ", reasons) + ".";
        }

        @Override
        public boolean biomeTable() {
            return biomeTable;
        }

        @Override
        public int changedIds() {
            return blocks.changed() + biomes.changed();
        }

        @Override
        public void close() {
            if (reader != null) {
                try {
                    reader.close();
                }
                catch (IOException e) {
                    Mcmcp.LOGGER.debug("MCMCP could not close " + file, e);
                }
                reader = null;
            }
        }
    }

    private static List<String> first(Set<String> names) {
        List<String> list = new ArrayList<>();
        for (String name : names) {
            if (list.size() >= MAX_LISTED_NAMES) {
                break;
            }
            list.add(name);
        }
        return list;
    }

    /** Chunks as the world's generator makes them. */
    static final class GeneratorSource implements ChunkSource {
        private final ToolContext context;
        private final Options o;

        GeneratorSource(ToolContext context, Options o) {
            this.context = context;
            this.o = o;
        }

        @Override
        public List<Long> chunks(ImportTally tally) {
            int[] box = o.chunkBox;
            List<Long> keys = new ArrayList<>();
            for (int z = Math.min(box[1], box[3]); z <= Math.max(box[1], box[3]); z++) {
                for (int x = Math.min(box[0], box[2]); x <= Math.max(box[0], box[2]); x++) {
                    keys.add(ChunkKeys.of(x, z));
                }
            }
            tally.selected = keys.size();
            return keys;
        }

        @Override
        public boolean compares() {
            return false;
        }

        @Override
        public RegionChunks.Incoming scan(long key, ImportTally tally) {
            RegionChunks.Incoming in = new RegionChunks.Incoming();
            in.x = ChunkKeys.x(key);
            in.z = ChunkKeys.z(key);
            return in;
        }

        @Override
        @Nullable
        public RegionChunks.Incoming build(final long key) {
            final int dimension = o.dimension;
            final boolean populate = o.populate;
            // The generator is the world's and not thread-safe: on the server thread, one chunk a task.
            return context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                Chunk fresh = world.getChunkProvider().chunkGenerator.generateChunk(ChunkKeys.x(key), ChunkKeys.z(key));
                RegionChunks.Incoming in = new RegionChunks.Incoming();
                in.x = ChunkKeys.x(key);
                in.z = ChunkKeys.z(key);
                in.storage = fresh.getBlockStorageArray().clone();
                in.biomes = ServerBiomeTools.loadedBiomes(fresh);
                in.lightFromSource = false;
                in.populated = !populate;
                return in;
            });
        }

        @Override
        @Nullable
        public String refusal() {
            return null;
        }

        @Override
        public boolean biomeTable() {
            return true;
        }

        @Override
        public int changedIds() {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    // ------------------------------------------------------------------
    // The run
    // ------------------------------------------------------------------

    /** What the scan found about one chunk. */
    static final class Plan {
        ImportTally.Kind kind;
        @Nullable
        ChunkDigest.Result source;
        boolean withBiomes;
        @Nullable
        RegionChunks.Summary live;
        int entities;
    }

    /** A call's end: its result, and whether it is an error. */
    static final class Outcome {
        final JsonObject json;
        @Nullable
        final String error;

        Outcome(JsonObject json, @Nullable String error) {
            this.json = json;
            this.error = error;
        }

        ToolResult toResult() {
            return error == null ? ToolResult.structured(json) : ToolResult.error(error).withStructured(json);
        }
    }

    /**
     * Scans, and with mode apply writes, one region's worth of chunks. The whole of an import or a
     * regeneration, and of a restore, one region at a time.
     */
    static Outcome run(ToolContext context, Options o, Setup s, ChunkSource source, @Nullable int[] region,
                       @Nullable RegionManifest expect) throws Exception {
        long started = System.nanoTime();
        ImportTally tally = new ImportTally();
        try {
            List<Long> keys;
            try {
                keys = source.chunks(tally);
            }
            catch (IllegalArgumentException e) {
                return new Outcome(new JsonObject(), e.getMessage());
            }
            Map<Long, Plan> plans = new LinkedHashMap<>();
            for (long key : keys) {
                context.getCancellation().throwIfCancelled();
                RegionChunks.Incoming in = source.scan(key, tally);
                if (in == null) {
                    continue;
                }
                Plan plan = new Plan();
                plan.source = in.digest;
                plan.withBiomes = in.biomes != null;
                plan.entities = in.entities;
                plans.put(key, plan);
            }
            if (!keys.isEmpty() && tally.malformed == keys.size()) {
                // Not one chunk it names can be read: its header is damaged, or it is not a region file.
                JsonObject json = tally.dryRun(region, o.dimension, source.biomeTable(), source.changedIds(),
                    millis(started));
                return new Outcome(json, "Not one of the " + keys.size() + " chunks this region file names could be "
                    + "read (malformedChunks): its header is damaged, or it is not a region file. Nothing was written.");
            }
            String registryRefusal = source.refusal();
            if (registryRefusal != null) {
                // Not even a dry run goes on: every count after this would be of chunks that cannot be written.
                JsonObject json = tally.dryRun(region, o.dimension, source.biomeTable(), source.changedIds(),
                    millis(started));
                return new Outcome(json, "The import is refused, and nothing was written: " + registryRefusal
                    + " Install the mods those come from, or leave out the chunks that use them ('chunks', 'only').");
            }

            // What the world holds there now.
            scanWorld(context, o.dimension, plans);
            List<Long> targets = new ArrayList<>();
            List<String> refusals = new ArrayList<>();
            for (Map.Entry<Long, Plan> entry : plans.entrySet()) {
                long key = entry.getKey();
                Plan plan = entry.getValue();
                int x = ChunkKeys.x(key);
                int z = ChunkKeys.z(key);
                RegionChunks.Summary live = plan.live;
                if (!source.compares()) {
                    plan.kind = live == null ? ImportTally.Kind.NEW : ImportTally.Kind.CHANGED;
                    if (plan.kind == ImportTally.Kind.NEW) {
                        // Regeneration leaves a chunk never generated to the game.
                        tally.notGenerated++;
                        continue;
                    }
                }
                else {
                    plan.kind = ImportTally.classify(live != null, live == null || live.digest == null ? null
                        : live.digest.of(plan.withBiomes), plan.source == null ? "" : plan.source.of(plan.withBiomes));
                }
                if (plan.kind == ImportTally.Kind.UNCHANGED) {
                    tally.unchanged++;
                    continue;
                }
                if (expect != null && live != null) {
                    RegionManifest.Entry was = expect.chunks.get(RegionManifest.key(x, z));
                    if (was != null && was.digest != null && (live.digest == null || !was.digest.equals(live.digest.full))) {
                        tally.changedSinceExport++;
                        ImportTally.list(tally.changedSinceExportChunks, x, z, null, null);
                        if ("skip".equals(o.onChanged)) {
                            continue;
                        }
                    }
                }
                if (live != null && !"off".equals(o.keep)) {
                    List<String> built = new ArrayList<>();
                    for (Map.Entry<Integer, Long> block : live.blocks.entrySet()) {
                        String name = s.blockNames.get(block.getKey());
                        if (name == null) {
                            name = "id " + block.getKey();
                        }
                        if (!o.natural.isNatural(name)) {
                            built.add(name);
                            ImportTally.add(tally.nonNatural, name, block.getValue());
                        }
                    }
                    if (!built.isEmpty()) {
                        tally.keptNonNatural++;
                        Collections.sort(built);
                        ImportTally.list(tally.kept, x, z, "blocks", built.size() > 8 ? built.subList(0, 8) : built);
                        continue;
                    }
                }
                if (plan.kind == ImportTally.Kind.NEW) {
                    tally.created++;
                }
                else {
                    tally.changed++;
                    for (String id : live.tileIds) {
                        tally.tileEntitiesLost++;
                        ImportTally.add(tally.lostIds, id, 1L);
                    }
                }
                tally.entitiesIgnored += plan.entities;
                targets.add(key);
            }
            if ("refuse".equals(o.keep) && tally.keptNonNatural > 0) {
                refusals.add(tally.keptNonNatural + " chunk(s) hold blocks that are not natural terrain (keptChunks, "
                    + "nonNaturalBlocks): keep 'skip' leaves them, 'natural' adds blocks that count as terrain, "
                    + "keep 'off' replaces them anyway");
            }
            if ("refuse".equals(o.onChanged) && tally.changedSinceExport > 0) {
                refusals.add(tally.changedSinceExport + " chunk(s) changed in the world since the export "
                    + "(changedSinceExportChunks)");
            }
            if (!source.compares() && tally.notGenerated > 0) {
                tally.notes.add(tally.notGenerated + " chunk(s) were never generated and are left to the game.");
            }

            if (!o.apply) {
                JsonObject json = tally.dryRun(region, o.dimension, source.biomeTable(), source.changedIds(),
                    millis(started));
                if (!refusals.isEmpty()) {
                    json.add("refusals", Json.arrayOfStrings(refusals));
                }
                return new Outcome(json, null);
            }
            if (!refusals.isEmpty()) {
                JsonObject json = tally.dryRun(region, o.dimension, source.biomeTable(), source.changedIds(),
                    millis(started));
                json.add("refusals", Json.arrayOfStrings(refusals));
                return new Outcome(json, "Refused before anything was written: " + String.join("; ", refusals)
                    + ". The result has the counts a dry run gives.");
            }
            tally.created = 0;
            Writing writing = new Writing(context, o, s, source, tally, plans);
            try {
                writing.write(targets);
            }
            finally {
                writing.finishBackup(region);
            }
            if (o.verify && source.compares()) {
                writing.verify();
            }
            JsonObject json = tally.apply(region, o.dimension, writing.backupJson(), o.verify && source.compares(),
                millis(started));
            String error = null;
            if (tally.verifyMismatched > 0) {
                error = tally.verifyMismatched + " written chunk(s) did not read back as the source has them "
                    + "(mismatchedChunks). The backup " + writing.backupId + " holds what they were.";
            }
            else if (tally.pending > 0 && context.isJob()) {
                // A job's part that ends with chunks waiting would be counted done: fail it instead, so the
                // job says so. Submitting the job again finishes them: the rest read as unchanged.
                error = tally.pending + " chunk(s) still had a player near when the wait ran out (pendingChunks). "
                    + "Submit the job again once they have moved: the chunks already written read as unchanged.";
            }
            return new Outcome(json, error);
        }
        finally {
            source.close();
        }
    }

    private static long millis(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }

    /**
     * Reads what the world holds at each planned chunk: a loaded chunk through the game's own writer,
     * a few a task; one not loaded from its saved copy, off the server thread.
     */
    private static void scanWorld(ToolContext context, final int dimension, Map<Long, Plan> plans) throws Exception {
        final List<Long> keys = new ArrayList<>(plans.keySet());
        int at = 0;
        while (at < keys.size()) {
            context.getCancellation().throwIfCancelled();
            final int from = at;
            // In memory (loaded, or waiting in the saver's queue) on the server thread, as copies.
            final Map<Long, NBTTagCompound> inMemory = new HashMap<>();
            final Set<Long> generated = new HashSet<>();
            final int[] next = {from};
            final File[] location = {null};
            context.onGameThread(() -> {
                WorldServer world = ServerWorldTools.requireWorld(dimension);
                ChunkProviderServer provider = world.getChunkProvider();
                location[0] = RegionChunks.saveLocation(provider);
                int serialized = 0;
                int i = from;
                for (; i < keys.size() && i - from < 256; i++) {
                    long key = keys.get(i);
                    int x = ChunkKeys.x(key);
                    int z = ChunkKeys.z(key);
                    Chunk chunk = provider.getLoadedChunk(x, z);
                    if (chunk != null) {
                        if (serialized >= SCAN_SLICE) {
                            break;
                        }
                        try {
                            NBTTagCompound root = RegionChunks.serialize(world, chunk);
                            if (root != null) {
                                inMemory.put(key, root);
                            }
                        }
                        catch (ReflectiveOperationException | RuntimeException e) {
                            Mcmcp.LOGGER.debug("MCMCP could not read chunk " + x + "," + z + " for an import", e);
                        }
                        generated.add(key);
                        serialized++;
                    }
                    else if (provider.isChunkGeneratedAt(x, z)) {
                        generated.add(key);
                        NBTTagCompound queued = RegionChunks.pendingCopy(provider, x, z);
                        if (queued != null) {
                            inMemory.put(key, queued);
                        }
                    }
                }
                next[0] = i;
                return null;
            });
            // On disk off it.
            for (int i = from; i < next[0]; i++) {
                long key = keys.get(i);
                if (!generated.contains(key)) {
                    continue;
                }
                NBTTagCompound root = inMemory.get(key);
                if (root == null && location[0] != null) {
                    try {
                        root = RegionChunks.diskRoot(location[0], ChunkKeys.x(key), ChunkKeys.z(key));
                    }
                    catch (IOException e) {
                        root = null;
                    }
                }
                plans.get(key).live = root == null ? emptySummary() : RegionChunks.summarize(root);
            }
            at = Math.max(next[0], from + 1);
            if (next[0] == from) {
                // Nothing was read: the first chunk failed to serialize. Count it as changed and move on.
                plans.get(keys.get(from)).live = emptySummary();
            }
        }
    }

    private static RegionChunks.Summary emptySummary() {
        return new RegionChunks.Summary();
    }

    // ------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------

    /** What happened to one chunk in one try. */
    private enum Status { DONE_IN_PLACE, DONE_DETACHED, CREATED, WAIT, LOAD, RETRY, FAILED }

    private static final class Step {
        final long key;
        final Status status;
        @Nullable
        final List<String> near;
        @Nullable
        final String reason;
        int removed;
        int added;

        Step(long key, Status status, @Nullable List<String> near, @Nullable String reason) {
            this.key = key;
            this.status = status;
            this.near = near;
            this.reason = reason;
        }
    }

    /** The apply half of a run: the paced loop, the backup and the read-back. */
    static final class Writing {
        private final ToolContext context;
        private final Options o;
        private final Setup s;
        private final ChunkSource source;
        private final ImportTally tally;
        private final Map<Long, Plan> plans;
        @Nullable
        private RegionFiles.Writer backup;
        @Nullable
        private RegionManifest manifest;
        @Nullable
        String backupId;
        @Nullable
        private File backupFolder;
        private long bytesBefore;
        private int createdHere;
        /** Written chunks, and whether beside the world. */
        private final Map<Long, Boolean> written = new LinkedHashMap<>();

        Writing(ToolContext context, Options o, Setup s, ChunkSource source, ImportTally tally, Map<Long, Plan> plans) {
            this.context = context;
            this.o = o;
            this.s = s;
            this.source = source;
            this.tally = tally;
            this.plans = plans;
        }

        private void openBackup() throws IOException {
            if (!o.backup || backup != null) {
                return;
            }
            backupId = o.backupId != null ? o.backupId : RegionFiles.newBackupId();
            backupFolder = new File(RegionFiles.backupRoot(s.worldDirectory), backupId);
            if (!backupFolder.isDirectory() && !backupFolder.mkdirs()) {
                throw new IOException("Could not make the backup folder " + backupFolder);
            }
            // A job's parts share one backup: each call reports only what it added.
            bytesBefore = RegionFiles.sizeOf(backupFolder);
            RegionManifest existing = RegionFiles.readManifest(backupFolder);
            manifest = existing != null ? existing : new RegionManifest();
            manifest.dimension = o.dimension;
            if (existing == null) {
                Principal principal = context.getPrincipal();
                manifest.meta.addProperty("id", backupId);
                manifest.meta.addProperty("kind", "regions");
                manifest.meta.addProperty("tool", o.tool);
                manifest.meta.addProperty("at", System.currentTimeMillis());
                manifest.meta.addProperty("by", context.callerLabel());
                manifest.meta.addProperty("owner", ServerUndoTools.ownerOf(context));
                if (principal.isCompanion()) {
                    manifest.meta.addProperty("ownerName", principal.getPlayerName());
                }
            }
            // The server's own table, so a restore maps these chunks back by name even after a mod update.
            File registry = new File(backupFolder, RegionFiles.REGISTRY);
            if (!registry.isFile()) {
                RegionFiles.writeJson(registry, RegionFiles.serverRegistry());
            }
            backup = new RegionFiles.Writer(backupFolder);
        }

        void write(List<Long> targets) throws Exception {
            if (targets.isEmpty()) {
                return;
            }
            openBackup();
            Deque<Long> queue = new ArrayDeque<>(targets);
            Map<Long, Long> waiting = new LinkedHashMap<>();
            Map<Long, List<String>> nearBy = new HashMap<>();
            List<Long> toLoad = new ArrayList<>();
            long deadline = System.currentTimeMillis() + o.waitSeconds * 1000L;
            // A call someone waits on stops waiting for a struggling server too; a job waits it out.
            long loadDeadline = System.currentTimeMillis() + Math.max(o.waitSeconds, 60) * 1000L;
            long lastTick = -1L;
            int done = 0;
            int total = targets.size();
            while (!queue.isEmpty() || !waiting.isEmpty() || !toLoad.isEmpty()) {
                context.getCancellation().throwIfCancelled();
                if (ServerLoad.level() != ServerLoad.Level.OK) {
                    if (!context.isJob() && System.currentTimeMillis() >= loadDeadline) {
                        tally.notes.add("The server stayed busy (" + ServerLoad.describe() + "), so the chunks not "
                            + "yet written are listed as pending. Call again once it recovers.");
                        break;
                    }
                    context.awaitBudget(1000L, "Waiting: the server is " + ServerLoad.describe());
                    continue;
                }
                if (!toLoad.isEmpty() && (toLoad.size() >= LOAD_BATCH || queue.isEmpty())) {
                    List<Long> batch = new ArrayList<>(toLoad);
                    toLoad.clear();
                    for (Step step : writeLoaded(batch)) {
                        done += settle(step, queue, waiting, nearBy, toLoad);
                    }
                    continue;
                }
                if (queue.isEmpty()) {
                    long now = System.currentTimeMillis();
                    boolean promoted = false;
                    for (java.util.Iterator<Map.Entry<Long, Long>> it = waiting.entrySet().iterator(); it.hasNext(); ) {
                        Map.Entry<Long, Long> entry = it.next();
                        if (entry.getValue() <= now) {
                            queue.add(entry.getKey());
                            it.remove();
                            promoted = true;
                        }
                    }
                    if (promoted) {
                        continue;
                    }
                    if (now >= deadline) {
                        break;
                    }
                    context.awaitBudget(250L, "Waiting for players to move away from " + waiting.size() + " chunk(s)");
                    continue;
                }
                // At most one batch a tick, so chunksPerTick means what it says.
                long tick = ServerTickRecorder.tickCount();
                if (tick == lastTick) {
                    Thread.sleep(5L);
                    continue;
                }
                final List<RegionChunks.Incoming> batch = new ArrayList<>();
                while (!queue.isEmpty() && batch.size() < Math.max(1, s.chunksPerTick)) {
                    long key = queue.poll();
                    RegionChunks.Incoming in;
                    try {
                        in = source.build(key);
                    }
                    catch (RegionChunks.Malformed | IOException e) {
                        // Cancellation, a busy server thread: those end the call, with the backup closed.
                        in = null;
                    }
                    if (in == null) {
                        fail(key, "its source could not be built again");
                        continue;
                    }
                    batch.add(in);
                }
                if (batch.isEmpty()) {
                    continue;
                }
                List<Step> steps = context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(o.dimension);
                    List<Step> results = new ArrayList<>();
                    for (RegionChunks.Incoming in : batch) {
                        results.add(writeOne(world, in, false));
                    }
                    return results;
                });
                lastTick = ServerTickRecorder.tickCount();
                for (Step step : steps) {
                    done += settle(step, queue, waiting, nearBy, toLoad);
                }
                context.reportProgress(done, total, "Wrote " + done + " of " + total + " chunks");
            }
            Set<Long> left = new java.util.LinkedHashSet<>(waiting.keySet());
            left.addAll(queue);
            left.addAll(toLoad);
            for (long key : left) {
                tally.pending++;
                ImportTally.list(tally.pendingChunks, ChunkKeys.x(key), ChunkKeys.z(key), "near",
                    nearBy.containsKey(key) ? nearBy.get(key) : Collections.<String>emptyList());
            }
        }

        /** Books one try. Returns 1 when the chunk is finished with, written or failed. */
        private int settle(Step step, Deque<Long> queue, Map<Long, Long> waiting, Map<Long, List<String>> nearBy,
                           List<Long> toLoad) {
            long key = step.key;
            switch (step.status) {
                case DONE_IN_PLACE:
                case DONE_DETACHED:
                case CREATED:
                    written.put(key, step.status != Status.DONE_IN_PLACE);
                    if (step.status == Status.CREATED) {
                        tally.created++;
                    }
                    else {
                        tally.replaced++;
                    }
                    tally.tileEntitiesRemoved += step.removed;
                    tally.tileEntitiesAdded += step.added;
                    return 1;
                case WAIT:
                    waiting.put(key, System.currentTimeMillis() + 1000L);
                    nearBy.put(key, step.near == null ? Collections.<String>emptyList() : step.near);
                    return 0;
                case RETRY:
                    waiting.put(key, System.currentTimeMillis() + 50L);
                    return 0;
                case LOAD:
                    toLoad.add(key);
                    return 0;
                default:
                    fail(key, step.reason);
                    return 1;
            }
        }

        private void fail(long key, @Nullable String reason) {
            tally.failed++;
            ImportTally.list(tally.failedChunks, ChunkKeys.x(key), ChunkKeys.z(key), "reason",
                reason == null ? "unknown" : reason);
        }

        /** Loads chunks through the governor and writes each in place. */
        private List<Step> writeLoaded(final List<Long> keys) throws Exception {
            final List<Step> steps = new ArrayList<>();
            ToolResult held = ServerChunkTools.withChunks(context, o.dimension, new HashSet<>(keys), true, outcome -> {
                for (long key : keys) {
                    context.getCancellation().throwIfCancelled();
                    RegionChunks.Incoming in = source.build(key);
                    if (in == null) {
                        steps.add(new Step(key, Status.FAILED, null, "its source could not be built again"));
                        continue;
                    }
                    steps.add(context.onGameThread(() -> writeOne(ServerWorldTools.requireWorld(o.dimension), in, true)));
                }
                return null;
            });
            if (held != null && held.isError()) {
                // The governor said no (its budget, the server's load): try these again in a moment.
                for (long key : keys) {
                    steps.add(new Step(key, Status.RETRY, null, null));
                }
            }
            return steps;
        }

        /** Writes one chunk, or says why not yet. Server thread; never throws. */
        private Step writeOne(WorldServer world, RegionChunks.Incoming in, boolean loadedForThis) {
            long key = ChunkKeys.of(in.x, in.z);
            try {
                ChunkProviderServer provider = world.getChunkProvider();
                Chunk chunk = provider.getLoadedChunk(in.x, in.z);
                Plan plan = plans.get(key);
                if (chunk != null) {
                    List<String> watching = RegionChunks.watchers(world, in.x, in.z);
                    if (!watching.isEmpty() && !o.replaceUnderPlayers) {
                        return new Step(key, Status.WAIT, watching, null);
                    }
                    if (backup != null) {
                        NBTTagCompound old = RegionChunks.serialize(world, chunk);
                        if (old == null) {
                            return new Step(key, Status.FAILED, null, "it could not be read for its backup");
                        }
                        backUp(in.x, in.z, old, plan, false);
                    }
                    RegionChunks.Installed done = RegionChunks.installInPlace(world, chunk, in);
                    RegionChunks.resend(world, chunk);
                    Step step = new Step(key, Status.DONE_IN_PLACE, null, null);
                    step.removed = done.tileEntitiesRemoved;
                    step.added = done.tileEntitiesAdded;
                    return step;
                }
                if (loadedForThis) {
                    return new Step(key, Status.RETRY, null, null);
                }
                boolean generated = provider.isChunkGeneratedAt(in.x, in.z);
                List<String> near = RegionChunks.near(world, in.x, in.z, s.viewDistance + 2);
                if (!generated && !near.isEmpty()) {
                    // A player walking up would generate it under this write.
                    return new Step(key, Status.WAIT, near, null);
                }
                Boolean saving = RegionChunks.beingSaved(provider, in.x, in.z);
                if (saving == null) {
                    return generated ? new Step(key, Status.LOAD, null, null)
                        : new Step(key, Status.FAILED, null, "the chunk saver cannot be seen, so a chunk that is not "
                            + "there cannot be written beside the world");
                }
                if (saving) {
                    return new Step(key, Status.RETRY, null, null);
                }
                NBTTagCompound old = generated ? RegionChunks.savedRoot(provider, in.x, in.z) : null;
                if (generated && old == null) {
                    return new Step(key, Status.RETRY, null, null);
                }
                int entities = old == null ? 0 : old.getCompoundTag("Level").getTagList("Entities", 10).tagCount();
                if (generated && (entities > 0 || !near.isEmpty() || !s.detachedForSaved)) {
                    return new Step(key, Status.LOAD, null, null);
                }
                if (backup != null) {
                    if (old != null) {
                        backUp(in.x, in.z, old, plan, false);
                    }
                    else {
                        backUp(in.x, in.z, null, plan, true);
                    }
                }
                int[] keepBiomes = in.biomes == null && old != null
                    ? ServerBiomeTools.nbtBiomes(old.getCompoundTag("Level")) : null;
                long inhabited = old != null ? old.getCompoundTag("Level").getLong("InhabitedTime") : in.inhabitedTime;
                RegionChunks.Installed done = new RegionChunks.Installed();
                Chunk fresh = RegionChunks.detached(world, in, keepBiomes, inhabited, done);
                ((AnvilChunkLoader) provider.chunkLoader).saveChunk(world, fresh);
                Step step = new Step(key, generated ? Status.DONE_DETACHED : Status.CREATED, null, null);
                step.added = done.tileEntitiesAdded;
                return step;
            }
            catch (MinecraftException | IOException | ReflectiveOperationException | RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP could not write chunk " + in.x + "," + in.z, e);
                return new Step(key, Status.FAILED, null, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        /** Puts a chunk's old NBT into the backup, or notes that it was created. Server thread. */
        private void backUp(int x, int z, @Nullable NBTTagCompound old, @Nullable Plan plan, boolean created)
            throws IOException {
            RegionFiles.Writer writer = backup;
            RegionManifest into = manifest;
            if (writer == null || into == null) {
                return;
            }
            String key = RegionManifest.key(x, z);
            if (created) {
                if (!into.chunks.containsKey(key)) {
                    createdHere++;
                    into.created.add(key);
                    into.chunks.put(key, new RegionManifest.Entry(null, 0L, 0L));
                }
                return;
            }
            if (writer.write(x, z, old, true)) {
                RegionChunks.Summary live = plan == null ? null : plan.live;
                into.chunks.put(key, new RegionManifest.Entry(live == null || live.digest == null ? null
                    : live.digest.full, live == null ? 0L : live.inhabitedTime, live == null ? 0L : live.lastUpdate));
            }
        }

        /** Closes the backup and writes its manifest: also after a cancel, so what was backed up can be restored. */
        void finishBackup(@Nullable int[] region) {
            RegionFiles.Writer writer = backup;
            if (writer == null || manifest == null || backupFolder == null) {
                return;
            }
            try {
                writer.close();
            }
            catch (IOException e) {
                Mcmcp.LOGGER.warn("MCMCP could not close the region backup " + backupId, e);
            }
            try {
                JsonArray regions = Json.getArray(manifest.meta, "regions");
                if (regions == null) {
                    regions = new JsonArray();
                }
                if (region != null) {
                    boolean listed = false;
                    for (JsonElement element : regions) {
                        if (element.isJsonArray() && element.getAsJsonArray().size() == 2
                            && element.getAsJsonArray().get(0).getAsInt() == region[0]
                            && element.getAsJsonArray().get(1).getAsInt() == region[1]) {
                            listed = true;
                        }
                    }
                    if (!listed) {
                        regions.add(ImportTally.chunk(region[0], region[1]));
                    }
                }
                manifest.meta.add("regions", regions);
                RegionFiles.writeJson(new File(backupFolder, RegionFiles.MANIFEST), manifest.toJson());
            }
            catch (IOException | RuntimeException e) {
                Mcmcp.LOGGER.error("MCMCP could not write the manifest of region backup " + backupId, e);
            }
        }

        @Nullable
        JsonObject backupJson() {
            if (backupId == null || backupFolder == null || manifest == null) {
                if (o.backup && o.backupId != null) {
                    // Nothing written in this call, but it was given a shared backup: name it, with no counts.
                    JsonObject json = new JsonObject();
                    json.addProperty("id", o.backupId);
                    json.addProperty("chunks", 0);
                    json.addProperty("bytes", 0);
                    return json;
                }
                return null;
            }
            JsonObject json = new JsonObject();
            json.addProperty("id", backupId);
            // This call's own counts, also when it adds to a shared backup: a caller sums them across calls.
            json.addProperty("chunks", backup == null ? 0 : backup.chunks());
            json.addProperty("bytes", Math.max(0L, RegionFiles.sizeOf(backupFolder) - bytesBefore));
            if (createdHere > 0) {
                json.addProperty("created", createdHere);
            }
            return json;
        }

        /** Reads each written chunk back and compares its digest with the source's. */
        void verify() throws Exception {
            List<Long> keys = new ArrayList<>(written.keySet());
            for (int from = 0; from < keys.size(); from += SCAN_SLICE) {
                context.getCancellation().throwIfCancelled();
                final List<Long> slice = keys.subList(from, Math.min(keys.size(), from + SCAN_SLICE));
                Map<Long, NBTTagCompound> live = readBack(slice);
                for (long key : slice) {
                    NBTTagCompound root = live.get(key);
                    Plan plan = plans.get(key);
                    tally.verifyChecked++;
                    RegionChunks.Summary read = root == null ? null : RegionChunks.summarize(root);
                    boolean same = plan != null && plan.source != null && read != null && read.digest != null
                        && plan.source.of(plan.withBiomes).equals(read.digest.of(plan.withBiomes));
                    if (!same) {
                        tally.verifyMismatched++;
                        ImportTally.list(tally.mismatchedChunks, ChunkKeys.x(key), ChunkKeys.z(key), "reason",
                            root == null ? "nothing was saved there" : "its blocks, biomes or tile entities differ");
                    }
                }
            }
        }

        /**
         * What the world now holds at each chunk: a loaded one serialized, an unloaded one's queued copy,
         * else its region file's, read once the save thread is not in the middle of writing it (in that
         * window the file still has the old chunk).
         */
        private Map<Long, NBTTagCompound> readBack(final List<Long> slice) throws Exception {
            final Map<Long, NBTTagCompound> roots = new HashMap<>();
            List<Long> left = new ArrayList<>(slice);
            for (int tries = 0; tries < 200 && !left.isEmpty(); tries++) {
                final List<Long> asking = new ArrayList<>(left);
                final List<Long> disk = new ArrayList<>();
                final List<Long> again = new ArrayList<>();
                final File[] location = {null};
                context.onGameThreadFollowUp(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(o.dimension);
                    ChunkProviderServer provider = world.getChunkProvider();
                    location[0] = RegionChunks.saveLocation(provider);
                    for (long key : asking) {
                        int x = ChunkKeys.x(key);
                        int z = ChunkKeys.z(key);
                        try {
                            Chunk chunk = provider.getLoadedChunk(x, z);
                            if (chunk != null) {
                                NBTTagCompound root = RegionChunks.serialize(world, chunk);
                                if (root != null) {
                                    roots.put(key, root);
                                }
                                continue;
                            }
                            NBTTagCompound queued = RegionChunks.pendingCopy(provider, x, z);
                            if (queued != null) {
                                roots.put(key, queued);
                                continue;
                            }
                            Boolean saving = RegionChunks.beingSaved(provider, x, z);
                            (Boolean.TRUE.equals(saving) ? again : disk).add(key);
                        }
                        catch (ReflectiveOperationException | RuntimeException e) {
                            Mcmcp.LOGGER.debug("MCMCP could not read chunk " + x + "," + z + " back", e);
                        }
                    }
                    return null;
                });
                for (long key : disk) {
                    if (location[0] != null) {
                        try {
                            NBTTagCompound root = RegionChunks.diskRoot(location[0], ChunkKeys.x(key), ChunkKeys.z(key));
                            if (root != null) {
                                roots.put(key, root);
                            }
                        }
                        catch (IOException e) {
                            Mcmcp.LOGGER.debug("MCMCP could not read chunk " + ChunkKeys.describe(key) + " back", e);
                        }
                    }
                }
                left = again;
                if (!left.isEmpty()) {
                    Thread.sleep(25L);
                }
            }
            return roots;
        }
    }

    // ------------------------------------------------------------------
    // Backups, for server_undo
    // ------------------------------------------------------------------

    /** The region backups of the world, newest first, as server_undo op list shows them. */
    static List<JsonObject> listBackups(File worldDirectory) {
        List<JsonObject> found = new ArrayList<>();
        File[] folders = RegionFiles.backupRoot(worldDirectory).listFiles();
        if (folders == null) {
            return found;
        }
        for (File folder : folders) {
            if (!folder.isDirectory() || !RegionFiles.isBackupId(folder.getName())) {
                continue;
            }
            try {
                RegionManifest manifest = RegionFiles.readManifest(folder);
                if (manifest == null) {
                    continue;
                }
                JsonObject point = new JsonObject();
                point.addProperty("id", folder.getName());
                point.addProperty("kind", "regions");
                for (String field : new String[] {"tool", "by", UndoPointsFields.OWNER, UndoPointsFields.OWNER_NAME}) {
                    if (manifest.meta.has(field)) {
                        point.add(field, manifest.meta.get(field));
                    }
                }
                point.addProperty("at", Json.getLong(manifest.meta, "at", RegionFiles.backupTime(folder.getName())));
                point.addProperty("dimension", manifest.dimension);
                point.addProperty("chunks", manifest.chunks.size() - manifest.created.size());
                if (!manifest.created.isEmpty()) {
                    point.addProperty("created", manifest.created.size());
                }
                int[] bounds = manifest.blockBounds();
                if (bounds != null) {
                    JsonObject from = new JsonObject();
                    from.addProperty("x", bounds[0]);
                    from.addProperty("z", bounds[1]);
                    JsonObject to = new JsonObject();
                    to.addProperty("x", bounds[2]);
                    to.addProperty("z", bounds[3]);
                    point.add("from", from);
                    point.add("to", to);
                }
                point.addProperty("bytes", RegionFiles.sizeOf(folder));
                if (manifest.meta.has("restoredBy")) {
                    point.add("restoredBy", manifest.meta.get("restoredBy"));
                }
                found.add(point);
            }
            catch (IOException | RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not read region backup " + folder, e);
            }
        }
        found.sort((a, b) -> Long.compare(Json.getLong(b, "at", 0L), Json.getLong(a, "at", 0L)));
        return found;
    }

    /** The field names undo points are listed under, shared so a region backup filters the same way. */
    static final class UndoPointsFields {
        static final String OWNER = UndoPoints.OWNER;
        static final String OWNER_NAME = UndoPoints.OWNER_NAME;

        private UndoPointsFields() {
        }
    }

    /**
     * Restores a region backup: an import from it, region by region, with its own backup made first so
     * a restore can be undone in turn. Chunks the import created are left: a chunk cannot be un-made.
     */
    static ToolResult restoreBackup(ToolContext context, String id) throws Exception {
        Principal principal = context.getPrincipal();
        if (principal.isCompanion()) {
            JsonObject asImport = new JsonObject();
            String refused = com.micatechnologies.minecraft.mcmcp.companion.CompanionPolicy.admit(principal,
                "server_import_regions", asImport);
            if (refused != null) {
                return ToolResult.error("Restoring a region backup is a whole-chunk import: " + refused);
            }
        }
        String refused = accessRefusal(context, true);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        Setup s = setup(context, 0);
        if (s.refusal != null) {
            return ToolResult.error(s.refusal);
        }
        File folder = new File(RegionFiles.backupRoot(s.worldDirectory), id);
        RegionManifest manifest = RegionFiles.readManifest(folder);
        if (manifest == null) {
            return ToolResult.error("There is no region backup '" + id + "' in this world.");
        }
        JsonObject args = new JsonObject();
        args.addProperty("mode", "apply");
        args.addProperty("keep", "off");
        args.addProperty("dimension", manifest.dimension);
        if (context.has("nearPlayers")) {
            args.add("nearPlayers", context.getArguments().get("nearPlayers"));
        }
        if (context.has("waitSeconds")) {
            args.add("waitSeconds", context.getArguments().get("waitSeconds"));
        }
        Options o = options(args, "server_undo");
        if (manifest.dimension != 0) {
            s = setup(context, manifest.dimension);
            if (s.refusal != null) {
                return ToolResult.error(s.refusal);
            }
        }
        IdTable table = registryOf(folder, null);
        // A backup a job of many regions made can be too much for one call: a call restores regions until
        // its time is up, records which are done in the backup's manifest, and the next call with the same
        // id goes on from there. Every call adds to one restore backup, so the whole restore undoes as one.
        Set<String> done = new java.util.TreeSet<>(Json.getStringList(manifest.meta, "restoredRegions"));
        String restoreBackup = Json.getString(manifest.meta, "restoreBackupId", null);
        if (restoreBackup != null && RegionFiles.isBackupId(restoreBackup)) {
            o.backupId = restoreBackup;
        }
        long budgetEnds = System.currentTimeMillis() + RESTORE_CALL_MILLIS;
        Map<String, File> files = RegionFiles.regionFiles(folder);
        JsonArray problems = new JsonArray();
        String firstError = null;
        long replaced = 0L;
        long pending = 0L;
        long failed = 0L;
        int restoredNow = 0;
        boolean outOfTime = false;
        for (Map.Entry<String, File> entry : files.entrySet()) {
            int[] region = AnvilRegionFile.coordinates(entry.getKey());
            if (region == null) {
                continue;
            }
            String regionKey = region[0] + "," + region[1];
            if (done.contains(regionKey)) {
                continue;
            }
            if (restoredNow > 0 && System.currentTimeMillis() >= budgetEnds) {
                outOfTime = true;
                break;
            }
            Outcome outcome = run(context, o, s, new FileSource(entry.getValue(), region, table, s, o), region, null);
            restoredNow++;
            JsonObject made = Json.getObject(outcome.json, "backup");
            if (made != null && restoreBackup == null) {
                restoreBackup = Json.getString(made, "id", null);
                o.backupId = restoreBackup;
            }
            JsonObject chunks = Json.getObjectOrEmpty(outcome.json, "chunks");
            long regionPending = Json.getLong(chunks, "pending", 0L);
            replaced += Json.getLong(chunks, "replaced", 0L);
            pending += regionPending;
            failed += Json.getLong(chunks, "failed", 0L);
            if (outcome.error == null && regionPending == 0L) {
                done.add(regionKey);
            }
            else if (problems.size() < 16) {
                problems.add(outcome.json);
            }
            if (outcome.error != null && firstError == null) {
                firstError = outcome.error;
            }
            // Progress is kept after every region, so a call cut short loses nothing.
            try {
                manifest.meta.add("restoredRegions", Json.arrayOfStrings(done));
                if (restoreBackup != null) {
                    manifest.meta.addProperty("restoreBackupId", restoreBackup);
                }
                RegionFiles.writeJson(new File(folder, RegionFiles.MANIFEST), manifest.toJson());
            }
            catch (IOException e) {
                Mcmcp.LOGGER.warn("MCMCP could not record restore progress in region backup " + id, e);
            }
        }
        int total = 0;
        for (String name : files.keySet()) {
            if (AnvilRegionFile.coordinates(name) != null) {
                total++;
            }
        }
        boolean complete = done.size() >= total;
        JsonObject json = new JsonObject();
        json.addProperty("restored", id);
        json.addProperty("kind", "regions");
        json.addProperty("complete", complete);
        JsonObject regions = new JsonObject();
        regions.addProperty("total", total);
        regions.addProperty("done", done.size());
        regions.addProperty("thisCall", restoredNow);
        json.add("regions", regions);
        JsonObject chunks = new JsonObject();
        chunks.addProperty("replaced", replaced);
        chunks.addProperty("pending", pending);
        chunks.addProperty("failed", failed);
        json.add("chunks", chunks);
        if (problems.size() > 0) {
            json.add("unfinishedRegions", problems);
        }
        if (restoreBackup != null) {
            json.addProperty("undoPoint", restoreBackup);
        }
        if (!complete) {
            json.addProperty("next", (total - done.size()) + " region(s) of this backup are not restored yet"
                + (outOfTime ? " (this call's time ran out)" : "") + ". Call server_undo op 'restore' with id '" + id
                + "' again to go on: regions already restored are skipped, and the restore keeps adding to backup "
                + (restoreBackup == null ? "its own backup" : "'" + restoreBackup + "'") + ".");
        }
        if (!manifest.created.isEmpty()) {
            json.addProperty("createdLeft", manifest.created.size());
            json.addProperty("createdNote", manifest.created.size() + " chunk(s) the import created where there were "
                + "none are left as they are: a restore cannot un-make a chunk.");
        }
        if (complete) {
            try {
                manifest.meta.addProperty("restoredBy", restoreBackup == null ? "restored" : restoreBackup);
                RegionFiles.writeJson(new File(folder, RegionFiles.MANIFEST), manifest.toJson());
            }
            catch (IOException e) {
                Mcmcp.LOGGER.warn("MCMCP could not mark region backup " + id + " restored", e);
            }
        }
        return firstError == null ? ToolResult.structured(json) : ToolResult.error(firstError).withStructured(json);
    }

    /** How long one server_undo call restores regions of a backup before it hands back and says to go on. */
    static final long RESTORE_CALL_MILLIS = 240_000L;

    /**
     * For a job of kind import_regions with no 'regions': lists the source's region files into
     * {@code args.regions}. Returns why it cannot, or null.
     */
    @Nullable
    static String listSourceRegions(ToolContext context, JsonObject args) {
        JsonObject source = Json.getObject(args, "source");
        File folder;
        if (source != null && source.has("inbox")) {
            String group = Json.getString(source, "inbox", null);
            String bad = UploadPieces.nameRefusal("inbox", group);
            if (bad != null) {
                return bad;
            }
            folder = new File(new File(RegionFiles.inboxRoot(), InboxTools.ownerOf(context)), group);
        }
        else if (source != null && source.has("dir") && !context.getPrincipal().isCompanion()) {
            folder = new File(Json.getString(source, "dir", ""));
        }
        else {
            return "An import_regions job needs 'regions' [[rx, rz], ...], or a source of {inbox} or {dir} to take "
                + "every region file from. A backup is restored with server_undo op 'restore'.";
        }
        JsonArray regions = new JsonArray();
        for (String name : RegionFiles.regionFiles(folder).keySet()) {
            int[] region = AnvilRegionFile.coordinates(name);
            if (region != null) {
                regions.add(ImportTally.chunk(region[0], region[1]));
            }
        }
        if (regions.size() == 0) {
            return "The source holds no region files (r.X.Z.mca), in it or in its region folder.";
        }
        args.add("regions", regions);
        return null;
    }

    /** Whether an id names a region backup in this world. */
    public static boolean isRegionBackup(File worldDirectory, @Nullable String id) {
        return RegionFiles.isBackupId(id) && new File(new File(RegionFiles.backupRoot(worldDirectory), id),
            RegionFiles.MANIFEST).isFile();
    }
}
