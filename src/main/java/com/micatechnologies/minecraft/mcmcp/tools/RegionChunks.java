package com.micatechnologies.minecraft.mcmcp.tools;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.anvil.AnvilSection;
import com.micatechnologies.minecraft.mcmcp.anvil.ChunkDigest;
import com.micatechnologies.minecraft.mcmcp.anvil.IdRemap;
import com.micatechnologies.minecraft.mcmcp.anvil.ImportTally;
import com.micatechnologies.minecraft.mcmcp.regions.BiomeWrite;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityTracker;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.registry.RegistryNamespaced;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.chunk.storage.RegionFileCache;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;

/**
 * Whole chunks as data (#260): read out of the world as the game saves them, decoded from a region
 * file into what the game holds, and put back, in place or beside the world.
 *
 * <p>What runs where: decoding a file and building its sections is plain data work and runs on the
 * caller's worker; every step that touches the world, a loaded chunk or a tile entity is marked
 * "game thread" and is only called from inside {@code ToolContext.onGameThread}.
 */
final class RegionChunks {

    /** A chunk's DataVersion in 1.12.2, as the game writes it. */
    static final int DATA_VERSION = 1343;

    private RegionChunks() {
    }

    // ------------------------------------------------------------------
    // The chunk saver
    // ------------------------------------------------------------------

    private static volatile Method writeChunkToNbt;
    private static volatile boolean writerMissing;
    private static volatile Field tileRegistry;
    private static volatile boolean tileRegistryMissing;
    private static volatile Field dormantSize;
    private static volatile boolean dormantMissing;

    /** AnvilChunkLoader's own writer, by its SRG name (the dev name is found from it). Null when it cannot be had. */
    @Nullable
    private static Method writer() {
        Method method = writeChunkToNbt;
        if (method != null || writerMissing) {
            return method;
        }
        try {
            method = ObfuscationReflectionHelper.findMethod(AnvilChunkLoader.class, "func_75820_a", void.class,
                Chunk.class, World.class, NBTTagCompound.class);
            writeChunkToNbt = method;
        }
        catch (RuntimeException e) {
            writerMissing = true;
            Mcmcp.LOGGER.warn("MCMCP cannot reach the chunk writer; region export and import backups are off", e);
        }
        return method;
    }

    /**
     * A loaded chunk's whole NBT ({@code {Level, DataVersion}}), as the world's own saver writes it, mods'
     * changes to that writer included. Game thread. Null when this world's saver is not the Anvil one.
     */
    @Nullable
    static NBTTagCompound serialize(WorldServer world, Chunk chunk) throws ReflectiveOperationException {
        ChunkProviderServer provider = world.getChunkProvider();
        if (!(provider.chunkLoader instanceof AnvilChunkLoader)) {
            return null;
        }
        Method method = writer();
        if (method == null) {
            return null;
        }
        NBTTagCompound root = new NBTTagCompound();
        NBTTagCompound level = new NBTTagCompound();
        root.setTag("Level", level);
        root.setInteger("DataVersion", DATA_VERSION);
        FMLCommonHandler.instance().getDataFixer().writeVersionData(root);
        method.invoke(provider.chunkLoader, chunk, world, level);
        return root;
    }

    /** Whether the chunk writer can be reached: export, backups and verify need it. */
    static boolean canSerialize() {
        return writer() != null;
    }

    /** The folder a world's chunks are saved under (its {@code region} folder's parent). Game thread. */
    @Nullable
    static File saveLocation(ChunkProviderServer provider) {
        return provider.chunkLoader instanceof AnvilChunkLoader
            ? ((AnvilChunkLoader) provider.chunkLoader).chunkSaveLocation : null;
    }

    /**
     * A copy of the chunk's NBT waiting in the saver's queue, or null when none is. Game thread; the copy
     * is plain data and may then go anywhere.
     */
    @Nullable
    static NBTTagCompound pendingCopy(ChunkProviderServer provider, int x, int z) {
        Map<ChunkPos, NBTTagCompound> pending = ServerBiomeTools.pendingOf(provider);
        NBTTagCompound queued = pending == null ? null : pending.get(new ChunkPos(x, z));
        return queued == null ? null : queued.copy();
    }

