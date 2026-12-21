package com.micatechnologies.minecraft.mcmcp.chunkload;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.tools.WorldHeight;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import javax.annotation.Nullable;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;

/**
 * Loads a saved cube of a Cubic Chunks world from disk, and never generates one (#252). The thin half of
 * {@link CubeRequest}; the governor calls it, on the server thread, for a column it has loaded and
 * forced.
 *
 * <p>Reached by reflection on the Cubic Chunks API's interfaces, by their own names, as
 * {@link WorldHeight} reaches {@code ICubicWorld}: MCMCP needs nothing of Cubic Chunks to build or to run
 * without it. The lookups are made the first time a cubic world asks, in {@link Api}, so a world that is
 * not cubic never pays for them.
 *
 * <ul>
 *   <li>{@code ICubicWorld.getCubeCache()} is the world's {@code ICubeProvider}; on a server it is
 *       {@code CubeProviderServer}, which is also an {@code ICubeProviderServer}.</li>
 *   <li>{@code ICubeProvider.getLoadedCube(int, int, int)} answers from memory only.</li>
 *   <li>{@code ICubeProviderServer.getCube(int, int, int, ICubeProviderServer.Requirement)} with
 *       {@code Requirement.LOAD} reads the cube from the save and returns null when it is not there. It
 *       never generates: {@code CubeProviderServer.postCubeLoadAttempt} returns at once for LOAD. It loads
 *       a column that is not loaded with LOAD too, which is why the governor only asks once the column is
 *       in memory.</li>
 * </ul>
 *
 * <p>Keeping a loaded cube is the column's business: {@code CubeProviderServer.tryUnloadCube} leaves
 * every cube of a column Forge force-loads, and the governor forces every column it holds. Once the last
 * hold of a column ends and it is unforced, Cubic Chunks' own collector ({@code ChunkGc}, every
 * {@code chunkGCInterval} ticks, 200 by default) unloads its cubes that no player or ticket keeps. MCMCP
 * never unloads a cube itself: there is no call for one cube, and {@code ICubicWorldServer.unloadOldCubes}
 * is the whole world's.
 */
public final class CubeLoader {

    /** What one load came to. */
    public enum Result {
        /** It was in memory already; nothing was read. */
        ALREADY_LOADED,
        /** Read from the save. */
        LOADED,
        /** Not in the save, so not loaded: never generated. */
        NOT_SAVED,
        /** Cubic Chunks failed to read it, or the API could not be reached. */
        FAILED
    }

    private CubeLoader() {
    }

