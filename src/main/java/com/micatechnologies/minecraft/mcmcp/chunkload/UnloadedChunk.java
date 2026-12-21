package com.micatechnologies.minecraft.mcmcp.chunkload;

import javax.annotation.Nullable;

/**
 * Why a use or write could not reach a chunk, and what to do about it (#257).
 *
 * <p>A chunk that is not loaded is one of two different things. One that exists on disk is loaded by
 * {@code load: true} or a hold. One that was never generated is not: MCMCP never generates on a load,
 * so {@code load: true} leaves it as it is and the cell stays out of reach. Both used to be refused as
 * "unloaded, pass load: true", which for the second is advice to do the thing that just failed: a
 * builder laying parts one chunk past a player's view distance got that answer for every click.
 *
 * <p>Pure: no Minecraft class.
 */
public final class UnloadedChunk {

    /** How a cube comes to be: server_pregen_chunks makes only the columns, which hold no blocks. */
    private static final String CUBIC_GENERATE = "Cubic Chunks generates it when a player comes near "
        + "(server_pregen_chunks makes columns, not cubes)";

    private UnloadedChunk() {
    }

    /**
     * The refusal code of a use.
     *
     * @param generated whether the chunk exists, in memory or on disk
     * @param neighbour whether it is the chunk the clicked face opens onto, not the clicked block's
     */
    public static String code(boolean generated, boolean neighbour) {
        if (generated) {
            return neighbour ? "unloadedNeighbour" : "unloaded";
        }
        return neighbour ? "ungeneratedNeighbour" : "ungenerated";
    }

    /** Whether a refusal code is one of {@link #code}'s for a chunk never generated. */
    public static boolean isUngenerated(String code) {
        return "ungenerated".equals(code) || "ungeneratedNeighbour".equals(code);
    }

    /**
     * What to do about one chunk, in a sentence or two.
     *
     * @param chunk     the chunk as {@code ChunkKeys.describe} names it
     * @param loadAsked whether the call passed {@code load: true}
     */
    public static String advice(String chunk, boolean generated, boolean loadAsked) {
        return advice(chunk, generated, loadAsked, null);
    }

    /**
     * As above, for a cell of a Cubic Chunks world, where a chunk that exists can lack the cube (#261).
     *
     * @param cubeY the cell's cube, {@code y >> 4}; null in a world that is not cubic
     */
    public static String advice(String chunk, boolean generated, boolean loadAsked, @Nullable Integer cubeY) {
        if (cubeY != null) {
            String cube = "The cube of chunk " + chunk + " from y " + (cubeY << 4) + " to " + ((cubeY << 4) + 15);
            if (!generated) {
                return cube + " has never been generated, and load: true and holds never generate. "
                    + CUBIC_GENERATE + ", then try again.";
            }
            return cube + " is not loaded" + (loadAsked ? " although load: true was passed: it unloaded while the "
                + "call ran. Hold the area with server_keep_loaded, giving y and toY, and try again."
                : ". Pass load: true, or hold the area with server_keep_loaded, giving y and toY.");
        }
        if (!generated) {
            return "Chunk " + chunk + " has never been generated, and load: true and holds never generate. "
                + "Generate it with server_pregen_chunks, or bring a player within view distance of it, then "
                + "try again.";
        }
        if (loadAsked) {
            return "Chunk " + chunk + " exists but is not loaded although load: true was passed: it unloaded "
                + "while the call ran. Hold the area with server_keep_loaded and try again.";
        }
        return "Chunk " + chunk + " is not loaded. Pass load: true, or hold the area with server_keep_loaded.";
    }

    /**
     * One hint for a whole batch, said once rather than on each of a thousand uses.
     *
     * @param unloaded    uses refused for a chunk that exists and is not loaded
     * @param ungenerated uses refused for a chunk never generated
     * @return the hint, or null when no use was refused for its chunk
     */
    public static String batchHint(int unloaded, int ungenerated, boolean loadAsked) {
        return batchHint(unloaded, ungenerated, loadAsked, false);
    }

    /** As above; {@code cubic} for a Cubic Chunks world, whose cubes no tool generates (#261). */
    public static String batchHint(int unloaded, int ungenerated, boolean loadAsked, boolean cubic) {
        if (unloaded == 0 && ungenerated == 0) {
            return null;
        }
        StringBuilder hint = new StringBuilder("Nothing was clicked for the uses refused here. ");
        if (ungenerated > 0) {
            hint.append(ungenerated).append(" use(s) are 'ungenerated' or 'ungeneratedNeighbour': the chunk "
                + "named (the clicked block's, or the one its clicked face opens onto) has never been "
                + "generated" + (cubic ? " at that y" : "") + ", and load: true and holds never generate. "
                + (cubic ? CUBIC_GENERATE + "; then run those uses again. "
                    : "Generate those chunks with server_pregen_chunks, or bring a player within view distance, "
                        + "then run those uses again. "));
        }
        if (unloaded > 0) {
            hint.append(unloaded).append(" use(s) are 'unloaded' or 'unloadedNeighbour': the chunk named exists "
                + "but is not loaded. ").append(loadAsked
                ? "load: true was passed, so it unloaded while the call ran: hold the area with "
                    + "server_keep_loaded and run those uses again."
                : "Pass load: true, or hold the area with server_keep_loaded, and run those uses again.");
        }
        return hint.toString().trim();
    }
}