    /**
     * A chunk's NBT as its region file holds it, or null when it holds none. Any thread: the region
     * cache and each region file are synchronized, as the save thread uses them. Never creates a region
     * file (the cache would, for one that is not there).
     */
    @Nullable
    static NBTTagCompound diskRoot(File saveLocation, int x, int z) throws IOException {
        File file = new File(new File(saveLocation, "region"), "r." + (x >> 5) + "." + (z >> 5) + ".mca");
        if (!file.isFile()) {
            return null;
        }
        DataInputStream in = RegionFileCache.getChunkInputStream(saveLocation, x, z);
        if (in == null) {
            return null;
        }
        try {
            return CompressedStreamTools.read(in);
        }
        catch (RuntimeException e) {
            throw new IOException("chunk " + x + "," + z + " on disk is not NBT: " + e.getMessage(), e);
        }
        finally {
            in.close();
        }
    }

    /** A chunk's saved NBT: the saver's queued copy, else the region file's. Game thread. */
    @Nullable
    static NBTTagCompound savedRoot(ChunkProviderServer provider, int x, int z) throws IOException {
        File location = saveLocation(provider);
        if (location == null) {
            return null;
        }
        NBTTagCompound queued = pendingCopy(provider, x, z);
        return queued != null ? queued : diskRoot(location, x, z);
    }

    /**
     * Whether the save thread is writing this chunk right now. While it is, a save queued for it is
     * dropped without a word, and a read sees the old copy. Null when the saver cannot be seen.
     */
    @Nullable
    static Boolean beingSaved(ChunkProviderServer provider, int x, int z) {
        Set<ChunkPos> saving = ServerBiomeTools.beingSavedOf(provider);
        return saving == null ? null : saving.contains(new ChunkPos(x, z));
    }

    /**
     * Forge's dormant chunk cache size, or -1 when it cannot be read. A cache that is on can hand an
     * old chunk object back when the chunk is next loaded, over whatever was saved beside the world.
     */
    static int dormantCacheSize() {
        if (dormantMissing) {
            return -1;
        }
        try {
            Field field = dormantSize;
            if (field == null) {
                // Forge's own field: not obfuscated, so its name is the same in every environment.
                field = net.minecraftforge.common.ForgeChunkManager.class.getDeclaredField("dormantChunkCacheSize");
                field.setAccessible(true);
                dormantSize = field;
            }
            return field.getInt(null);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            dormantMissing = true;
            return -1;
        }
    }

    /** Whether a tile entity id is registered on this server; true when that cannot be told. */
    @SuppressWarnings("unchecked")
    static boolean tileEntityKnown(String id) {
        if (tileRegistryMissing) {
            return true;
        }
        try {
            Field field = tileRegistry;
            if (field == null) {
                field = ObfuscationReflectionHelper.findField(TileEntity.class, "field_190562_f");
                tileRegistry = field;
            }
            Object registry = field.get(null);
            return !(registry instanceof RegistryNamespaced)
                || ((RegistryNamespaced<ResourceLocation, Object>) registry).getObject(new ResourceLocation(id)) != null;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            tileRegistryMissing = true;
            return true;
        }
    }

    // ------------------------------------------------------------------
    // What a saved chunk holds
    // ------------------------------------------------------------------

    /** The parts of a chunk's NBT an import compares and reports. */
    static final class Summary {
        /** Null when its sections could not be read. */
        @Nullable
        ChunkDigest.Result digest;
        /** Cells by server block id. */
        final Map<Integer, Long> blocks = new HashMap<>();
        final List<String> tileIds = new ArrayList<>();
        int entities;
        long inhabitedTime;
        long lastUpdate;
        @Nullable
        int[] biomes;
    }

