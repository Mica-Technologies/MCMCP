package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.common.util.Constants;

/**
 * What a block write replaced, kept so the write can be put back.
 *
 * <h2>Why</h2>
 *
 * An agent clearing the wrong region, or filling with the wrong block, used to be a mistake only a
 * backup could fix. Each {@code server_set_blocks} call now leaves an undo point: every block it
 * changed, what that block was before (with its tile-entity data), and what was written. A restore
 * puts the old blocks back, and refuses — unless forced — where something has changed them since,
 * because restoring over a player's later work is a second mistake, not a fix.
 *
 * <h2>Cost</h2>
 *
 * Recorded as the write happens, one block at a time, for only the blocks that changed: there is no
 * snapshot pass over the region, and a fill that changes nothing records nothing. The record is a
 * palette of states plus int arrays, kept as gzipped NBT in the world's {@code mcmcp-undo} folder,
 * with a small JSON file beside it for listing and, for a batch, before and after maps.
 *
 * <p>World state is touched only by {@link Recorder} methods and {@link #resolveStates}, both on the
 * game thread. Everything else is files.
 */
public final class UndoPoints {

    /** The folder, inside a world's save folder, that holds its undo points. */
    public static final String FOLDER = "mcmcp-undo";

    /** The largest area, in columns, drawn as a before/after map. Beyond it there are no images. */
    private static final int MAX_IMAGE_COLUMNS = 512;

    /** The long edge of a before/after map, in pixels. */
    private static final int IMAGE_EDGE = 256;

    private static final AtomicLong LAST_ID = new AtomicLong();

    private UndoPoints() {
    }

    /** The folder holding a world's undo points. */
    public static File folder(World world) {
        return new File(world.getSaveHandler().getWorldDirectory(), FOLDER);
    }

    /** A new id: the time in milliseconds, made unique within this process. Sorts by age. */
    public static String newId() {
        long now = System.currentTimeMillis();
        long id = LAST_ID.updateAndGet(last -> Math.max(last + 1, now));
        return "u" + id;
    }

    // ------------------------------------------------------------------
    // Recording
    // ------------------------------------------------------------------

    /** Collects what a write changes, block by block. Game thread only. */
    public static final class Recorder {

        private final Map<IBlockState, Integer> palette = new IdentityHashMap<>();
        private final List<IBlockState> states = new ArrayList<>();
        private int[] positions = new int[96];
        private int[] before = new int[32];
        private int[] after = new int[32];
        private final NBTTagList tileEntities = new NBTTagList();
        private int count;
        private int minX = Integer.MAX_VALUE;
        private int minY = Integer.MAX_VALUE;
        private int minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE;
        private int maxY = Integer.MIN_VALUE;
        private int maxZ = Integer.MIN_VALUE;

        /** What is at {@code pos} now, to pass to {@link #record} once the write is done. */
        public Before capture(World world, BlockPos pos) {
            return new Before(world.getBlockState(pos), tileEntityNbt(world, pos));
        }

        /** Records one block the write changed. */
        public void record(BlockPos pos, Before was, IBlockState now) {
            if (count == before.length) {
                before = Arrays.copyOf(before, count * 2);
                after = Arrays.copyOf(after, count * 2);
                positions = Arrays.copyOf(positions, count * 6);
            }
            positions[count * 3] = pos.getX();
            positions[count * 3 + 1] = pos.getY();
            positions[count * 3 + 2] = pos.getZ();
            before[count] = index(was.state);
            after[count] = index(now);
            if (was.tileEntity != null) {
                NBTTagCompound entry = new NBTTagCompound();
                entry.setInteger("i", count);
                entry.setTag("nbt", was.tileEntity);
                tileEntities.appendTag(entry);
            }
            minX = Math.min(minX, pos.getX());
            minY = Math.min(minY, pos.getY());
            minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX());
            maxY = Math.max(maxY, pos.getY());
            maxZ = Math.max(maxZ, pos.getZ());
            count++;
        }

