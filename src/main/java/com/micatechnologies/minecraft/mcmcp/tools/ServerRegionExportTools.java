package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.anvil.ChunkSelection;
import com.micatechnologies.minecraft.mcmcp.anvil.RegionManifest;
import com.micatechnologies.minecraft.mcmcp.anvil.UploadPieces;
import com.micatechnologies.minecraft.mcmcp.chunkload.ChunkKeys;
import com.micatechnologies.minecraft.mcmcp.game.Estop;
import com.micatechnologies.minecraft.mcmcp.jobs.Job;
import com.micatechnologies.minecraft.mcmcp.jobs.JobManager;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;

/**
 * {@code server_export_regions}: chunks of the running world written out as Anvil region files, with
 * the server's block and biome registry, and a manifest of each chunk's digest, InhabitedTime and
 * LastUpdate (#260). The digests are what lets a later import tell which chunks have been built on
 * since ({@code expect}).
 *
 * <p>Read-only towards the world, like {@code game_dump_registries}: it writes only its own output
 * folder, {@code <game>/mcmcp/export/<name>/}. It never loads a chunk: a loaded chunk is serialized by
 * the game's own writer, and one that is not loaded is copied as it was last saved, which is current.
 *
 * <p>{@code server_list_exports} and {@code server_remove_export} (#264) let a caller see and delete its
 * own; {@link RegionExports} decides whose each is. They are tools of their own, not ops of
 * {@code game_storage}, so that {@code game_storage}, whose {@code expire} takes everyone's files, stays
 * wholly outside the companion's allowlist, which goes by tool name.
 */
public final class ServerRegionExportTools {

    /** Loaded chunks serialized in one server-thread task. */
    private static final int SLICE = 8;

