package com.micatechnologies.minecraft.mcmcp.mcp;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * The files MCMCP wrote and handed back by path, and who may read them back through
 * {@code game_fetch_file} (#240).
 *
 * <p>A tool that writes a picture or a dump returns its path, and that path is on the game's machine.
 * An agent on another machine (through the companion, or a game that dials an orchestrator from
 * elsewhere) cannot open it, so the bytes can be fetched in pieces through MCP. What can be fetched is
 * exactly what was handed out: never a path a caller names. A companion caller gets back only the
 * files handed to its own player; an endpoint caller (the operator's own port or link) any of them.
 *
 * <p>Kept in memory, the most recent {@link #MAX_FILES}: a fetch follows its call within seconds, and
 * a file from before a restart is still on the game's disk for anyone there.
 */
public final class OutputFiles {

    /** Files remembered. */
    public static final int MAX_FILES = 1024;

    /** Largest piece one fetch returns, in bytes: base64 of it fits a link frame several times over. */
    public static final int MAX_PIECE = 1024 * 1024;

    /** Owner recorded for a file handed to an endpoint caller. */
    private static final String ENDPOINT = "";

    private static final Map<String, String> ISSUED = new LinkedHashMap<>(64, 0.75f, true);

    private OutputFiles() {
    }

    /**
     * Records a file as handed out.
     *
     * @param canonicalPath the file's canonical path
     * @param owner the companion player group that was handed it ({@code player:<uuid>}), or null
     *              for an endpoint caller
     */
    public static synchronized void issue(String canonicalPath, @Nullable String owner) {
        ISSUED.put(canonicalPath, owner == null ? ENDPOINT : owner);
        Iterator<String> oldest = ISSUED.keySet().iterator();
        while (ISSUED.size() > MAX_FILES && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    /**
     * Whether a caller may read a file back.
     *
     * @param requester the companion player group asking, or null for an endpoint caller
     */
    public static synchronized boolean mayRead(String canonicalPath, @Nullable String requester) {
        String owner = ISSUED.get(canonicalPath);
        if (owner == null) {
            return false;
        }
        return requester == null || requester.equals(owner);
    }

    /**
     * Forgets every file under a folder that was deleted, so a later file of the same name, perhaps
     * another player's, cannot be read by whoever was handed the old one (#264).
     */
    public static synchronized void forgetUnder(String canonicalFolder) {
        String inside = canonicalFolder + java.io.File.separator;
        ISSUED.keySet().removeIf(path -> path.startsWith(inside));
    }

    /** Forgets everything; for tests. */
    static synchronized void clear() {
        ISSUED.clear();
    }

    /**
     * The piece a fetch returns: {@code [offset, length]} clamped to the file and to
     * {@link #MAX_PIECE}, or null when the offset is not inside the file (an empty file has one
     * empty piece at 0).
     */
    @Nullable
    public static long[] piece(long total, long offset, long length) {
        if (offset < 0 || offset > total || (offset == total && total > 0)) {
            return null;
        }
        long wanted = length <= 0 ? MAX_PIECE : Math.min(length, MAX_PIECE);
        return new long[] {offset, Math.min(wanted, total - offset)};
    }
}