    /**
     * What a chunk the server saved holds, from its whole NBT. Its state ids are the server's own, so
     * they are hashed as they are. Any thread.
     */
    static Summary summarize(NBTTagCompound root) {
        Summary summary = new Summary();
        NBTTagCompound level = root.getCompoundTag("Level");
        summary.inhabitedTime = level.getLong("InhabitedTime");
        summary.lastUpdate = level.getLong("LastUpdate");
        summary.entities = level.getTagList("Entities", 10).tagCount();
        summary.biomes = ServerBiomeTools.nbtBiomes(level);
        if (summary.biomes != null && summary.biomes.length != ChunkDigest.COLUMNS) {
            summary.biomes = null;
        }
        ChunkDigest digest = new ChunkDigest();
        NBTTagList tiles = level.getTagList("TileEntities", 10);
        for (int i = 0; i < tiles.tagCount(); i++) {
            NBTTagCompound tile = tiles.getCompoundTagAt(i);
            String id = tile.getString("id");
            summary.tileIds.add(id);
            digest.tileEntity(tile.getInteger("x"), tile.getInteger("y"), tile.getInteger("z"), id);
        }
        int[][] sections = new int[ChunkDigest.SECTIONS][];
        NBTTagList list = level.getTagList("Sections", 10);
        try {
            for (int i = 0; i < list.tagCount(); i++) {
                NBTTagCompound section = list.getCompoundTagAt(i);
                int y = section.getByte("Y");
                if (y < 0 || y >= ChunkDigest.SECTIONS) {
                    continue;
                }
                AnvilSection decoded = decodeSection(section);
                sections[y] = ChunkDigest.expand(decoded, decoded.states);
                int[] counts = decoded.counts();
                for (int s = 0; s < decoded.states.length; s++) {
                    if (counts[s] > 0) {
                        summary.blocks.merge(decoded.states[s] >>> 4, (long) counts[s], Long::sum);
                    }
                }
            }
        }
        catch (IllegalArgumentException e) {
            // Unreadable sections: it is not the same as anything, so it reads as changed.
            return summary;
        }
        for (int[] section : sections) {
            digest.section(section);
        }
        summary.digest = digest.biomes(summary.biomes).finish();
        return summary;
    }

    /** A section of a chunk's NBT, either layout. */
    static AnvilSection decodeSection(NBTTagCompound section) {
        return AnvilSection.decode(section.hasKey("Blocks", 7) ? section.getByteArray("Blocks") : null,
            section.hasKey("Data", 7) ? section.getByteArray("Data") : null,
            section.hasKey("Add", 7) ? section.getByteArray("Add") : null,
            section.hasKey("Palette", 11) ? section.getIntArray("Palette") : null);
    }