    private ServerRegionExportTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("server_export_regions")
            .title("Export region files")
            .description("Write chunks of the world out as Anvil region files (r.X.Z.mca), with registry.json "
                + "(this server's block and biome ids by name) and manifest.json (each chunk's digest, "
                + "inhabitedTime and lastUpdate), into <game>/mcmcp/export/<name>/. Up to "
                + ChunkSelection.MAX_EXPORT_CHUNKS + " chunks a call (server_job_submit kind 'export_regions' "
                + "for more). Loads nothing: chunks never generated are counted as notGenerated. Each file is "
                + "returned with its path, bytes and SHA-256 for game_fetch_file. Give the folder's manifest to "
                + "server_import_regions as expect: {manifest}, and chunks built on since the export are found "
                + "and left alone.")
            .schema(JsonSchema.object()
                .integer("dimension", "Dimension id. Default 0.")
                .property("chunks", ServerRegionImportTools.chunkBoxSchema())
                .property("regions", ServerRegionImportTools.regionsSchema("Whole region files, [[rx, rz], ...], "
                    + "instead of chunks."))
                .string("name", "The export folder's name: letters, digits, '.', '_' or '-'. Default "
                    + "export-<time>. Exporting again into your own export adds to it.")
                .bool("load", "Accepted and ignored: an export never loads, since a chunk not loaded is saved "
                    + "as it is.")
                .build())
            .serverOnly()
            .readOnly()
            .handler(ServerRegionExportTools::export)
            .build());

        McpRegistry.registerTool(McpTool.named("server_list_exports")
            .title("List region exports")
            .description("Your server_export_regions folders still on the server, newest first, with their size. "
                + "Read-only.")
            .schema(JsonSchema.object()
                .string("prefix", "Only names that start with this.")
                .build())
            .serverOnly()
            .readOnly()
            .offGameThread()
            .handler(ServerRegionExportTools::list)
            .build());

        McpRegistry.registerTool(McpTool.named("server_remove_export")
            .title("Remove a region export")
            .description("Delete one of your server_export_regions folders, by name. Cannot be undone.")
            .schema(JsonSchema.object()
                .string("name", "The export's name.")
                .required("name")
                .build())
            .serverOnly()
            .destructive()
            .offGameThread()
            .handler(ServerRegionExportTools::remove)
            .build());
    }

    /** Whose exports a call makes, sees and removes: from the connection it came in on, never an argument. */
    private static String ownerOf(ToolContext context) {
        Principal principal = context.getPrincipal();
        return RegionExports.caller(principal.isCompanion(), principal.getPlayerId());
    }

    /** The job a call runs in, or null. */
    @javax.annotation.Nullable
    private static String jobOf(ToolContext context) {
        String key = context.callerKey();
        return key.startsWith("job:") ? key.substring("job:".length()) : null;
    }

    private static ToolResult list(ToolContext context) {
        String refused = ServerRegionImportTools.accessRefusal(context, false);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        return ToolResult.structured(RegionExports.list(RegionFiles.exportRoot(), ownerOf(context),
            context.getString("prefix", ""), System.currentTimeMillis()));
    }

    private static ToolResult remove(ToolContext context) {
        String refused = ServerRegionImportTools.accessRefusal(context, false);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        // The dispatcher refuses a direct call; a step of a test script reaches here past it, and this
        // tool has no game-thread hop, where such a step is otherwise stopped.
        if (Estop.active()) {
            return ToolResult.error(Estop.refusal()).withStructured(Estop.marker());
        }
        context.getCancellation().throwIfCancelled();
        final String own = jobOf(context);
        RegionExports.Removal removal = RegionExports.remove(RegionFiles.exportRoot(),
            context.getString("name", null), ownerOf(context), id -> {
                // Between two parts of a job no call is writing, but the folder is still the job's.
                Job job = id.equals(own) ? null : JobManager.get(id);
                return job != null && !job.state().settled();
            });
        if (removal.refusal != null) {
            ToolResult error = ToolResult.error(removal.refusal);
            return removal.notFound ? error.withStructured(Json.obj("notFound", new JsonPrimitive(true))) : error;
        }
        JsonObject json = new JsonObject();
        json.addProperty("removed", context.getString("name", null));
        json.addProperty("files", removal.files);
        json.addProperty("bytes", removal.bytes);
        return ToolResult.structured(json);
    }

    private static ToolResult export(final ToolContext context) throws Exception {
        long started = System.nanoTime();
        String refused = ServerRegionImportTools.accessRefusal(context, false);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        final int dimension = context.getInt("dimension", 0);
        List<Long> keys;
        try {
            keys = chunksOf(context.getArguments());
        }
        catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException e) {
            return ToolResult.error(e.getMessage() == null ? "'chunks' or 'regions' could not be read." : e.getMessage());
        }
        if (keys == null) {
            return ToolResult.error("Name the chunks: 'chunks' {x, z, toX, toZ} in chunk coordinates, or 'regions' "
                + "[[rx, rz], ...].");
        }
        String name = context.getString("name", "export-" + System.currentTimeMillis());
        String bad = UploadPieces.nameRefusal("name", name);
        if (bad != null) {
            return ToolResult.error(bad);
        }
        ServerRegionImportTools.Setup s = ServerRegionImportTools.setup(context, dimension);
        if (s.refusal != null) {
            return ToolResult.error(s.refusal);
        }

        // Held for the whole call, so the folder cannot be removed while it is written.
        try (RegionExports.Claim claim = RegionExports.open(RegionFiles.exportRoot(), name, ownerOf(context),
            jobOf(context))) {
            if (claim.refusal != null) {
                return ToolResult.error(claim.refusal);
            }
            return exportInto(context, claim.folder, name, dimension, keys, started);
        }
    }

    private static ToolResult exportInto(final ToolContext context, File folder, String name, final int dimension,
                                         List<Long> keys, long started) throws Exception {
        RegionManifest manifest;
        try {
            RegionManifest existing = RegionFiles.readManifest(folder);
            manifest = existing != null ? existing : new RegionManifest();
        }
        catch (IOException | IllegalArgumentException e) {
            return ToolResult.error("The export folder '" + name + "' holds a manifest.json that cannot be read: "
                + e.getMessage() + ". Use another name.");
        }
        if (manifest.chunks.size() > 0 && manifest.dimension != dimension) {
            return ToolResult.error("The export '" + name + "' is of dimension " + manifest.dimension
                + "; use another name for dimension " + dimension + ".");
        }
        manifest.dimension = dimension;

        int exported = 0;
        int notGenerated = 0;
        int unreadable = 0;
        try (RegionFiles.Writer writer = new RegionFiles.Writer(folder)) {
            int at = 0;
            while (at < keys.size()) {
                context.getCancellation().throwIfCancelled();
                final int from = at;
                final Map<Long, NBTTagCompound> inMemory = new HashMap<>();
                final java.util.Set<Long> onDisk = new java.util.HashSet<>();
                final int[] next = {from};
                final File[] location = {null};
                final List<Long> all = keys;
                context.onGameThread(() -> {
                    WorldServer world = ServerWorldTools.requireWorld(dimension);
                    ChunkProviderServer provider = world.getChunkProvider();
                    location[0] = RegionChunks.saveLocation(provider);
                    int serialized = 0;
                    int i = from;
                    for (; i < all.size() && i - from < 1024; i++) {
                        long key = all.get(i);
                        int x = ChunkKeys.x(key);
                        int z = ChunkKeys.z(key);
                        Chunk chunk = provider.getLoadedChunk(x, z);
                        if (chunk != null) {
                            if (serialized >= SLICE) {
                                break;
                            }
                            serialized++;
                            try {
                                NBTTagCompound root = RegionChunks.serialize(world, chunk);
                                if (root != null) {
                                    inMemory.put(key, root);
                                }
                            }
                            catch (ReflectiveOperationException | RuntimeException e) {
                                Mcmcp.LOGGER.debug("MCMCP could not serialize chunk " + x + "," + z + " to export", e);
                            }
                            continue;
                        }
                        NBTTagCompound queued = RegionChunks.pendingCopy(provider, x, z);
                        if (queued != null) {
                            inMemory.put(key, queued);
                        }
                        else {
                            onDisk.add(key);
                        }
                    }
                    next[0] = Math.max(i, from + 1);
                    return null;
                });
                for (int i = from; i < next[0]; i++) {
                    long key = keys.get(i);
                    int x = ChunkKeys.x(key);
                    int z = ChunkKeys.z(key);
                    NBTTagCompound root = inMemory.get(key);
                    if (root == null && onDisk.contains(key) && location[0] != null) {
                        try {
                            root = RegionChunks.diskRoot(location[0], x, z);
                            if (root == null) {
                                notGenerated++;
                                continue;
                            }
                        }
                        catch (IOException e) {
                            unreadable++;
                            continue;
                        }
                    }
                    if (root == null) {
                        unreadable++;
                        continue;
                    }
                    RegionChunks.Summary summary = RegionChunks.summarize(root);
                    writer.write(x, z, root, false);
                    manifest.chunks.put(RegionManifest.key(x, z), new RegionManifest.Entry(
                        summary.digest == null ? null : summary.digest.full, summary.inhabitedTime, summary.lastUpdate));
                    exported++;
                }
                at = next[0];
                context.reportProgress(at, keys.size(), "Exported " + exported + " chunks");
            }
        }
        JsonObject registry = context.onGameThread(RegionFiles::serverRegistry);
        RegionFiles.writeJson(new File(folder, RegionFiles.REGISTRY), registry);
        RegionFiles.writeJson(new File(folder, RegionFiles.MANIFEST), manifest.toJson());

        JsonArray files = new JsonArray();
        long bytes = 0L;
        List<File> outputs = new ArrayList<>(RegionFiles.regionFiles(folder).values());
        outputs.add(new File(folder, RegionFiles.REGISTRY));
        outputs.add(new File(folder, RegionFiles.MANIFEST));
        for (File file : outputs) {
            JsonObject entry = new JsonObject();
            entry.addProperty("path", file.getCanonicalPath());
            FileResults.describe(context, entry, file, null);
            bytes += file.length();
            files.add(entry);
        }
        JsonObject json = new JsonObject();
        json.addProperty("name", name);
        json.addProperty("folder", folder.getCanonicalPath());
        json.addProperty("dimension", dimension);
        JsonObject chunks = new JsonObject();
        chunks.addProperty("exported", exported);
        chunks.addProperty("notGenerated", notGenerated);
        if (unreadable > 0) {
            chunks.addProperty("unreadable", unreadable);
        }
        chunks.addProperty("inManifest", manifest.chunks.size());
        json.add("chunks", chunks);
        json.add("files", files);
        json.addProperty("bytes", bytes);
        json.addProperty("ms", (System.nanoTime() - started) / 1_000_000L);
        return ToolResult.structured(json);
    }

    /** The chunks a call names, in rows; null when it names none. */
    @javax.annotation.Nullable
    static List<Long> chunksOf(JsonObject args) {
        List<Long> keys = new ArrayList<>();
        JsonObject box = Json.getObject(args, "chunks");
        JsonArray regions = Json.getArray(args, "regions");
        if (box != null && regions != null) {
            throw new IllegalArgumentException("Give 'chunks' or 'regions', not both.");
        }
        if (box != null) {
            if (!box.has("x") || !box.has("z")) {
                throw new IllegalArgumentException("'chunks' is {x, z, toX, toZ} in chunk coordinates.");
            }
            int x = Json.getInt(box, "x", 0);
            int z = Json.getInt(box, "z", 0);
            int toX = Json.getInt(box, "toX", x);
            int toZ = Json.getInt(box, "toZ", z);
            for (int value : new int[] {x, z, toX, toZ}) {
                if (Math.abs(value) > ServerRegionImportTools.MAX_CHUNK_COORD) {
                    throw new IllegalArgumentException("'chunks' is in CHUNK coordinates (block >> 4); " + value
                        + " is past the world's edge.");
                }
            }
            long count = ChunkSelection.count(x, z, toX, toZ);
            if (count > ChunkSelection.MAX_EXPORT_CHUNKS) {
                throw new IllegalArgumentException("That box is " + count + " chunks; one call exports at most "
                    + ChunkSelection.MAX_EXPORT_CHUNKS + ". Submit it as server_job_submit kind 'export_regions'.");
            }
            for (int cz = Math.min(z, toZ); cz <= Math.max(z, toZ); cz++) {
                for (int cx = Math.min(x, toX); cx <= Math.max(x, toX); cx++) {
                    keys.add(ChunkKeys.of(cx, cz));
                }
            }
            return keys;
        }
        if (regions != null) {
            int perRegion = 32 * 32;
            if ((long) regions.size() * perRegion > ChunkSelection.MAX_EXPORT_CHUNKS) {
                throw new IllegalArgumentException(regions.size() + " regions are " + regions.size() * (long) perRegion
                    + " chunks; one call exports at most " + ChunkSelection.MAX_EXPORT_CHUNKS + " ("
                    + ChunkSelection.MAX_EXPORT_CHUNKS / perRegion + " regions). Submit it as server_job_submit kind "
                    + "'export_regions'.");
            }
            java.util.Set<Long> seen = new java.util.HashSet<>();
            for (int r = 0; r < regions.size(); r++) {
                JsonArray region = regions.get(r).getAsJsonArray();
                if (region.size() != 2) {
                    throw new IllegalArgumentException("Each of 'regions' is [rx, rz].");
                }
                int rx = region.get(0).getAsInt();
                int rz = region.get(1).getAsInt();
                if (Math.abs(rx) > ServerRegionImportTools.MAX_CHUNK_COORD / 32
                    || Math.abs(rz) > ServerRegionImportTools.MAX_CHUNK_COORD / 32) {
                    throw new IllegalArgumentException("Region [" + rx + ", " + rz + "] is past the world's edge.");
                }
                for (int lz = 0; lz < 32; lz++) {
                    for (int lx = 0; lx < 32; lx++) {
                        long key = ChunkKeys.of(rx * 32 + lx, rz * 32 + lz);
                        if (seen.add(key)) {
                            keys.add(key);
                        }
                    }
                }
            }
            return keys;
        }
        return null;
    }
}
