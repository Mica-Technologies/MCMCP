package com.micatechnologies.minecraft.mcmcp.client;

/**
 * Whether the renderer's chunk grid has followed the view to a place (#242). No Minecraft class, so it
 * is unit-tested on its own.
 *
 * <p>{@code ViewFrustum.updateChunkPositions(viewX, viewZ)} lays its sections out in a window
 * {@code (2r + 1) * 16} blocks wide round {@code floor(view) - 8}, so the middle of the sections' span
 * sits within a chunk of the view once the grid has moved there, and a long way off before it has.
 */
final class GridCentre {

    /** How far the grid's middle may lie from the place and still count as centred there, in blocks. */
    static final int TOLERANCE_BLOCKS = 32;

    private GridCentre() {
    }

    /**
     * @param minOrigin the lowest section origin on one axis ({@code RenderChunk.getPosition})
     * @param maxOrigin the highest
     * @param centre    the block coordinate on that axis the grid should be centred on
     */
    static boolean centredOn(int minOrigin, int maxOrigin, int centre) {
        if (minOrigin > maxOrigin) {
            return false;
        }
        long middle = ((long) minOrigin + (long) maxOrigin + 16L) / 2L;
        return Math.abs(middle - centre) <= TOLERANCE_BLOCKS;
    }
}