    /** Parses a chunk's NBT from its inflated bytes. */
    static NBTTagCompound parse(byte[] bytes) throws IOException {
        try {
            return CompressedStreamTools.read(new DataInputStream(new ByteArrayInputStream(bytes)));
        }
        catch (RuntimeException e) {
            // A depth past the reader's limit, a negative length: a file that is not NBT.
            throw new IOException("not NBT: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // What goes into a chunk
    // ------------------------------------------------------------------

    /** A chunk that is not right, and why. */
    static final class Malformed extends Exception {
        Malformed(String message) {
            super(message);
        }
    }

    /** Everything that will be written into one chunk. Built on the worker; installed on the game thread. */
    static final class Incoming {
        int x;
        int z;
        /** Null until built; null entries are sections of air. */
        @Nullable
        ExtendedBlockStorage[] storage;
        @Nullable
        byte[][] blockLight;
        @Nullable
        byte[][] skyLight;
        @Nullable
        int[] heightMap;
        boolean lightFromSource;
        /** Whether the chunk is marked populated: false leaves it to the game's own population pass. */
        boolean populated = true;
        /** Server biome ids, or null to keep what the world has. */
        @Nullable
        int[] biomes;
        final List<NBTTagCompound> tiles = new ArrayList<>();
        int entities;
        long inhabitedTime;
        /** False when a cell or biome could not be mapped: the chunk is not written. */
        boolean mapped = true;
        @Nullable
        ChunkDigest.Result digest;
    }

    /** Maps a source file's ids to the server's, once a state; and builds sections from them. */
    static final class Decoder {
        final IdRemap blocks;
        final IdRemap biomes;
        final boolean hasSky;
        /** "auto", "source" or "recompute". */
        final String light;
        final boolean extendedBiomes;
        final Map<Integer, String> blockNames;
        private final Map<Integer, Integer> canonical = new HashMap<>();
        final Set<String> badStates = new java.util.TreeSet<>();
        final Set<String> badBiomes = new java.util.TreeSet<>();

        Decoder(IdRemap blocks, IdRemap biomes, boolean hasSky, String light, boolean extendedBiomes,
                Map<Integer, String> blockNames) {
            this.blocks = blocks;
            this.biomes = biomes;
            this.hasSky = hasSky;
            this.light = light;
            this.extendedBiomes = extendedBiomes;
            this.blockNames = blockNames;
        }

        /**
         * The state id the game holds for a server block id and meta, or -1 when that block does not
         * exist or refuses the meta. A meta a block maps to another state is that state's id, so a digest
         * of the source hashes what the game will hold. Reads the block registries, which are fixed once
         * the server has started.
         */
        int canonical(int serverId, int meta) {
            int key = serverId << 4 | meta & 15;
            Integer known = canonical.get(key);
            if (known != null) {
                return known;
            }
            int result = -1;
            try {
                IBlockState state = Block.BLOCK_STATE_IDS.getByValue(key);
                if (state == null) {
                    Block block = Block.getBlockById(serverId);
                    if (block != null && Block.getIdFromBlock(block) == serverId) {
                        state = block.getStateFromMeta(meta);
                    }
                }
                if (state != null) {
                    result = Block.BLOCK_STATE_IDS.get(state);
                }
            }
            catch (RuntimeException e) {
                result = -1;
            }
            canonical.put(key, result);
            return result;
        }

        /**
         * Decodes a chunk of the source.
         *
         * @param build  build its sections too (an apply), not only its digest
         * @param tally  where its counts go (a scan), or null
         * @throws Malformed when the chunk is not what it says it is
         */
        Incoming decode(byte[] bytes, int x, int z, boolean build, @Nullable ImportTally tally)
            throws Malformed {
            NBTTagCompound root;
            try {
                root = parse(bytes);
            }
            catch (IOException e) {
                throw new Malformed(e.getMessage());
            }
            if (!root.hasKey("Level", 10)) {
                throw new Malformed("no Level");
            }
            NBTTagCompound level = root.getCompoundTag("Level");
            if (!level.hasKey("xPos", 99) || !level.hasKey("zPos", 99) || level.getInteger("xPos") != x
                || level.getInteger("zPos") != z) {
                throw new Malformed("its xPos/zPos (" + level.getInteger("xPos") + ", " + level.getInteger("zPos")
                    + ") are not its place in the region file");
            }
            Incoming in = new Incoming();
            in.x = x;
            in.z = z;
            in.inhabitedTime = level.getLong("InhabitedTime");
            in.entities = level.getTagList("Entities", 10).tagCount();
            boolean sourceLight = "source".equals(light) || "auto".equals(light) && level.getBoolean("LightPopulated");

            ChunkDigest digest = new ChunkDigest();
            NBTTagList tiles = level.getTagList("TileEntities", 10);
            for (int i = 0; i < tiles.tagCount(); i++) {
                NBTTagCompound tile = tiles.getCompoundTagAt(i);
                int tx = tile.getInteger("x");
                int ty = tile.getInteger("y");
                int tz = tile.getInteger("z");
                String id = tile.getString("id");
                if (id.isEmpty() || tx >> 4 != x || tz >> 4 != z || ty < 0 || ty > 255) {
                    throw new Malformed("tile entity " + i + " (" + id + " at " + tx + "," + ty + "," + tz
                        + ") is not inside the chunk");
                }
                in.tiles.add(tile.copy());
                digest.tileEntity(tx, ty, tz, id);
                if (tally != null && !tileEntityKnown(id)) {
                    tally.unknownTileEntityIds.add(id);
                }
            }

            if (level.hasKey("Biomes", 11) || level.hasKey("Biomes", 7)) {
                int[] ids = ServerBiomeTools.nbtBiomes(level);
                if (ids == null || ids.length != ChunkDigest.COLUMNS) {
                    throw new Malformed("its Biomes is not " + ChunkDigest.COLUMNS + " long");
                }
                int[] mapped = new int[ChunkDigest.COLUMNS];
                for (int i = 0; i < ids.length; i++) {
                    if (ids[i] < 0) {
                        mapped[i] = -1;
                        continue;
                    }
                    int id = biomes.map(ids[i]);
                    if (id < 0) {
                        in.mapped = false;
                        mapped[i] = -1;
                        continue;
                    }
                    if (!BiomeWrite.fits(id, extendedBiomes) || Biome.getBiome(id) == null && !biomes.isIdentity()) {
                        badBiomes.add("biome id " + id);
                        in.mapped = false;
                    }
                    mapped[i] = id;
                }
                in.biomes = mapped;
            }

            NBTTagList list = level.getTagList("Sections", 10);
            int[][] cells = new int[ChunkDigest.SECTIONS][];
            boolean[] seen = new boolean[ChunkDigest.SECTIONS];
            if (build) {
                in.storage = new ExtendedBlockStorage[ChunkDigest.SECTIONS];
                in.blockLight = new byte[ChunkDigest.SECTIONS][];
                in.skyLight = new byte[ChunkDigest.SECTIONS][];
            }
            for (int i = 0; i < list.tagCount(); i++) {
                NBTTagCompound section = list.getCompoundTagAt(i);
                int y = section.getByte("Y");
                if (y < 0 || y >= ChunkDigest.SECTIONS || seen[y]) {
                    throw new Malformed("section " + i + " has Y " + y + (y >= 0 && y < 16 ? " twice" : ", not 0-15"));
                }
                seen[y] = true;
                AnvilSection decoded;
                try {
                    decoded = decodeSection(section);
                }
                catch (IllegalArgumentException e) {
                    throw new Malformed("section Y " + y + ": " + e.getMessage());
                }
                int[] mapped = new int[decoded.states.length];
                int[] counts = tally != null ? decoded.counts() : null;
                for (int s = 0; s < decoded.states.length; s++) {
                    int source = decoded.states[s];
                    int serverId = blocks.map(AnvilSection.blockId(source));
                    if (serverId < 0) {
                        in.mapped = false;
                        mapped[s] = -1;
                        continue;
                    }
                    int state = canonical(serverId, AnvilSection.meta(source));
                    if (state < 0) {
                        String name = blockNames.get(serverId);
                        badStates.add((name == null ? "id " + serverId : name) + " meta " + AnvilSection.meta(source));
                        in.mapped = false;
                    }
                    mapped[s] = state;
                    if (counts != null && counts[s] > 0 && state > 0) {
                        String name = blockNames.get(state >>> 4);
                        ImportTally.add(tally.blocksByMod, ImportTally.modOf(name == null ? "?" : name), counts[s]);
                    }
                }
                if (!in.mapped) {
                    continue;
                }
                cells[y] = ChunkDigest.expand(decoded, mapped);
                if (build) {
                    in.storage[y] = build(y, cells[y], hasSky);
                    byte[] block = section.hasKey("BlockLight", 7) ? section.getByteArray("BlockLight") : null;
                    byte[] sky = section.hasKey("SkyLight", 7) ? section.getByteArray("SkyLight") : null;
                    if (block == null || block.length != 2048 || hasSky && (sky == null || sky.length != 2048)) {
                        sourceLight = false;
                    }
                    else {
                        in.blockLight[y] = block.clone();
                        in.skyLight[y] = hasSky ? sky.clone() : null;
                    }
                }
            }
            if (sourceLight && level.hasKey("HeightMap", 11) && level.getIntArray("HeightMap").length == 256) {
                in.heightMap = level.getIntArray("HeightMap").clone();
            }
            else {
                sourceLight = false;
            }
            in.lightFromSource = sourceLight;
            if (in.mapped) {
                for (int[] section : cells) {
                    digest.section(section);
                }
                in.digest = digest.biomes(in.biomes).finish();
            }
            return in;
        }
    }

    /**
     * A section from state ids, or null when it is all air. Off the game thread: an
     * {@link ExtendedBlockStorage} not yet in any chunk is plain data, and the states come from the
     * block registry, which is fixed once the server has started.
     */
    @Nullable
    static ExtendedBlockStorage build(int sectionY, int[] states, boolean hasSky) {
        ExtendedBlockStorage storage = null;
        IBlockState last = null;
        int lastId = Integer.MIN_VALUE;
        for (int i = 0; i < states.length; i++) {
            int id = states[i];
            if (id == 0) {
                continue;
            }
            if (id != lastId) {
                last = Block.BLOCK_STATE_IDS.getByValue(id);
                lastId = id;
            }
            if (last == null) {
                continue;
            }
            if (storage == null) {
                storage = new ExtendedBlockStorage(sectionY << 4, hasSky);
            }
            storage.set(i & 15, (i >> 8) & 15, (i >> 4) & 15, last);
        }
        return storage;
    }

    // ------------------------------------------------------------------
    // Putting it in
    // ------------------------------------------------------------------

    /** What one chunk's install did. */
    static final class Installed {
        int tileEntitiesRemoved;
        int tileEntitiesAdded;
    }

    /**
     * Replaces a loaded chunk's contents. Game thread. Its tile entities go properly (removed from the
     * world's lists, invalidated), its pending block ticks are dropped with it, and the new ones are made
     * from the source's data. Entities are left as they are.
     */
    static Installed installInPlace(WorldServer world, Chunk chunk, Incoming in) {
        Installed done = new Installed();
        for (BlockPos pos : new ArrayList<>(chunk.getTileEntityMap().keySet())) {
            try {
                world.removeTileEntity(pos);
                done.tileEntitiesRemoved++;
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not remove a tile entity at " + pos + " before an import", e);
            }
        }
        world.getPendingBlockUpdates(chunk, true);
        int[] keep = in.biomes == null ? ServerBiomeTools.loadedBiomes(chunk) : null;
        chunk.setStorageArrays(in.storage == null ? new ExtendedBlockStorage[ChunkDigest.SECTIONS] : in.storage);
        finish(world, chunk, in, keep);
        for (NBTTagCompound tag : in.tiles) {
            try {
                TileEntity tile = TileEntity.create(world, tag.copy());
                if (tile != null) {
                    world.setTileEntity(tile.getPos(), tile);
                    if (chunk.getTileEntityMap().get(tile.getPos()) == tile) {
                        done.tileEntitiesAdded++;
                    }
                }
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not make an imported tile entity " + tag.getString("id"), e);
            }
        }
        chunk.markDirty();
        return done;
    }

    /**
     * A chunk built beside the world, never in its loaded map, for the saver to write. Game thread: a
     * new chunk asks mods for its capabilities, and a tile entity is made against the world.
     */
    static Chunk detached(WorldServer world, Incoming in, @Nullable int[] keepBiomes, long inhabitedTime,
                          Installed done) {
        Chunk chunk = new Chunk(world, in.x, in.z);
        chunk.setStorageArrays(in.storage == null ? new ExtendedBlockStorage[ChunkDigest.SECTIONS] : in.storage);
        finish(world, chunk, in, keepBiomes);
        chunk.setInhabitedTime(inhabitedTime);
        for (NBTTagCompound tag : in.tiles) {
            try {
                TileEntity tile = TileEntity.create(world, tag.copy());
                if (tile != null) {
                    chunk.addTileEntity(tile.getPos(), tile);
                    if (chunk.getTileEntityMap().get(tile.getPos()) == tile) {
                        done.tileEntitiesAdded++;
                    }
                }
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not make an imported tile entity " + tag.getString("id"), e);
            }
        }
        return chunk;
    }

    /** Light, height, biomes and flags, once the sections are in. */
    private static void finish(WorldServer world, Chunk chunk, Incoming in, @Nullable int[] keepBiomes) {
        // Always: it is also what refreshes the precipitation heights, which nothing else here can reach.
        chunk.generateSkylightMap();
        if (in.lightFromSource && in.storage != null) {
            ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
            for (int y = 0; y < storage.length; y++) {
                ExtendedBlockStorage section = storage[y];
                if (section == null) {
                    continue;
                }
                if (in.blockLight != null && in.blockLight[y] != null) {
                    section.setBlockLight(new NibbleArray(in.blockLight[y].clone()));
                }
                if (world.provider.hasSkyLight() && in.skyLight != null && in.skyLight[y] != null) {
                    section.setSkyLight(new NibbleArray(in.skyLight[y].clone()));
                }
            }
            if (in.heightMap != null && in.heightMap.length == chunk.getHeightMap().length) {
                chunk.setHeightMap(in.heightMap.clone());
            }
        }
        int[] biomes = in.biomes != null ? in.biomes : keepBiomes;
        if (biomes != null && biomes.length == ChunkDigest.COLUMNS) {
            writeBiomes(chunk, biomes);
        }
        // An import is always populated: left unpopulated, the game decorates the chunk the next time its
        // neighbours load, writing trees and ores over what was imported and into those neighbours. Only a
        // regeneration that asks for population leaves it unset.
        chunk.setTerrainPopulated(in.populated);
        chunk.setLightPopulated(in.lightFromSource);
    }

    /** Sets a chunk's biome ids, through an id extender's int array where there is one. Game thread. */
    static void writeBiomes(Chunk chunk, int[] ids) {
        int[] extended = ServerBiomeWriteTools.extendedBiomes(chunk);
        if (extended != null && extended.length == ids.length) {
            System.arraycopy(ids, 0, extended, 0, ids.length);
            ServerBiomeWriteTools.storeExtendedBiomes(chunk, extended);
            return;
        }
        byte[] bytes = chunk.getBiomeArray();
        for (int i = 0; i < bytes.length && i < ids.length; i++) {
            // 255 is a column not set yet, as the game writes one.
            bytes[i] = (byte) (ids[i] < 0 ? 255 : ids[i]);
        }
    }

    // ------------------------------------------------------------------
    // Players
    // ------------------------------------------------------------------

    /** The players a chunk is being sent to. Game thread. */
    static List<String> watchers(WorldServer world, int x, int z) {
        List<String> names = new ArrayList<>();
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(x, z);
        if (entry != null) {
            for (EntityPlayerMP player : entry.getWatchingPlayers()) {
                names.add(player.getName());
            }
        }
        return names;
    }

    /** Players within {@code range} chunks of a chunk, either way. Game thread. */
    static List<String> near(WorldServer world, int x, int z, int range) {
        List<String> names = new ArrayList<>();
        for (EntityPlayer player : world.playerEntities) {
            if (Math.abs(player.chunkCoordX - x) <= range && Math.abs(player.chunkCoordZ - z) <= range) {
                names.add(player.getName());
            }
        }
        return names;
    }

    /**
     * Sends a chunk again, whole, to the players who have it, and each non-player entity standing in it
     * afresh (the client puts the new chunk in place of its old one, and an entity that does not move is
     * never added to the new one's lists, so it went unseen). Game thread. Returns the players sent to.
     */
    static int resend(WorldServer world, Chunk chunk) {
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(chunk.x, chunk.z);
        if (entry == null || !entry.isSentToPlayers()) {
            return 0;
        }
        List<EntityPlayerMP> watching = entry.getWatchingPlayers();
        if (watching.isEmpty()) {
            return 0;
        }
        SPacketChunkData packet = new SPacketChunkData(chunk, 65535);
        int sent = 0;
        for (EntityPlayerMP player : watching) {
            if (player.connection != null) {
                player.connection.sendPacket(packet);
                sent++;
            }
        }
        EntityTracker tracker = world.getEntityTracker();
        List<Entity> standing = new ArrayList<>();
        for (ClassInheritanceMultiMap<Entity> list : chunk.getEntityLists()) {
            for (Entity entity : list) {
                if (!(entity instanceof EntityPlayer)) {
                    standing.add(entity);
                }
            }
        }
        for (Entity entity : standing) {
            if (tracker.getTrackingPlayers(entity).isEmpty()) {
                continue;
            }
            try {
                tracker.untrack(entity);
                tracker.track(entity);
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not send an entity again after a chunk import", e);
            }
        }
        return sent;
    }
}