        public int count() {
            return count;
        }

        private int index(IBlockState state) {
            Integer index = palette.get(state);
            if (index == null) {
                index = states.size();
                palette.put(state, index);
                states.add(state);
            }
            return index;
        }

        /** The record as plain NBT, safe to hand off the game thread. */
        public NBTTagCompound toNbt() {
            NBTTagList paletteTag = new NBTTagList();
            for (IBlockState state : states) {
                ResourceLocation name = state.getBlock().getRegistryName();
                paletteTag.appendTag(new NBTTagString((name == null ? "minecraft:air" : name.toString())
                    + "#" + state.getBlock().getMetaFromState(state)));
            }
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger("version", 1);
            tag.setTag("palette", paletteTag);
            tag.setIntArray("positions", Arrays.copyOf(positions, count * 3));
            tag.setIntArray("before", Arrays.copyOf(before, count));
            tag.setIntArray("after", Arrays.copyOf(after, count));
            tag.setTag("tileEntities", tileEntities);
            return tag;
        }

        /** {from, to} of what was recorded, or null when nothing was. */
        @Nullable
        public JsonObject bounds() {
            if (count == 0) {
                return null;
            }
            JsonObject json = new JsonObject();
            json.add("from", GameJson.blockPos(new BlockPos(minX, minY, minZ)));
            json.add("to", GameJson.blockPos(new BlockPos(maxX, maxY, maxZ)));
            return json;
        }
    }

    /** A block as it was before a write. */
    public static final class Before {

        final IBlockState state;
        @Nullable
        final NBTTagCompound tileEntity;

        Before(IBlockState state, @Nullable NBTTagCompound tileEntity) {
            this.state = state;
            this.tileEntity = tileEntity;
        }
    }

    @Nullable
    static NBTTagCompound tileEntityNbt(World world, BlockPos pos) {
        TileEntity tileEntity = world.getTileEntity(pos);
        return tileEntity == null ? null : tileEntity.writeToNBT(new NBTTagCompound());
    }

    // ------------------------------------------------------------------
    // Storing
    // ------------------------------------------------------------------

    /**
     * Writes an undo point and prunes the oldest beyond {@code undo.maxUndoPoints} and
     * {@code undo.maxUndoMegabytes}. Off the game
     * thread: {@code record} is plain NBT by now.
     *
     * @param meta id, tool, dimension, blocks, from/to and anything else to list it by
     * @return what the prune after it deleted, and whether this point is itself over the size limit
     */
    public static Pruned save(File folder, JsonObject meta, NBTTagCompound record,
                            @Nullable BufferedImage beforeImage, @Nullable BufferedImage afterImage)
        throws IOException {
        if (!folder.isDirectory()) {
            if (!folder.mkdirs()) {
                throw new IOException("could not create " + folder);
            }
            // A new folder holds nothing, whatever an index of an earlier world at this path says.
            forget(folder);
        }
        String id = meta.get("id").getAsString();
        try (OutputStream out = new FileOutputStream(new File(folder, id + ".dat"))) {
            CompressedStreamTools.writeCompressed(record, out);
        }
        if (beforeImage != null) {
            File file = new File(folder, id + "-before.png");
            Files.write(file.toPath(), ScreenshotImages.toPng(beforeImage));
            meta.addProperty("beforeImage", file.toPath().toAbsolutePath().normalize().toString());
        }
        if (afterImage != null) {
            File file = new File(folder, id + "-after.png");
            Files.write(file.toPath(), ScreenshotImages.toPng(afterImage));
            meta.addProperty("afterImage", file.toPath().toAbsolutePath().normalize().toString());
        }
        // The listing file last: an undo point is listed only once everything it names exists.
        Files.write(new File(folder, id + ".json").toPath(),
            Json.write(meta).getBytes(StandardCharsets.UTF_8));
        UndoIndex index = indexOf(folder);
        index.put(new UndoIndex.Entry(Long.parseLong(id.substring(1)), Json.getString(meta, OWNER, ""),
            UndoIndex.clientOf(Json.getString(meta, OWNER_NAME, null), Json.getString(meta, OWNER, ""),
                Json.getString(meta, "by", null)), size(folder, id)));
        return prune(folder, index, new UndoIndex.Limits(McmcpConfig.getMaxUndoPoints(),
            McmcpConfig.getMaxUndoPointsPerClient(), McmcpConfig.getMaxUndoPointsTotal(),
            McmcpConfig.getMaxUndoMegabytes() * 1024L * 1024L));
    }

    /**
     * What one prune deleted (#131). Undo is bounded, and past its bounds history is deleted
     * silently: a 1.7M-cell job once finished with none of its early parts undoable and nothing
     * saying so. This is what lets the write's result say so instead.
     */
    public static final class Pruned {
        /** Points deleted because the folder was over {@code undo.maxUndoMegabytes}. */
        int bySize;
        /** Points deleted past their writer's {@code undo.maxUndoPoints}. */
        int byCount;
        /** Points deleted past {@code undo.maxUndoPointsPerClient} or {@code undo.maxUndoPointsTotal}. */
        int byCeiling;
        /** The newest point's size, and whether it alone is over the size limit. */
        long newestBytes;
        boolean newestOverLimit;

        public int dropped() {
            return bySize + byCount + byCeiling;
        }

        /**
         * One plain sentence for the write's result, or null when there is nothing worth saying.
         * An interactive write hears only that its own point is over the limit: an older point
         * giving way to a newer one is the ring working. A job part also hears of any deletion,
         * since a long job is what pushes out its own first parts.
         */
        @Nullable
        public String note(int maxMegabytes, int keep, boolean job) {
            StringBuilder note = new StringBuilder();
            if (newestOverLimit) {
                note.append("This write's undo point is ").append(megabytes(newestBytes))
                    .append(" MB, over undo.maxUndoMegabytes (").append(maxMegabytes)
                    .append(" MB): it is kept only until the next write, which deletes it. ");
            }
            if (job && bySize > 0) {
                note.append(bySize).append(" older undo point(s) were deleted to stay within undo.maxUndoMegabytes (")
                    .append(maxMegabytes).append(" MB), oldest first, so this job's earliest parts may no longer be undoable. ");
            }
            if (job && byCount > 0) {
                note.append(byCount).append(" older undo point(s) were deleted past undo.maxUndoPoints (")
                    .append(keep).append(" per writer), oldest first. ");
            }
            if (job && byCeiling > 0) {
                note.append(byCeiling).append(" older undo point(s) were deleted past undo.maxUndoPointsPerClient "
                    + "or undo.maxUndoPointsTotal, oldest first. ");
            }
            if (note.length() == 0) {
                return null;
            }
            note.append("To keep undo for writes this large, raise undo.maxUndoMegabytes (0 for no limit)");
            if (job && byCount > 0) {
                note.append(" and undo.maxUndoPoints");
            }
            note.append(" in config/mcmcp.cfg before writing, or write in smaller jobs and check each before the next.");
            return note.toString();
        }

        private static String megabytes(long bytes) {
            return String.valueOf(Math.round(bytes * 10.0D / (1024L * 1024L)) / 10.0D);
        }
    }

    /** Every undo point's listing, newest first. */
    public static List<JsonObject> list(File folder) {
        List<JsonObject> points = new ArrayList<>();
        File[] files = folder.listFiles((directory, name) -> name.endsWith(".json"));
        if (files == null) {
            return points;
        }
        for (File file : files) {
            try {
                JsonElement json = Json.parse(new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8));
                if (json != null && json.isJsonObject()) {
                    points.add(json.getAsJsonObject());
                }
            }
            catch (IOException | RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP skipped an undo point it could not read: " + file, e);
            }
        }
        points.sort((a, b) -> Json.getString(b, "id", "").compareTo(Json.getString(a, "id", "")));
        return points;
    }

    /** One undo point's listing, or null. Ids are checked, so this reads nothing outside the folder. */
    @Nullable
    public static JsonObject find(File folder, String id) {
        if (!isId(id)) {
            return null;
        }
        // The one file, not the folder: with thousands of points, listing them all to find one took
        // seconds (#256).
        File file = new File(folder, id + ".json");
        if (!file.isFile()) {
            return null;
        }
        try {
            JsonElement json = Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            return json != null && json.isJsonObject() ? json.getAsJsonObject() : null;
        }
        catch (IOException | RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP could not read undo point " + file, e);
            return null;
        }
    }

    public static NBTTagCompound read(File folder, String id) throws IOException {
        if (!isId(id)) {
            throw new IOException("not an undo point id: " + id);
        }
        try (InputStream in = new FileInputStream(new File(folder, id + ".dat"))) {
            return CompressedStreamTools.readCompressed(in);
        }
    }

    /** Records in the listing that a point has been restored, and by which new point. */
    public static void markRestored(File folder, String id, String by) throws IOException {
        JsonObject point = find(folder, id);
        if (point == null) {
            return;
        }
        point.addProperty("restoredBy", by);
        Files.write(new File(folder, id + ".json").toPath(),
            Json.write(point).getBytes(StandardCharsets.UTF_8));
    }

    static boolean isId(String id) {
        return id != null && id.matches("u[0-9]{1,19}");
    }

    /** Every file an undo point is made of. */
    private static final String[] SUFFIXES = {".json", ".dat", "-before.png", "-after.png"};

    /** The listing field naming who made a point: a companion player, or the agent that called. */
    public static final String OWNER = "owner";

    /** The listing field naming the client program that made a point, which the per-client ceiling counts by. */
    public static final String OWNER_NAME = "ownerName";

    /** How often a folder's index is checked against the names on disk. */
    private static final long RECONCILE_NANOS = 10L * 60L * 1_000_000_000L;

    /** One index a folder, by its absolute path: a singleplayer client opens many worlds in one run. */
    private static final Map<String, UndoIndex> INDEXES = new HashMap<>();
    private static final Map<String, Long> RECONCILED = new HashMap<>();

    /**
     * The folder's index, read from disk the first time and checked against the folder's file names
     * every ten minutes after: a person may delete points by hand, and a world deleted and made again
     * under the same name has a new, empty folder. The check lists names only; it reads the listing
     * of a point it has not seen and nothing else.
     */
    static UndoIndex indexOf(File folder) {
        String key = indexKey(folder);
        synchronized (INDEXES) {
            UndoIndex index = INDEXES.get(key);
            long now = System.nanoTime();
            Long last = RECONCILED.get(key);
            if (index == null) {
                index = new UndoIndex();
                INDEXES.put(key, index);
                last = null;
            }
            if (last == null || now - last > RECONCILE_NANOS) {
                reconcile(folder, index);
                RECONCILED.put(key, now);
            }
            return index;
        }
    }

    /**
     * Forgets a folder's index, so the next use reads the folder again: for anything that deletes
     * points without going through here, such as storage expiry. Left stale, the index would count
     * bytes that are gone and prune real points to make room for them.
     */
    static void forget(File folder) {
        String key = indexKey(folder);
        synchronized (INDEXES) {
            INDEXES.remove(key);
            RECONCILED.remove(key);
        }
    }

    /** One key a folder however it was named: a world's folder is reached by relative and absolute paths. */
    private static String indexKey(File folder) {
        try {
            return folder.getCanonicalPath();
        }
        catch (IOException e) {
            return folder.getAbsolutePath();
        }
    }

    private static void reconcile(File folder, UndoIndex index) {
        String[] names = folder.list();
        java.util.Set<Long> onDisk = new java.util.HashSet<>();
        if (names != null) {
            for (String name : names) {
                String id = stripSuffix(name, ".json");
                if (isId(id)) {
                    onDisk.add(Long.parseLong(id.substring(1)));
                }
            }
        }
        for (Long known : index.numbers()) {
            if (!onDisk.contains(known)) {
                index.remove(known);
            }
        }
        for (Long number : onDisk) {
            if (!index.contains(number)) {
                String id = "u" + number;
                String[] who = whoMade(folder, id);
                index.put(new UndoIndex.Entry(number, who[0], who[1], size(folder, id)));
            }
        }
    }

    /**
     * Keeps each owner's newest {@code keep} points, and of all those only as many of the newest as
     * fit in {@code maxBytes} (0 for no size limit). The newest point is kept whatever its size:
     * dropping the write that was just made would leave nothing to undo it with.
     *
     * <p>The count is per owner (#95). One ring for the whole server let four agents building at once
     * push each other's points out within minutes: a 25-phase market build had lost its first 20 by
     * the time it finished. Points with no owner, from before owners were recorded, count as one.
     *
     * <p>The size limit is global, and is what bounds a world's folder. A count alone does not: one
     * 32,768-block fill over tile entities can outweigh hundreds of small writes, and an agent
     * building around the clock makes nothing but large writes.
     *
     * <p>This form reads the folder afresh, for a caller that has changed it behind the index's back.
     * A write goes through {@link #save}, which keeps the index and reads nothing.
     */
    static Pruned prune(File folder, int keep, long maxBytes) {
        return prune(folder, new UndoIndex.Limits(keep, 0, 0, maxBytes));
    }

    /** As above, with the per-client and whole-world ceilings (#256). */
    static Pruned prune(File folder, UndoIndex.Limits limits) {
        forget(folder);
        return prune(folder, indexOf(folder), limits);
    }

    private static Pruned prune(File folder, UndoIndex index, UndoIndex.Limits limits) {
        UndoIndex.Plan plan = index.prune(limits);
        for (Long number : plan.delete) {
            delete(folder, "u" + number);
        }
        Pruned pruned = new Pruned();
        pruned.bySize = plan.bySize;
        pruned.byCount = plan.byOwner;
        pruned.byCeiling = plan.byClient + plan.byTotal;
        pruned.newestBytes = plan.newestBytes;
        pruned.newestOverLimit = plan.newestOverLimit;
        return pruned;
    }

    /** {owner, client name} of a point, from its listing; empty strings when it cannot be read. */
    private static String[] whoMade(File folder, String id) {
        try {
            JsonElement json = Json.parse(new String(Files.readAllBytes(new File(folder, id + ".json").toPath()),
                StandardCharsets.UTF_8));
            if (json == null || !json.isJsonObject()) {
                return new String[] {"", ""};
            }
            JsonObject point = json.getAsJsonObject();
            String owner = Json.getString(point, OWNER, "");
            return new String[] {owner, UndoIndex.clientOf(Json.getString(point, OWNER_NAME, null), owner,
                Json.getString(point, "by", null))};
        }
        catch (IOException | RuntimeException e) {
            return new String[] {"", ""};
        }
    }

    /** The bytes one undo point takes, across all its files. */
    private static long size(File folder, String id) {
        long bytes = 0;
        for (String suffix : SUFFIXES) {
            bytes += new File(folder, id + suffix).length();
        }
        return bytes;
    }

    private static void delete(File folder, String id) {
        for (String suffix : SUFFIXES) {
            File file = new File(folder, id + suffix);
            if (file.exists() && !file.delete()) {
                Mcmcp.LOGGER.warn("MCMCP could not delete old undo file " + file);
            }
        }
    }

    private static String stripSuffix(String name, String suffix) {
        return name.endsWith(suffix) ? name.substring(0, name.length() - suffix.length()) : "";
    }

    // ------------------------------------------------------------------
    // Restoring
    // ------------------------------------------------------------------

    /** A stored record's palette as block states. Game thread: it looks blocks up in the registry. */
    public static IBlockState[] resolveStates(NBTTagCompound record) {
        NBTTagList palette = record.getTagList("palette", Constants.NBT.TAG_STRING);
        IBlockState[] states = new IBlockState[palette.tagCount()];
        for (int i = 0; i < states.length; i++) {
            String entry = palette.getStringTagAt(i);
            int hash = entry.lastIndexOf('#');
            Block block = Block.getBlockFromName(hash < 0 ? entry : entry.substring(0, hash));
            int meta = hash < 0 ? 0 : Integer.parseInt(entry.substring(hash + 1));
            // A block whose mod has gone restores as air rather than failing the whole restore.
            states[i] = block == null ? net.minecraft.init.Blocks.AIR.getDefaultState()
                : block.getStateFromMeta(meta);
        }
        return states;
    }

    /** Tile-entity data by record index, from a stored record. */
    public static Map<Integer, NBTTagCompound> tileEntities(NBTTagCompound record) {
        Map<Integer, NBTTagCompound> byIndex = new java.util.HashMap<>();
        NBTTagList list = record.getTagList("tileEntities", Constants.NBT.TAG_COMPOUND);
        for (int i = 0; i < list.tagCount(); i++) {
            NBTTagCompound entry = list.getCompoundTagAt(i);
            byIndex.put(entry.getInteger("i"), entry.getCompoundTag("nbt"));
        }
        return byIndex;
    }

    // ------------------------------------------------------------------
    // Pictures
    // ------------------------------------------------------------------

    /** The area a before/after map covers, or null when the write is too spread out to draw. */
    @Nullable
    public static int[] imageArea(int minX, int minZ, int maxX, int maxZ) {
        // In long (#219): in int a box across most of the range wraps to a small or negative span,
        // which passed the check below and went on to be drawn. An empty or inverted box draws nothing.
        long spanX = (long) maxX - minX + 1L;
        long spanZ = (long) maxZ - minZ + 1L;
        if (spanX < 1L || spanZ < 1L || spanX > MAX_IMAGE_COLUMNS || spanZ > MAX_IMAGE_COLUMNS) {
            return null;
        }
        int width = (int) spanX;
        int depth = (int) spanZ;
        // A margin of a few blocks, so a small build is seen in its surroundings.
        int margin = Math.max(2, Math.max(width, depth) / 8);
        return new int[] {minX - margin, minZ - margin, maxX + margin, maxZ + margin};
    }

    /** Draws a top-down map of an area. Game thread: it samples the world. */
    public static BufferedImage drawArea(World world, int[] area) {
        int width = area[2] - area[0] + 1;
        int depth = area[3] - area[1] + 1;
        int scale = Math.max(1, (int) Math.ceil(Math.max(width, depth) / (double) IMAGE_EDGE));
        int pixelsX = (width + scale - 1) / scale;
        int pixelsZ = (depth + scale - 1) / scale;
        int cell = Math.max(1, IMAGE_EDGE / Math.max(pixelsX, pixelsZ));
        MapImage.Columns columns = new MapImage.Columns(pixelsX, pixelsZ);
        MapSampler sampler = new MapSampler(area[0], area[1], scale, WorldHeight.of(world).max,
            BlockPatterns.of(Collections.<String>emptyList()));
        sampler.sampleRows(world, columns, 0, pixelsZ);
        return MapImage.render(columns, area[0], area[1], scale, cell, 0, null, null);
    }

    /** The listing fields every undo point has. */
    public static JsonObject meta(String id, String tool, int dimension, int blocks,
                                  @Nullable JsonObject bounds) {
        JsonObject meta = new JsonObject();
        meta.addProperty("id", id);
        meta.addProperty("tool", tool);
        meta.addProperty("at", System.currentTimeMillis());
        meta.addProperty("dimension", dimension);
        meta.addProperty("blocks", blocks);
        if (bounds != null) {
            meta.add("from", bounds.get("from"));
            meta.add("to", bounds.get("to"));
        }
        return meta;
    }
}
