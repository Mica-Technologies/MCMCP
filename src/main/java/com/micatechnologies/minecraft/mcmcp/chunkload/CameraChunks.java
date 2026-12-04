package com.micatechnologies.minecraft.mcmcp.chunkload;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * The arithmetic of a remote camera (#244): a screenshot from a place the client holds no chunks for,
 * drawn from chunks the server streams to the client for the shot and that are dropped again after it.
 *
 * <p>Which chunks to ask for, whether to ask at all, and which to drop afterwards are where this can go
 * wrong without anything failing: a box that leaves out the camera's own chunk is refused by the view,
 * one that streams the whole render distance costs megabytes a shot, and a drop that takes a chunk the
 * client held before leaves a hole in what the player sees. Pure, so all three are unit-tested.
 */
public final class CameraChunks {

    /** Most chunks one view streams, and one server call sends: 17 x 17. */
    public static final int MAX_CHUNKS = 289;

    /** Most chunks one drop call names. */
    public static final int MAX_DROP_CHUNKS = 2048;

    /**
     * Chunks round the camera and its subject that are streamed with them. A section farther than 24
     * blocks from the player is built only when its four side neighbours are loaded
     * ({@code ChunkRenderWorker}), and a remote camera is always that far, so the outer ring of what is
     * streamed never draws: this is that ring and two more.
     */
    public static final int MARGIN_CHUNKS = 3;

    /**
     * Chunks each side of the camera's that are always streamed, when the whole view is too much for
     * one. The screenshot's settle waits for the camera's chunk and two round it; this is those and the
     * ring that lets them draw.
     */
    public static final int CAMERA_RADIUS = 3;

    /** Chunks each side of the subject's streamed when the whole view is too much: 15 x 15. */
    public static final int SUBJECT_RADIUS = 7;

    /** Chunks each side of the camera's that must be held for a view to need nothing streamed. */
    public static final int HELD_RADIUS = 2;

    /** Pending chunks past which a contact sheet drops what its next view does not need first. */
    public static final int SCOPE_SOFT_CAP = 768;

    private CameraChunks() {
    }

    /**
     * The chunk rectangles {@code [minChunkX, minChunkZ, maxChunkX, maxChunkZ]} to stream for a view
     * from {@code from}, at most {@link #MAX_CHUNKS} chunks in all, each one server call.
     *
     * <p>The camera and its subject with {@link #MARGIN_CHUNKS} round them, within the client's render
     * distance of the camera (nothing farther is drawn). When that is too much, the camera's own square
     * of {@link #CAMERA_RADIUS} and the subject's of {@link #SUBJECT_RADIUS}: unlike
     * {@link ViewRefresh#box}, the camera's chunk is never left out, because a view whose camera stands
     * in a chunk the client does not hold is refused.
     *
     * @param lookAt the point looked at, or null for a view aimed by yaw and pitch
     * @param renderDistanceChunks the client's render distance; 2 is used for anything less
     */
    public static List<int[]> plan(double[] from, @Nullable double[] lookAt, int renderDistanceChunks) {
        int reach = Math.max(2, renderDistanceChunks);
        int camX = floor(from[0]) >> 4;
        int camZ = floor(from[2]) >> 4;
        double[] subject = lookAt != null ? lookAt : from;
        // A subject past the render distance cannot be drawn; the nearest it can be stands for it.
        int subX = clamp(floor(subject[0]) >> 4, camX - reach, camX + reach);
        int subZ = clamp(floor(subject[2]) >> 4, camZ - reach, camZ + reach);
        int[] window = {camX - reach, camZ - reach, camX + reach, camZ + reach};
        int[] whole = clip(new int[] {Math.min(camX, subX) - MARGIN_CHUNKS, Math.min(camZ, subZ) - MARGIN_CHUNKS,
            Math.max(camX, subX) + MARGIN_CHUNKS, Math.max(camZ, subZ) + MARGIN_CHUNKS}, window);
        if (count(whole) <= MAX_CHUNKS) {
            return Collections.singletonList(whole);
        }
        int[] camera = clip(square(camX, camZ, CAMERA_RADIUS), window);
        int[] around = clip(square(subX, subZ, SUBJECT_RADIUS), window);
        if (contains(around, camera)) {
            return Collections.singletonList(around);
        }
        List<int[]> boxes = new ArrayList<>(2);
        boxes.add(camera);
        boxes.add(around);
        return boxes;
    }

    /** Every chunk of the rectangles from {@link #plan}, without repeats, in order. */
    public static Set<Long> chunksOf(List<int[]> rects) {
        Set<Long> keys = new LinkedHashSet<>();
        for (int[] rect : rects) {
            for (int z = rect[1]; z <= rect[3]; z++) {
                for (int x = rect[0]; x <= rect[2]; x++) {
                    keys.add(ChunkKeys.of(x, z));
                }
            }
        }
        return keys;
    }

    /** A chunk rectangle as the block box {@code [minX, minZ, maxX, maxZ]} a server call takes. */
    public static int[] blockBox(int[] rect) {
        return new int[] {rect[0] << 4, rect[1] << 4, (rect[2] << 4) + 15, (rect[3] << 4) + 15};
    }

    /**
     * The chunks that must be held for a view to need nothing streamed: the camera's and those within
     * {@link #HELD_RADIUS} of it, which the screenshot's settle waits for, and the subject's, or the
     * nearest chunk to it within the render distance, as {@link #plan} takes it.
     */
    public static Set<Long> needed(double[] from, @Nullable double[] lookAt, int renderDistanceChunks) {
        int camX = floor(from[0]) >> 4;
        int camZ = floor(from[2]) >> 4;
        Set<Long> keys = new LinkedHashSet<>();
        for (int dz = -HELD_RADIUS; dz <= HELD_RADIUS; dz++) {
            for (int dx = -HELD_RADIUS; dx <= HELD_RADIUS; dx++) {
                keys.add(ChunkKeys.of(camX + dx, camZ + dz));
            }
        }
        if (lookAt != null) {
            int reach = Math.max(2, renderDistanceChunks);
            keys.add(ChunkKeys.of(clamp(floor(lookAt[0]) >> 4, camX - reach, camX + reach),
                clamp(floor(lookAt[2]) >> 4, camZ - reach, camZ + reach)));
        }
        return keys;
    }

    /**
     * The chunks round a camera that a screenshot's settle waits to have arrived: those within
     * {@code radius} of the camera's chunk, less those a remote camera asked the server for and was not
     * sent (never generated, or not populated). Those will not come, and waiting for them ran every view
     * near the edge of the generated world to its settle_ms deadline, five seconds a view, reported as
     * not settled.
     *
     * @param notComing chunks asked for and not sent, as a remote camera's scope records them; empty for
     *                  a view nothing was streamed for
     */
    public static List<Long> awaited(int cameraChunkX, int cameraChunkZ, int radius, Set<Long> notComing) {
        List<Long> keys = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                long key = ChunkKeys.of(cameraChunkX + dx, cameraChunkZ + dz);
                if (!notComing.contains(key)) {
                    keys.add(key);
                }
            }
        }
        return keys;
    }

    /** What a 'from' view does about chunks the client does not hold. */
    public enum Decision {
        /** The player is being brought to the camera: their own chunks are sent, nothing is streamed. */
        BRING_PLAYER,
        /** The call said remoteCamera: false. */
        OFF,
        /** This client holds what the view needs; the usual refresh keeps it current. */
        HELD,
        /** A view of a contact sheet whose chunks an earlier view of it streamed moments ago. */
        REUSE,
        /** The server cannot stream (an older MCMCP, none, or no access): today's behaviour, said so. */
        UNAVAILABLE,
        /** Stream the view's chunks for it. */
        STREAM
    }

    /**
     * @param missing        how many of {@link #needed} this client does not hold
     * @param streamedAlready whether every chunk the view would stream is one the open contact sheet
     *                        streamed and still holds
     * @param unavailable    whether the server has said it cannot stream
     */
    public static Decision decide(boolean bringPlayer, boolean allowed, int missing, boolean streamedAlready,
                                  boolean unavailable) {
        if (bringPlayer) {
            return Decision.BRING_PLAYER;
        }
        if (!allowed) {
            return Decision.OFF;
        }
        if (streamedAlready) {
            return Decision.REUSE;
        }
        if (missing == 0) {
            return Decision.HELD;
        }
        return unavailable ? Decision.UNAVAILABLE : Decision.STREAM;
    }

    /**
     * The chunks a stream added to this client: those the server sent that the client did not hold
     * before. Only these are dropped afterwards; a chunk it held before was sent fresh and is kept, as
     * the client had it.
     */
    public static Set<Long> added(Collection<Long> sent, Set<Long> heldBefore) {
        Set<Long> added = new LinkedHashSet<>();
        for (long key : sent) {
            if (!heldBefore.contains(key)) {
                added.add(key);
            }
        }
        return added;
    }

    /**
     * What closing a remote camera's scope drops: the chunks its streams said they added, and any other
     * chunk it asked for that the client did not hold before and holds now. The second covers a stream
     * that sent chunks and never answered with their list (a timeout, a piece refused part way, a
     * cancel); the server still keeps any the player is being sent.
     *
     * @param attempted chunks the scope asked for that the client did not hold before it asked
     * @param heldNow   which of {@code attempted} the client holds now
     */
    public static Set<Long> toDrop(Collection<Long> pending, Collection<Long> attempted, Set<Long> heldNow) {
        Set<Long> out = new LinkedHashSet<>(pending);
        for (long key : attempted) {
            if (heldNow.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /**
     * The chunks a client may drop on its own, when the server could not be asked to: those more than
     * a chunk beyond the server's view distance of where the player stands now. Nearer, the server may
     * have started sending the chunk to the player since it was streamed, and dropping it would leave a
     * hole in the player's own view until they walk away and back. The extra chunk is for the server's
     * re-centring, which waits until the player has moved eight blocks.
     */
    public static Set<Long> safeToDropLocally(Collection<Long> drop, int playerChunkX, int playerChunkZ,
                                              int serverViewDistance) {
        int keep = Math.max(1, serverViewDistance) + 1;
        Set<Long> out = new LinkedHashSet<>();
        for (long key : drop) {
            int far = Math.max(Math.abs(ChunkKeys.x(key) - playerChunkX), Math.abs(ChunkKeys.z(key) - playerChunkZ));
            if (far > keep) {
                out.add(key);
            }
        }
        return out;
    }

    /**
     * What a contact sheet drops before its next view streams, once it holds more than
     * {@link #SCOPE_SOFT_CAP}: everything it streamed that the next view does not need.
     */
    public static Set<Long> evictBefore(Set<Long> pending, Set<Long> next) {
        if (pending.size() <= SCOPE_SOFT_CAP) {
            return Collections.emptySet();
        }
        Set<Long> out = new LinkedHashSet<>();
        for (long key : pending) {
            if (!next.contains(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /**
     * What one remote-camera scope did with chunks, counted so the numbers add up:
     * {@code chunksStreamed + unlisted == dropped + keptWatched + leftHeld + alreadyHeld + goneWithWorld}.
     *
     * <p>A stream's list repeats a chunk where a view's two boxes overlap, and a later view of a sheet is
     * sent again chunks an earlier view put on the client; summing list lengths counted those twice, and
     * {@code chunksStreamed} came out above {@code dropped} with nothing to say why. Here a chunk counts
     * once for each time it is put on the client: again only after it has been dropped.
     */
    public static final class Tally {
        /** Chunks counted as streamed and not dropped since, the added and the already held. */
        private final Set<Long> counted = new java.util.HashSet<>();
        /** Distinct chunks the scope's streams sent, a chunk counted again only after it was dropped. */
        public int streamed;
        /** Of {@link #streamed}, those this client held before it was sent them: refreshed, and kept. */
        public int alreadyHeld;
        /** Dropped through the server, or here. */
        public int dropped;
        /** Asked to be dropped, and kept by the server because the player is being sent them. */
        public int keptWatched;
        /** Could not be dropped here: too near the player to be sure the server is not sending them. */
        public int leftHeld;
        /**
         * Chunks a stream that failed part way may have sent without listing them, found on the client
         * at the end and dropped with the rest.
         */
        public int unlisted;
        /** Let go with the world: the player left, or changed dimension, before they were dropped. */
        public int goneWithWorld;

        /**
         * Counts one stream's answer.
         *
         * @param sent       the chunks it listed, repeats and all
         * @param heldBefore which of them this client held before the stream
         * @return the chunks it added to this client: what closing the scope drops
         */
        public Set<Long> recordSent(Collection<Long> sent, Set<Long> heldBefore) {
            Set<Long> added = new LinkedHashSet<>();
            for (long key : sent) {
                if (heldBefore.contains(key)) {
                    if (counted.add(key)) {
                        streamed++;
                        alreadyHeld++;
                    }
                    continue;
                }
                if (counted.add(key)) {
                    streamed++;
                }
                added.add(key);
            }
            return added;
        }

        /** Chunks found on the client at the end that no stream listed, about to be dropped. */
        public void recordUnlisted(int count) {
            unlisted += count;
        }

        /**
         * One drop call through the server: {@code asked} chunks named, of which it unloaded
         * {@code dropped} and kept {@code keptWatched}. Any it did neither for went with the world (the
         * player is gone, or in another dimension).
         */
        public void recordServerDrop(Collection<Long> asked, int dropped, int keptWatched) {
            int unloaded = Math.min(asked.size(), Math.max(0, dropped));
            int kept = Math.min(asked.size() - unloaded, Math.max(0, keptWatched));
            this.dropped += unloaded;
            this.keptWatched += kept;
            goneWithWorld += asked.size() - unloaded - kept;
            counted.removeAll(asked);
        }

        /** A drop done here: {@code dropped} of {@code asked} unloaded, the rest left held. */
        public void recordLocalDrop(Collection<Long> asked, int dropped) {
            int here = Math.min(asked.size(), Math.max(0, dropped));
            this.dropped += here;
            leftHeld += asked.size() - here;
            counted.removeAll(asked);
        }

        /** Chunks the client let go of with its world before they could be dropped. */
        public void recordGone(Collection<Long> keys) {
            goneWithWorld += keys.size();
            counted.removeAll(keys);
        }

        /** Whether every chunk counted in is counted out, the identity in the class comment. */
        public boolean balanced() {
            return streamed + unlisted == dropped + keptWatched + leftHeld + alreadyHeld + goneWithWorld;
        }
    }

    /**
     * Why the server did not send one chunk a remote camera asked for (#245). A chunk inside a building
     * finished minutes earlier was reported as "never generated (or never populated)", which is what the
     * one message said for every chunk not sent, whatever the reason.
     */
    public enum NotSent {
        /** No chunk on the server's disk: nothing here generates one for a camera. */
        NEVER_GENERATED("neverGenerated"),
        /**
         * Generated, and loaded, but its terrain was never populated (trees, ores and structures are added
         * once the chunks beside it are generated): the server sends no such chunk, to anyone.
         */
        UNPOPULATED("unpopulated"),
        /**
         * Left to the server's own view of the player, which was sending it already, and it had not
         * arrived when the stream was done.
         */
        BEING_SENT("beingSent"),
        /** Generated, and not loaded on the server, which did not or could not load it for the camera. */
        NOT_LOADED("notLoaded"),
        /** The server did not say: an older MCMCP that counted every chunk not sent together. */
        UNKNOWN("unknown");

        /** The value in a result's {@code cameraChunkWhy}. */
        public final String key;

        NotSent(String key) {
            this.key = key;
        }
    }

    /**
     * Why the server did not send {@code chunk}, from what its stream answers listed.
     *
     * @param ungenerated   chunks the server listed as never generated
     * @param unpopulated   chunks the server listed as loaded but never populated
     * @param live          chunks the server listed as already being sent to the player by its own view
     * @param serverSaysWhy whether every answer came from a server that lists its reasons; when not, a
     *                      chunk in no list may be any of them, and nothing is claimed
     */
    public static NotSent whyNotSent(long chunk, Set<Long> ungenerated, Set<Long> unpopulated, Set<Long> live,
                                     boolean serverSaysWhy) {
        if (ungenerated.contains(chunk)) {
            return NotSent.NEVER_GENERATED;
        }
        if (unpopulated.contains(chunk)) {
            return NotSent.UNPOPULATED;
        }
        if (live.contains(chunk)) {
            return NotSent.BEING_SENT;
        }
        return serverSaysWhy ? NotSent.NOT_LOADED : NotSent.UNKNOWN;
    }

    /**
     * Why a remote camera could not stand where it was put: the server was asked for the camera's chunk
     * and had nothing to send. The old text said the camera was beyond what the client holds, which is
     * what a remote camera exists to get round, and sent people looking for a render-distance problem.
     *
     * <p>As {@link #notSentMessage(int, int, int, int, int, int, int, int, int, int, int, NotSent, boolean,
     * boolean)} for a server that did not say why each chunk was not sent.
     */
    public static String notSentMessage(int blockX, int blockY, int blockZ, int chunkX, int chunkZ, int asked,
                                        int sent, int live, int notSent, int ungenerated, boolean loadRefused,
                                        boolean reused) {
        return notSentMessage(blockX, blockY, blockZ, chunkX, chunkZ, asked, sent, live, notSent, ungenerated, -1,
            NotSent.UNKNOWN, loadRefused, reused);
    }

    /**
     * @param chunkX       the camera's chunk
     * @param asked        chunks this view's streams asked for (0 when it reused an earlier view's)
     * @param sent         of those, sent
     * @param live         of those, already being sent to the player
     * @param notSent      of those, not sent, for any reason
     * @param ungenerated  of {@code notSent}, never generated, as the server counted them; -1 when unknown
     * @param unpopulated  of {@code notSent}, generated and loaded but never populated; -1 when the server
     *                     did not say (an older MCMCP)
     * @param why          why the camera's own chunk was not sent
     * @param loadRefused  whether the server would not load chunks for this player, so only those it had
     *                     loaded already could be sent
     * @param reused       whether an earlier view of this call asked for this chunk, and this one did not
     *                     ask again
     */
    public static String notSentMessage(int blockX, int blockY, int blockZ, int chunkX, int chunkZ, int asked,
                                        int sent, int live, int notSent, int ungenerated, int unpopulated,
                                        NotSent why, boolean loadRefused, boolean reused) {
        StringBuilder text = new StringBuilder();
        text.append("The camera position ").append(blockX).append(", ").append(blockY).append(", ").append(blockZ)
            .append(" is in chunk ").append(chunkX).append(", ").append(chunkZ).append(", which the server had "
            + "nothing to send for. ");
        if (reused) {
            text.append("An earlier view of this call asked the server to stream it, as a remote camera, and it did "
                + "not come. ");
        }
        else {
            text.append("The remote camera asked the server to stream this view's ").append(asked)
                .append(" chunks: ").append(sent).append(" sent, ").append(notSent).append(" not sent");
            if (unpopulated >= 0) {
                // A server that says why: every chunk not sent is one of three.
                int notLoaded = Math.max(0, notSent - Math.max(0, ungenerated) - unpopulated);
                List<String> parts = new ArrayList<>(3);
                if (ungenerated > 0) {
                    parts.add(ungenerated + " never generated");
                }
                if (unpopulated > 0) {
                    parts.add(unpopulated + " generated but never populated");
                }
                if (notLoaded > 0) {
                    parts.add(notLoaded + " generated but not loaded");
                }
                if (!parts.isEmpty()) {
                    text.append(" (").append(String.join(", ", parts)).append(")");
                }
            }
            else if (ungenerated > 0) {
                text.append(" (").append(ungenerated).append(" never generated)");
            }
            if (live > 0) {
                text.append(", ").append(live).append(" already being sent to the player");
            }
            text.append(". ");
        }
        boolean loadWouldHelp = false;
        switch (why) {
            case NEVER_GENERATED:
                text.append("This chunk was never generated, and nothing here generates one for a camera. ");
                break;
            case UNPOPULATED:
                text.append("This chunk is generated but its terrain was never populated (trees, ores and structures "
                    + "are added once the chunks round it are generated), and the server sends no such chunk. ");
                break;
            case BEING_SENT:
                text.append("This chunk is one the server was already sending the player through its own view, "
                    + "so the camera left it to that, and it had not arrived when the stream was done. ");
                break;
            case NOT_LOADED:
                if (loadRefused) {
                    text.append("This chunk is generated but was not loaded, and this player has no 'load' access on "
                        + "the server, so only chunks it had loaded already could be sent. ");
                    loadWouldHelp = true;
                }
                else {
                    text.append("This chunk is generated but was not loaded, and the server did not load it for the "
                        + "camera (its load budget, or its health; server_camera_chunks' 'load' says). ");
                }
                break;
            default:
                if (loadRefused) {
                    text.append("This player has no 'load' access on the server, so only chunks it had loaded "
                        + "already could be sent, and this one was not loaded. ");
                    loadWouldHelp = true;
                }
                else {
                    text.append("The chunk was never generated or never populated, or the server could not load it "
                        + "(this server's MCMCP does not say which). ");
                }
                break;
        }
        text.append("To draw it: ");
        if (loadWouldHelp) {
            text.append("have this player given 'load' companion access, so the server loads the chunks for the "
                + "camera; ");
        }
        if (why == NotSent.NOT_LOADED && !loadRefused || why == NotSent.BEING_SENT) {
            text.append("try again in a moment; ");
        }
        text.append("pass bringPlayer: true, so the player's own visit generates and loads them; or pregenerate "
            + "the area (server_pregen_chunks).");
        return text.toString();
    }

    /** Chunk keys as {@code [x0, z0, x1, z1, ...]}, the wire shape of a list of chunks. */
    public static int[] flatten(Collection<Long> keys) {
        int[] flat = new int[keys.size() * 2];
        int i = 0;
        for (long key : keys) {
            flat[i++] = ChunkKeys.x(key);
            flat[i++] = ChunkKeys.z(key);
        }
        return flat;
    }

    /** The reverse of {@link #flatten}; a trailing odd number is ignored. */
    public static Set<Long> unflatten(int[] flat) {
        Set<Long> keys = new LinkedHashSet<>();
        for (int i = 0; i + 1 < flat.length; i += 2) {
            keys.add(ChunkKeys.of(flat[i], flat[i + 1]));
        }
        return keys;
    }

    /** Chunks in a rectangle. */
    public static long count(int[] rect) {
        return (long) (rect[2] - rect[0] + 1) * (rect[3] - rect[1] + 1);
    }

    private static int[] square(int x, int z, int radius) {
        return new int[] {x - radius, z - radius, x + radius, z + radius};
    }

    private static int[] clip(int[] rect, int[] window) {
        return new int[] {Math.max(rect[0], window[0]), Math.max(rect[1], window[1]), Math.min(rect[2], window[2]),
            Math.min(rect[3], window[3])};
    }

    private static boolean contains(int[] outer, int[] inner) {
        return outer[0] <= inner[0] && outer[1] <= inner[1] && outer[2] >= inner[2] && outer[3] >= inner[3];
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }
}
