package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.anvil.AnvilRegionFile;
import com.micatechnologies.minecraft.mcmcp.anvil.IdTable;
import com.micatechnologies.minecraft.mcmcp.anvil.RegionManifest;
import com.micatechnologies.minecraft.mcmcp.game.McmcpPaths;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.storage.RegionFile;

/**
 * Where region data lives on the game's machine (#260), and reading and writing it.
 *
 * <ul>
 *   <li>{@code <game>/mcmcp/inbox/<owner>/<group>/}: files put with {@code game_put_file};</li>
 *   <li>{@code <game>/mcmcp/export/<name>/}: an export's region files, {@code registry.json} and
 *       {@code manifest.json}, and whose it is ({@link RegionExports});</li>
 *   <li>{@code <world>/mcmcp-undo-regions/<id>/}: an import's backup, the same three, never deleted
 *       on its own (game_storage expires them by age when a person says so).</li>
 * </ul>
 */
final class RegionFiles {

    static final String BACKUP_FOLDER = "mcmcp-undo-regions";
    static final String REGISTRY = "registry.json";
    static final String MANIFEST = "manifest.json";

    /** The most a registry file may be: a level.dat with a big pack's ids is a few megabytes. */
    private static final long MAX_REGISTRY_BYTES = 64L * 1024L * 1024L;

    private static final AtomicLong LAST_ID = new AtomicLong();

    private RegionFiles() {
    }

    static File inboxRoot() {
        return new File(new File(McmcpPaths.gameDirectory(), "mcmcp"), "inbox");
    }

    static File exportRoot() {
        return new File(new File(McmcpPaths.gameDirectory(), "mcmcp"), "export");
    }

    static File backupRoot(File worldDirectory) {
        return new File(worldDirectory, BACKUP_FOLDER);
    }

    /** A new backup id: {@code r} and the time in milliseconds, unique within this process. Sorts by age. */
    static String newBackupId() {
        long now = System.currentTimeMillis();
        return "r" + LAST_ID.updateAndGet(last -> Math.max(last + 1, now));
    }

    /** Whether a string is an id {@link #newBackupId} could have made. */
    static boolean isBackupId(@Nullable String id) {
        return id != null && id.matches("r[0-9]{1,19}");
    }

