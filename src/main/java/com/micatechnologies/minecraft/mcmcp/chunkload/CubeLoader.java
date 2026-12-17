package com.micatechnologies.minecraft.mcmcp.chunkload;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.tools.WorldHeight;
import java.lang.reflect.Method;
import javax.annotation.Nullable;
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
     * {@code ICubeProviderServer.isCubeGenerated}, which reads the save's index and never loads or
     * generates. Null where that cannot be asked. Lets a refusal tell a cube never generated (which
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
            return (Boolean) generated.invoke(cache, cubeX, cubeY, cubeZ);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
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
