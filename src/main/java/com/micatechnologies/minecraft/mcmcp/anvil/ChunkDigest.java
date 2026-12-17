package com.micatechnologies.minecraft.mcmcp.anvil;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import javax.annotation.Nullable;

/**
 * What a chunk holds, as one hash (#260): whether an import would change it, whether it changed since
 * an export, and whether a write landed as meant all come down to comparing two of these.
 *
 * <p>Hashed, in order: each of the 16 sections as the server's state id of every cell
 * ({@code blockId << 4 | meta}, the id {@code Block.BLOCK_STATE_IDS} gives the state the game holds),
 * with a section that is absent and one of air alike; the 256 biome ids, -1 for a column not set;
 * and the chunk's tile entities as position and id, sorted.
 *
 * <p>A tile entity's data is not hashed, only where it is and what it is. A tile entity made from an
 * imported tag writes its tag back with fields of its own filled in, so a digest of the data would
 * never match what was imported, and a re-run would never find a chunk unchanged.
 *
 * <p>Two hashes come out: {@link Result#full}, and {@link Result#blocks} without the biomes, for a
 * source that carries none (the world's are then kept, and not compared).
 *
 * <p>Pure.
 */
public final class ChunkDigest {

    public static final int SECTIONS = 16;
    public static final int COLUMNS = 256;

    /** Both hashes of one chunk, as hex. */
    public static final class Result {
        public final String full;
        public final String blocks;

        Result(String full, String blocks) {
            this.full = full;
            this.blocks = blocks;
        }

        /** {@link #full} or {@link #blocks}. */
        public String of(boolean withBiomes) {
            return withBiomes ? full : blocks;
        }
    }

    private final MessageDigest full = sha256();
    private final MessageDigest blocks = sha256();
    private final ByteBuffer buffer = ByteBuffer.allocate(AnvilSection.CELLS * 4);
    private final List<String> tiles = new ArrayList<>();
    private int nextSection;
    @Nullable
    private int[] biomes;

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }

    /**
     * Adds the next section, 0 up to 15 in order: each cell's state id in {@code y << 8 | z << 4 | x}
     * order, or null for an absent section.
     */
    public ChunkDigest section(@Nullable int[] states) {
        if (nextSection >= SECTIONS) {
            throw new IllegalStateException("A chunk has " + SECTIONS + " sections");
        }
        nextSection++;
        boolean air = true;
        if (states != null) {
            if (states.length != AnvilSection.CELLS) {
                throw new IllegalArgumentException("A section has " + AnvilSection.CELLS + " cells");
            }
            for (int state : states) {
                if (state != 0) {
                    air = false;
                    break;
                }
            }
        }
        if (air) {
            both((byte) 0);
            return this;
        }
        both((byte) 1);
        buffer.clear();
        for (int state : states) {
            buffer.putInt(state);
        }
        full.update(buffer.array(), 0, buffer.position());
        blocks.update(buffer.array(), 0, buffer.position());
        return this;
    }

    /** Sets the biome ids, z-major; a negative id is a column not set. Null for none. */
    public ChunkDigest biomes(@Nullable int[] ids) {
        if (ids != null && ids.length != COLUMNS) {
            throw new IllegalArgumentException("A chunk has " + COLUMNS + " biome columns");
        }
        this.biomes = ids;
        return this;
    }

    /** Adds a tile entity by its absolute position and id. */
    public ChunkDigest tileEntity(int x, int y, int z, @Nullable String id) {
        tiles.add(tileKey(x, y, z, id));
        return this;
    }

    /** A tile entity's key: position and its id, written as the game writes it back. */
    public static String tileKey(int x, int y, int z, @Nullable String id) {
        String name = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        if (!name.isEmpty() && name.indexOf(':') < 0) {
            name = "minecraft:" + name;
        }
        return x + "," + y + "," + z + "," + name;
    }

    /** The two hashes. Sections not given are absent. */
    public Result finish() {
        while (nextSection < SECTIONS) {
            section(null);
        }
        if (biomes == null) {
            full.update((byte) 0);
        }
        else {
            full.update((byte) 1);
            ByteBuffer ids = ByteBuffer.allocate(COLUMNS * 4);
            for (int id : biomes) {
                ids.putInt(id < 0 ? -1 : id);
            }
            full.update(ids.array());
        }
        Collections.sort(tiles);
        ByteBuffer count = ByteBuffer.allocate(4).putInt(tiles.size());
        full.update(count.array());
        blocks.update(count.array());
        for (String tile : tiles) {
            byte[] text = tile.getBytes(StandardCharsets.UTF_8);
            ByteBuffer length = ByteBuffer.allocate(4).putInt(text.length);
            full.update(length.array());
            full.update(text);
            blocks.update(length.array());
            blocks.update(text);
        }
        return new Result(hex(full.digest()), hex(blocks.digest()));
    }

    private void both(byte value) {
        full.update(value);
        blocks.update(value);
    }

    /**
     * A decoded section's cells as state ids, through {@code mapped}: the state id each entry of its
     * palette stands for.
     */
    public static int[] expand(AnvilSection section, int[] mapped) {
        if (mapped.length != section.states.length) {
            throw new IllegalArgumentException("One mapped id an entry of the palette");
        }
        int[] states = new int[AnvilSection.CELLS];
        for (int i = 0; i < states.length; i++) {
            states[i] = mapped[section.cells[i]];
        }
        return states;
    }

    static String hex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }
}
