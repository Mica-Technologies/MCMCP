package com.micatechnologies.minecraft.mcmcp.tools;

import com.micatechnologies.minecraft.mcmcp.regions.YRange;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/**
 * How tall a world is, and where its blocks are kept, for worlds that are not vanilla's 0-255 (#248).
 *
 * <p>Cubic Chunks mixes {@code ICubicWorld} into {@code World}: a cubic world runs from
 * {@code getMinHeight()} to {@code getMaxHeight() - 1}, and keeps its blocks in 16-cubed cubes rather
 * than in a chunk's sixteen sections. Its chunk's {@code getBlockStorageArray()} is left empty, so a
 * reader walking sections there counted nothing and said so without an error. {@link #section} hands
 * back the storage for any section y, from the cube in a cubic world and from the chunk otherwise, so
 * the same loop reads both.
 *
 * <p>The Cubic Chunks API is reached by reflection, by its interfaces' own names (a mod's interface
 * keeps its names in a released jar, unlike a vanilla method), so MCMCP needs nothing of it to build
 * or to run without it. Every lookup falls back to vanilla's behaviour.
 *
 * <p>Ranges are also kept per loaded world, filled when it loads, so that a call can check its y
 * against the world's height before it reaches the game thread ({@link #server}).
 */
public final class WorldHeight {

    private static final String CUBIC_WORLD = "io.github.opencubicchunks.cubicchunks.api.world.ICubicWorld";

    /** The range of each loaded world, by side and dimension. */
    private static final Map<String, YRange> LOADED = new ConcurrentHashMap<>();

    @Nullable
    private static final Class<?> CUBIC_WORLD_CLASS;
    @Nullable
    private static final Method IS_CUBIC_WORLD;
    @Nullable
    private static final Method MIN_HEIGHT;
    @Nullable
    private static final Method MAX_HEIGHT;
    @Nullable
    private static final Method CUBE_CACHE;
    @Nullable
    private static volatile Method loadedCube;
    @Nullable
    private static volatile Method cubeStorage;
    @Nullable
    private static volatile Method cubeY;
    @Nullable
    private static volatile Method loadedCubes;

    static {
        Class<?> cubicWorld = null;
        Method isCubic = null;
        Method min = null;
        Method max = null;
        Method cache = null;
        try {
            cubicWorld = Class.forName(CUBIC_WORLD, false, WorldHeight.class.getClassLoader());
            isCubic = cubicWorld.getMethod("isCubicWorld");
            min = cubicWorld.getMethod("getMinHeight");
            max = cubicWorld.getMethod("getMaxHeight");
            cache = cubicWorld.getMethod("getCubeCache");
        }
        catch (ReflectiveOperationException | LinkageError absent) {
            cubicWorld = null;
        }
        CUBIC_WORLD_CLASS = cubicWorld;
        IS_CUBIC_WORLD = isCubic;
        MIN_HEIGHT = min;
        MAX_HEIGHT = max;
        CUBE_CACHE = cache;
    }

    private WorldHeight() {
    }

    /** Keeps {@link #server} and {@link #client} current as worlds load and unload. */
    public static void register() {
        MinecraftForge.EVENT_BUS.register(new Events());
    }

    /** Whether Cubic Chunks is installed at all. */
    public static boolean cubicChunksInstalled() {
        return CUBIC_WORLD_CLASS != null;
    }