    /** Whether cube {@code cubeY} of column {@code cubeX, cubeZ} is in memory. Server thread. */
    public static boolean isLoaded(WorldServer world, int cubeX, int cubeY, int cubeZ) {
        Api api = Api.get();
        if (api == null) {
            return false;
        }
        try {
            Object cache = api.cubeCache.invoke(world);
            return cache != null && api.loadedCube.invoke(cache, cubeX, cubeY, cubeZ) != null;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Loads cube {@code cubeY} of column {@code cubeX, cubeZ} from the save if it is there and not loaded.
     * Never generates. Server thread; never throws.
     */
    public static Result load(WorldServer world, int cubeX, int cubeY, int cubeZ) {
        Api api = Api.get();
        if (api == null) {
            return Result.FAILED;
        }
        try {
            Object cache = api.cubeCache.invoke(world);
            if (cache == null || !api.serverProvider.isInstance(cache)) {
                return Result.FAILED;
            }
            if (api.loadedCube.invoke(cache, cubeX, cubeY, cubeZ) != null) {
                return Result.ALREADY_LOADED;
            }
            Object cube = api.getCube.invoke(cache, cubeX, cubeY, cubeZ, api.load);
            // Asked of the cache again rather than trusting the return: for an empty column Cubic Chunks
            // hands back a blank stand-in cube that is never in the cache, and that is no saved cube.
            if (cube != null && api.loadedCube.invoke(cache, cubeX, cubeY, cubeZ) != null) {
                return Result.LOADED;
            }
            return Result.NOT_SAVED;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            warnOnce(e);
            return Result.FAILED;
        }
    }

    /**
     * Whether cube {@code cubeY} of column {@code cubeX, cubeZ} exists, in memory or in the save:
     * {@code ICubeProviderServer.isCubeGenerated}, and where that says no, {@link SaveProbe}, since it
     * says no for a cube whose region file is not open yet (#261). Never loads or generates. Null where that cannot be asked. Lets a refusal tell a cube never generated (which
     * load: true cannot help) from one merely unloaded, where the column alone would say "generated".
     * Server thread; never throws.
     */
    @Nullable
    public static Boolean isSaved(WorldServer world, int cubeX, int cubeY, int cubeZ) {
        Api api = Api.get();
        Method generated = Generated.METHOD;
        if (api == null || generated == null) {
            return null;
        }
        try {
            Object cache = api.cubeCache.invoke(world);
            if (cache == null || !api.serverProvider.isInstance(cache)) {
                return null;
            }
            if (Boolean.TRUE.equals(generated.invoke(cache, cubeX, cubeY, cubeZ))) {
                return true;
            }
            return SaveProbe.cube(world, cache, cubeX, cubeY, cubeZ);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether column {@code chunkX, chunkZ} of a cubic world exists, in memory or in the save (#261), or
     * null where that cannot be told: then only loading it will. Never loads or generates. Server thread;
     * never throws.
     */
    @Nullable
    public static Boolean columnSaved(WorldServer world, int chunkX, int chunkZ) {
        if (world.getChunkProvider().isChunkGeneratedAt(chunkX, chunkZ)) {
            return true;
        }
        Api api = Api.get();
        if (api == null) {
            return null;
        }
        try {
            Object cache = api.cubeCache.invoke(world);
            return cache == null ? null : SaveProbe.column(world, cache, chunkX, chunkZ);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether a chunk exists, in memory or on disk, in any world: vanilla's own answer where the world is
     * not cubic, {@link #columnSaved}'s where it is, and Cubic Chunks' own (which can be no for a saved
     * column) where that cannot tell. Reads at most a region file's header, or one column's data to open
     * its region; loads and generates nothing. Server thread.
     */
    public static boolean columnExists(WorldServer world, int chunkX, int chunkZ) {
        if (!WorldHeight.isCubic(world)) {
            return world.getChunkProvider().isChunkGeneratedAt(chunkX, chunkZ);
        }
        return Boolean.TRUE.equals(columnSaved(world, chunkX, chunkZ));
    }

    /**
     * Asks the save itself, for a column or cube Cubic Chunks says is not in it (#261).
     *
     * <p>Its {@code columnExists} and {@code cubeExists} answer from region files already open. For one not
     * open yet, regionlib looks for the file under a path with the file's name in it twice, never finds it,
     * and says no: after a restart every saved column read as never generated. A read opens the file, and
     * the answers are right from then on. So: no region file, not saved; a file, read the entry. That
     * read happens once a region, since after it a saved entry is found by {@code columnExists}; for an
     * entry the file lacks it is a look at the file's header.
     *
     * <p>The file is looked for first because a read creates it. Where the save has no
     * {@code region2d} or {@code region3d} folder it is some other storage format, and the answer is null.
     */
    private static final class SaveProbe {

        /** How long a file found missing or present is taken to stay so. */
        private static final long REMEMBER_NANOS = 1_000_000_000L;
        private static final int REMEMBERED = 4096;

        private static final Map<String, Boolean> FILES = new HashMap<>();
        private static long filesSince;

        /** {@code getCubeIO} and {@code getStorage}, by the classes they were found on. */
        @Nullable
        private static Method cubeIo;
        @Nullable
        private static Method storageOf;
        @Nullable
        private static Method readColumn;
        @Nullable
        private static Method readCube;
        @Nullable
        private static Constructor<?> cubePos;

        @Nullable
        static Boolean column(WorldServer world, Object cache, int x, int z) throws ReflectiveOperationException {
            Boolean file = hasFile(world, "region2d", (x >> 5) + "." + (z >> 5) + ".2dr");
            if (file == null || !file) {
                return file;
            }
            Object storage = storage(cache);
            return readColumn.invoke(storage, new ChunkPos(x, z)) != null;
        }

        @Nullable
        static Boolean cube(WorldServer world, Object cache, int x, int y, int z) throws ReflectiveOperationException {
            Boolean file = hasFile(world, "region3d", (x >> 4) + "." + (y >> 4) + "." + (z >> 4) + ".3dr");
            if (file == null || !file) {
                return file;
            }
            Object storage = storage(cache);
            return readCube.invoke(storage, cubePos.newInstance(x, y, z)) != null;
        }

        /** The provider's {@code ICubicStorage}. */
        private static Object storage(Object cache) throws ReflectiveOperationException {
            if (cubePos == null) {
                ClassLoader loader = CubeLoader.class.getClassLoader();
                Class<?> storage = Class.forName(Api.PACKAGE + "storage.ICubicStorage", false, loader);
                Class<?> pos = Class.forName("io.github.opencubicchunks.cubicchunks.api.util.CubePos", false, loader);
                cubeIo = cache.getClass().getMethod("getCubeIO");
                storageOf = cubeIo.invoke(cache).getClass().getMethod("getStorage");
                readColumn = storage.getMethod("readColumn", ChunkPos.class);
                readCube = storage.getMethod("readCube", pos);
                cubePos = pos.getConstructor(int.class, int.class, int.class);
            }
            return storageOf.invoke(cubeIo.invoke(cache));
        }

        /** Whether the dimension's save has region file {@code name}; null when it has no such folder. */
        @Nullable
        private static Boolean hasFile(WorldServer world, String folder, String name) {
            File save = world.getSaveHandler().getWorldDirectory();
            String dimension = world.provider.getSaveFolder();
            File regions = new File(dimension == null ? save : new File(save, dimension), folder);
            long now = System.nanoTime();
            if (now - filesSince > REMEMBER_NANOS || FILES.size() > REMEMBERED) {
                FILES.clear();
                filesSince = now;
            }
            if (!FILES.computeIfAbsent(regions.getPath(), path -> regions.isDirectory())) {
                return null;
            }
            File region = new File(regions, name);
            return FILES.computeIfAbsent(region.getPath(), path -> region.exists());
        }
    }

    /** {@code ICubeProviderServer.isCubeGenerated}, looked up apart so its absence costs loading nothing. */
    private static final class Generated {

        @Nullable
        static final Method METHOD = lookUp();

        @Nullable
        private static Method lookUp() {
            Api api = Api.get();
            if (api == null) {
                return null;
            }
            try {
                return api.serverProvider.getMethod("isCubeGenerated", int.class, int.class, int.class);
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                return null;
            }
        }
    }

    private static volatile boolean warned;

    private static void warnOnce(Throwable failure) {
        if (!warned) {
            warned = true;
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            Mcmcp.LOGGER.warn("MCMCP could not load a Cubic Chunks cube; such cubes are reported and left "
                + "unloaded. " + cause);
        }
    }

    /** The reflective handles, looked up once, the first time a cubic world asks. */
    private static final class Api {

        private static final String PACKAGE = "io.github.opencubicchunks.cubicchunks.api.world.";

        @Nullable
        private static final Api INSTANCE = lookUp();

        final Method cubeCache;
        final Method loadedCube;
        final Method getCube;
        final Class<?> serverProvider;
        final Object load;

        private Api(Method cubeCache, Method loadedCube, Method getCube, Class<?> serverProvider, Object load) {
            this.cubeCache = cubeCache;
            this.loadedCube = loadedCube;
            this.getCube = getCube;
            this.serverProvider = serverProvider;
            this.load = load;
        }

        @Nullable
        static Api get() {
            return INSTANCE;
        }

        @Nullable
        private static Api lookUp() {
            if (!WorldHeight.cubicChunksInstalled()) {
                return null;
            }
            try {
                ClassLoader loader = CubeLoader.class.getClassLoader();
                Class<?> world = Class.forName(PACKAGE + "ICubicWorld", false, loader);
                Class<?> provider = Class.forName(PACKAGE + "ICubeProvider", false, loader);
                Class<?> server = Class.forName(PACKAGE + "ICubeProviderServer", false, loader);
                Class<?> requirement = Class.forName(PACKAGE + "ICubeProviderServer$Requirement", false, loader);
                Object load = null;
                for (Object constant : requirement.getEnumConstants()) {
                    if ("LOAD".equals(((Enum<?>) constant).name())) {
                        load = constant;
                    }
                }
                if (load == null) {
                    throw new NoSuchFieldException("ICubeProviderServer.Requirement.LOAD");
                }
                return new Api(world.getMethod("getCubeCache"),
                    provider.getMethod("getLoadedCube", int.class, int.class, int.class),
                    server.getMethod("getCube", int.class, int.class, int.class, requirement), server, load);
            }
            catch (ReflectiveOperationException | LinkageError | RuntimeException absent) {
                Mcmcp.LOGGER.warn("MCMCP found Cubic Chunks but not the API it loads cubes with; load: true "
                    + "will load no cubes. " + absent);
                return null;
            }
        }
    }
}