    /** The millisecond a backup was begun, from its id, or -1. */
    static long backupTime(String id) {
        try {
            return isBackupId(id) ? Long.parseLong(id.substring(1)) : -1L;
        }
        catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** The region files in a folder or its {@code region} subfolder, by name. */
    static Map<String, File> regionFiles(File folder) {
        Map<String, File> found = new java.util.TreeMap<>();
        for (File parent : new File[] {folder, new File(folder, "region")}) {
            File[] entries = parent.listFiles();
            if (entries == null) {
                continue;
            }
            for (File entry : entries) {
                if (entry.isFile() && AnvilRegionFile.coordinates(entry.getName()) != null) {
                    found.putIfAbsent(entry.getName(), entry);
                }
            }
        }
        return found;
    }

    /**
     * The server's block and biome ids by name, as {@code registry.json} holds them. Registries are
     * fixed once the server has started, so this is read wherever it is needed.
     */
    static JsonObject serverRegistry() {
        JsonObject blocks = new JsonObject();
        for (Block block : Block.REGISTRY) {
            ResourceLocation name = Block.REGISTRY.getNameForObject(block);
            if (name != null) {
                blocks.addProperty(name.toString(), Block.getIdFromBlock(block));
            }
        }
        JsonObject biomes = new JsonObject();
        for (Biome biome : Biome.REGISTRY) {
            ResourceLocation name = biome.getRegistryName();
            if (name != null) {
                biomes.addProperty(name.toString(), Biome.getIdForBiome(biome));
            }
        }
        JsonObject json = new JsonObject();
        json.add("blocks", blocks);
        json.add("biomes", biomes);
        return json;
    }

    /**
     * Reads a registry table: JSON in either of {@link IdTable}'s shapes, or a save's {@code level.dat}
     * (FML's registries in it), told apart by gzip's first two bytes.
     *
     * @throws IllegalArgumentException with a message for the caller when it is neither
     */
    static IdTable readRegistry(File file) throws IOException {
        if (!file.isFile()) {
            throw new IllegalArgumentException("There is no registry file '" + file.getName() + "' in the source.");
        }
        if (file.length() > MAX_REGISTRY_BYTES) {
            throw new IllegalArgumentException("The registry file '" + file.getName() + "' is " + file.length()
                + " bytes, more than one can be.");
        }
        byte[] bytes = Files.readAllBytes(file.toPath());
        if (bytes.length > 2 && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
            NBTTagCompound root;
            try {
                root = CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes));
            }
            catch (IOException | RuntimeException e) {
                throw new IllegalArgumentException("'" + file.getName() + "' is gzip but not a level.dat: " + e.getMessage());
            }
            NBTTagCompound registries = root.getCompoundTag("FML").getCompoundTag("Registries");
            Map<String, Integer> blocks = levelIds(registries, "minecraft:blocks");
            if (blocks.isEmpty()) {
                throw new IllegalArgumentException("'" + file.getName() + "' has no FML block registry (FML > "
                    + "Registries > minecraft:blocks): it is not a modded 1.12.2 level.dat.");
            }
            JsonObject json = new JsonObject();
            json.add("blocks", toJson(blocks));
            json.add("biomes", toJson(levelIds(registries, "minecraft:biomes")));
            return IdTable.parse(json);
        }
        JsonElement parsed;
        try {
            parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8));
        }
        catch (RuntimeException e) {
            parsed = null;
        }
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("'" + file.getName() + "' is neither a JSON registry table nor a "
                + "level.dat.");
        }
        return IdTable.parse(parsed.getAsJsonObject());
    }

    private static Map<String, Integer> levelIds(NBTTagCompound registries, String registry) {
        Map<String, Integer> ids = new HashMap<>();
        NBTTagList list = registries.getCompoundTag(registry).getTagList("ids", 10);
        for (int i = 0; i < list.tagCount() && ids.size() < IdTable.MAX_ENTRIES; i++) {
            NBTTagCompound entry = list.getCompoundTagAt(i);
            if (entry.hasKey("K", 8) && entry.hasKey("V", 99)) {
                ids.put(entry.getString("K"), entry.getInteger("V"));
            }
        }
        return ids;
    }

    private static JsonObject toJson(Map<String, Integer> ids) {
        JsonObject json = new JsonObject();
        for (Map.Entry<String, Integer> entry : ids.entrySet()) {
            json.addProperty(entry.getKey(), entry.getValue());
        }
        return json;
    }

    /** Reads a manifest, or null when the folder has none. */
    @Nullable
    static RegionManifest readManifest(File folder) throws IOException {
        return readManifestFile(new File(folder, MANIFEST));
    }

    /** Reads a manifest file of any name, or null when there is none. Capped like a registry. */
    @Nullable
    static RegionManifest readManifestFile(File file) throws IOException {
        if (!file.isFile()) {
            return null;
        }
        if (file.length() > 64L * 1024 * 1024) {
            throw new IllegalArgumentException("'" + file.getName() + "' is over 64 MB: not a region manifest.");
        }
        JsonElement parsed = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        if (parsed == null || !parsed.isJsonObject()) {
            throw new IllegalArgumentException("'" + file + "' is not a region manifest.");
        }
        return RegionManifest.parse(parsed.getAsJsonObject());
    }

    /** Writes JSON a person may open (a manifest, a registry), through a temporary file. */
    static void writeJson(File file, JsonObject json) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Could not make " + parent);
        }
        File temporary = new File(parent, file.getName() + ".tmp");
        // Compact: a 1,024-chunk manifest pretty-printed is twice the size, and nothing reads it by eye.
        Files.write(temporary.toPath(), Json.write(json).getBytes(StandardCharsets.UTF_8));
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Bytes under a folder, every level down. */
    static long sizeOf(File folder) {
        long total = 0L;
        File[] entries = folder.listFiles();
        if (entries == null) {
            return folder.isFile() ? folder.length() : 0L;
        }
        for (File entry : entries) {
            total += entry.isDirectory() ? sizeOf(entry) : entry.length();
        }
        return total;
    }

    /** Removes a folder and everything in it. Returns the files removed. */
    static int deleteTree(File folder) {
        int removed = 0;
        File[] entries = folder.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                if (entry.isDirectory()) {
                    removed += deleteTree(entry);
                }
                else if (entry.delete()) {
                    removed++;
                }
            }
        }
        if (!folder.delete() && folder.exists()) {
            Mcmcp.LOGGER.debug("MCMCP could not remove " + folder);
        }
        return removed;
    }

    /**
     * Region files being written: a backup's or an export's. One {@link RegionFile} a region, opened on
     * first use and closed together. The game's own {@code RegionFile} writes the chunk the way the
     * world's files hold it, so what is written here reads back like any save.
     */
    static final class Writer implements Closeable {

        private final File folder;
        private final Map<Long, RegionFile> open = new HashMap<>();
        private int chunks;

        Writer(File folder) {
            this.folder = folder;
        }

        private synchronized RegionFile regionFor(int chunkX, int chunkZ) throws IOException {
            long key = ((long) (chunkX >> 5) << 32) | ((chunkZ >> 5) & 0xFFFFFFFFL);
            RegionFile file = open.get(key);
            if (file == null) {
                File region = new File(folder, "region");
                if (!region.isDirectory() && !region.mkdirs()) {
                    throw new IOException("Could not make " + region);
                }
                file = new RegionFile(new File(region, "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca"));
                open.put(key, file);
            }
            return file;
        }

        /** Whether the files already hold this chunk. */
        synchronized boolean has(int chunkX, int chunkZ) throws IOException {
            return regionFor(chunkX, chunkZ).chunkExists(chunkX & 31, chunkZ & 31);
        }

        /**
         * Writes a chunk's whole NBT ({@code {Level: ..., DataVersion: ...}}). On disk when this returns.
         *
         * @param keepFirst leave a chunk the files already hold as it is: a backup keeps the oldest copy
         */
        synchronized boolean write(int chunkX, int chunkZ, NBTTagCompound root, boolean keepFirst) throws IOException {
            RegionFile file = regionFor(chunkX, chunkZ);
            if (keepFirst && file.chunkExists(chunkX & 31, chunkZ & 31)) {
                return false;
            }
            DataOutputStream out = file.getChunkDataOutputStream(chunkX & 31, chunkZ & 31);
            if (out == null) {
                throw new IOException("chunk " + chunkX + "," + chunkZ + " has no place in its region file");
            }
            try {
                CompressedStreamTools.write(root, out);
            }
            finally {
                out.close();
            }
            chunks++;
            return true;
        }

        synchronized int chunks() {
            return chunks;
        }

        /** The region files written, by name. */
        synchronized List<File> files() {
            List<File> files = new ArrayList<>();
            File[] entries = new File(folder, "region").listFiles();
            if (entries != null) {
                for (File entry : entries) {
                    if (entry.isFile() && AnvilRegionFile.coordinates(entry.getName()) != null) {
                        files.add(entry);
                    }
                }
            }
            return files;
        }

        @Override
        public synchronized void close() throws IOException {
            IOException first = null;
            for (RegionFile file : open.values()) {
                try {
                    file.close();
                }
                catch (IOException e) {
                    if (first == null) {
                        first = e;
                    }
                }
            }
            open.clear();
            if (first != null) {
                throw first;
            }
        }
    }
}