    /** Whether {@code world} keeps its blocks in cubes. */
    public static boolean isCubic(@Nullable World world) {
        if (world == null || CUBIC_WORLD_CLASS == null || !CUBIC_WORLD_CLASS.isInstance(world)) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(IS_CUBIC_WORLD.invoke(world));
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** The y {@code world}'s blocks can have. */
    public static YRange of(@Nullable World world) {
        if (world == null) {
            return YRange.VANILLA;
        }
        YRange range = compute(world);
        LOADED.put(key(world), range);
        return range;
    }

    private static YRange compute(World world) {
        if (isCubic(world)) {
            try {
                int min = ((Number) MIN_HEIGHT.invoke(world)).intValue();
                // Cubic Chunks' top is the block above the highest, as vanilla's 256 is.
                int top = ((Number) MAX_HEIGHT.invoke(world)).intValue();
                if (top > min) {
                    return new YRange(min, top - 1);
                }
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                // Fall through to the world's own height.
            }
        }
        int height = world.getHeight();
        return height == 256 || height <= 0 ? YRange.VANILLA : new YRange(0, height - 1);
    }

    /**
     * The range of the server's world {@code dimension}, as it was when it loaded; vanilla's for one
     * not loaded. Safe off the game thread, for a check made before a call queues.
     */
    public static YRange server(int dimension) {
        YRange range = LOADED.get("server/" + dimension);
        return range == null ? YRange.VANILLA : range;
    }

    /**
     * The widest range of the server's loaded worlds, for a check that knows no dimension: where a
     * command's player may stand. Vanilla's when every loaded world is vanilla.
     */
    public static YRange tallestServer() {
        int min = YRange.VANILLA.min;
        int max = YRange.VANILLA.max;
        for (Map.Entry<String, YRange> entry : LOADED.entrySet()) {
            if (entry.getKey().startsWith("server/")) {
                min = Math.min(min, entry.getValue().min);
                max = Math.max(max, entry.getValue().max);
            }
        }
        return min == YRange.VANILLA.min && max == YRange.VANILLA.max ? YRange.VANILLA : new YRange(min, max);
    }

    /** As {@link #server}, for the client's world. */
    public static YRange client() {
        YRange range = LOADED.get("client");
        return range == null ? YRange.VANILLA : range;
    }

    private static String key(World world) {
        return world.isRemote ? "client" : "server/" + world.provider.getDimension();
    }

    /**
     * The blocks of {@code chunk}'s section {@code sectionY} ({@code y >> 4}), or null when it holds
     * none or is not loaded: in a cubic world the loaded cube's, otherwise the chunk's own. Never loads
     * or generates a cube. Game thread only.
     */
    @Nullable
    public static ExtendedBlockStorage section(World world, Chunk chunk, int sectionY) {
        if (isCubic(world)) {
            Object cube = loadedCube(world, chunk.x, sectionY, chunk.z);
            if (cube == null) {
                return null;
            }
            try {
                Method storage = cubeStorage;
                if (storage == null) {
                    // On the interface: the cube's own class need not be public.
                    storage = apiMethod("ICube", cube.getClass(), "getStorage");
                    cubeStorage = storage;
                }
                ExtendedBlockStorage blocks = (ExtendedBlockStorage) storage.invoke(cube);
                return blocks == Chunk.NULL_BLOCK_STORAGE ? null : blocks;
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
        if (sectionY < 0 || sectionY >= 16) {
            return null;
        }
        ExtendedBlockStorage blocks = chunk.getBlockStorageArray()[sectionY];
        return blocks == Chunk.NULL_BLOCK_STORAGE ? null : blocks;
    }

    /** The last cube {@link #loadedState} looked up, per thread: a column walk asks for one cube many times. */
    private static final ThreadLocal<Object[]> LAST_CUBE = ThreadLocal.withInitial(() -> new Object[3]);

    private static final Object NOT_LOADED = new Object();

    /**
     * The block at {@code x, y, z} of {@code chunk} in a cubic world if its cube is loaded, air for an
     * empty loaded cube, and null when the cube is not loaded. Never loads or generates one: in a cubic
     * world {@code chunk.getBlockState} does both (#248). For a world that is not cubic, callers read the
     * chunk as they always have; this is for the cubic branch only. Game thread only.
     */
    @Nullable
    public static net.minecraft.block.state.IBlockState loadedState(World world, Chunk chunk, int x, int y, int z) {
        Object[] last = LAST_CUBE.get();
        long key = (((long) chunk.x & 0x3FFFFFL) << 42) | (((long) (y >> 4) & 0xFFFFFL) << 22) | ((long) chunk.z & 0x3FFFFFL);
        Object blocks;
        if (last[0] == world && last[1] instanceof Long && (Long) last[1] == key) {
            blocks = last[2];
        }
        else {
            blocks = sectionLoaded(world, chunk.x, y >> 4, chunk.z) ? section(world, chunk, y >> 4) : NOT_LOADED;
            last[0] = world;
            last[1] = key;
            last[2] = blocks;
        }
        if (blocks == NOT_LOADED) {
            return null;
        }
        return blocks == null ? net.minecraft.init.Blocks.AIR.getDefaultState()
            : ((ExtendedBlockStorage) blocks).get(x & 15, y & 15, z & 15);
    }

    /**
     * For a walk down a cubic column that met an unloaded cube in section {@code sectionY}: the y one
     * above the top of the highest loaded section below it (so that the walk's own {@code y--} lands on
     * that top), or {@code minSectionY << 4} when no loaded section is left from {@code minSectionY} up.
     */
    public static int loadedSectionBelow(World world, Chunk chunk, int sectionY, int minSectionY) {
        final int[] highest = {Integer.MIN_VALUE};
        forEachSection(world, chunk, minSectionY, sectionY - 1, (found, blocks) -> highest[0] = Math.max(highest[0], found));
        return highest[0] == Integer.MIN_VALUE ? minSectionY << 4 : (highest[0] << 4) + 16;
    }

    /** Forgets {@link #loadedState}'s cube, at the end of a game-thread slice: cubes load and unload between. */
    public static void forgetCube() {
        Object[] last = LAST_CUBE.get();
        last[0] = null;
        last[1] = null;
        last[2] = null;
    }

    /** What {@link #forEachSection} hands each section to. */
    public interface SectionVisitor {
        /**
         * @param sectionY the section's {@code y >> 4}
         * @param blocks   its blocks, or null when it holds none (all air)
         */
        void visit(int sectionY, @Nullable ExtendedBlockStorage blocks);
    }

    /**
     * Hands {@code visitor} every readable section of {@code chunk} from {@code minSectionY} to
     * {@code maxSectionY}, bottom up: in a vanilla world each of its sixteen in that range, empty or not;
     * in a cubic world each loaded cube, so a range of the whole world's height costs only what is
     * loaded. A section not handed over was not read, and must not be counted as air. Never loads or
     * generates anything. Game thread only.
     *
     * @return how many sections were handed over
     */
    public static int forEachSection(World world, Chunk chunk, int minSectionY, int maxSectionY,
                                     SectionVisitor visitor) {
        if (maxSectionY < minSectionY) {
            return 0;
        }
        if (!isCubic(world)) {
            int visited = 0;
            ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
            for (int sectionY = Math.max(0, minSectionY); sectionY <= Math.min(15, maxSectionY); sectionY++) {
                ExtendedBlockStorage blocks = sections[sectionY];
                visitor.visit(sectionY, blocks == Chunk.NULL_BLOCK_STORAGE ? null : blocks);
                visited++;
            }
            return visited;
        }
        Iterable<?> cubes;
        try {
            Method method = loadedCubes;
            if (method == null) {
                method = apiMethod("IColumn", chunk.getClass(), "getLoadedCubes", int.class, int.class);
                loadedCubes = method;
            }
            cubes = (Iterable<?>) method.invoke(chunk, minSectionY, maxSectionY);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return 0;
        }
        if (cubes == null) {
            return 0;
        }
        // Sorted: the column's own order is bottom up, but nothing promises it of every implementation.
        java.util.TreeMap<Integer, ExtendedBlockStorage> found = new java.util.TreeMap<>();
        java.util.Set<Integer> empty = new java.util.HashSet<>();
        for (Object cube : cubes) {
            try {
                Method y = cubeY;
                if (y == null) {
                    y = apiMethod("ICube", cube.getClass(), "getY");
                    cubeY = y;
                }
                Method storage = cubeStorage;
                if (storage == null) {
                    storage = apiMethod("ICube", cube.getClass(), "getStorage");
                    cubeStorage = storage;
                }
                int sectionY = ((Number) y.invoke(cube)).intValue();
                if (sectionY < minSectionY || sectionY > maxSectionY) {
                    continue;
                }
                ExtendedBlockStorage blocks = (ExtendedBlockStorage) storage.invoke(cube);
                if (blocks == null || blocks == Chunk.NULL_BLOCK_STORAGE) {
                    empty.add(sectionY);
                }
                else {
                    found.put(sectionY, blocks);
                }
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                // A cube that cannot be read is not handed over, so it is not counted as air either.
            }
        }
        java.util.TreeSet<Integer> order = new java.util.TreeSet<>(found.keySet());
        order.addAll(empty);
        for (int sectionY : order) {
            visitor.visit(sectionY, found.get(sectionY));
        }
        return order.size();
    }

    /**
     * The lowest section from {@code fromSectionY} to {@code toSectionY} that is loaded and holds a
     * block that is not air, or {@link Integer#MAX_VALUE} when there is none. Game thread only.
     */
    public static int nextSectionWithBlocks(World world, Chunk chunk, int fromSectionY, int toSectionY) {
        final int[] next = {Integer.MAX_VALUE};
        forEachSection(world, chunk, fromSectionY, toSectionY, (sectionY, blocks) -> {
            if (blocks != null && !blocks.isEmpty() && sectionY < next[0]) {
                next[0] = sectionY;
            }
        });
        return next[0];
    }

    /**
     * Whether the cube holding section {@code sectionY} of chunk {@code chunkX, chunkZ} is loaded, in a
     * cubic world; in any other, whether the y is in the world, the chunk being the caller's to check.
     */
    public static boolean sectionLoaded(World world, int chunkX, int sectionY, int chunkZ) {
        if (isCubic(world)) {
            return loadedCube(world, chunkX, sectionY, chunkZ) != null;
        }
        return sectionY >= 0 && sectionY < 16;
    }

    @Nullable
    private static Object loadedCube(World world, int cubeX, int cubeY, int cubeZ) {
        try {
            Object cache = CUBE_CACHE.invoke(world);
            if (cache == null) {
                return null;
            }
            Method lookup = loadedCube;
            if (lookup == null) {
                lookup = apiMethod("ICubeProvider", cache.getClass(), "getLoadedCube", int.class, int.class, int.class);
                loadedCube = lookup;
            }
            return lookup.invoke(cache, cubeX, cubeY, cubeZ);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /**
     * A method of one of the Cubic Chunks API's interfaces, looked up on the interface so that it can be
     * called whatever class implements it, or on {@code implementation} if the interface is not found.
     */
    private static Method apiMethod(String apiInterface, Class<?> implementation, String name, Class<?>... parameters)
        throws NoSuchMethodException {
        try {
            return Class.forName("io.github.opencubicchunks.cubicchunks.api.world." + apiInterface, false,
                WorldHeight.class.getClassLoader()).getMethod(name, parameters);
        }
        catch (ClassNotFoundException e) {
            return implementation.getMethod(name, parameters);
        }
    }

    /** Forge's events that keep the ranges current. */
    public static final class Events {

        @SubscribeEvent
        public void onWorldLoad(WorldEvent.Load event) {
            of(event.getWorld());
        }

        @SubscribeEvent
        public void onWorldUnload(WorldEvent.Unload event) {
            LOADED.remove(key(event.getWorld()));
        }
    }
}
