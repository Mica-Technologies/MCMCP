package com.micatechnologies.minecraft.mcmcp.anvil;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * The rules of {@code game_put_file} (#260): what a file and a group may be called, whose inbox a
 * caller writes to, and whether a piece follows on from the ones before it.
 *
 * <p>A name becomes a path on the game's machine, so it is held to a short plain charset, and the
 * names Windows keeps for devices ({@code nul}, {@code con}, {@code com1}...), with or without an
 * extension, are refused along with {@code .} and {@code ..}: a file called {@code aux.mca} cannot be
 * made there, and one called {@code nul} would swallow the bytes.
 *
 * <p>Pure.
 */
public final class UploadPieces {

    /** The most one piece may carry, decoded. */
    public static final int MAX_PIECE_BYTES = 1024 * 1024;

    /** What a file is called while its pieces arrive: a suffix no name may end in, since '~' is not in the charset. */
    public static final String PARTIAL_SUFFIX = "~part";

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,80}");
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Set<String> DEVICES = new HashSet<>(Arrays.asList("con", "prn", "aux", "nul", "com1",
        "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9", "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6",
        "lpt7", "lpt8", "lpt9", "conin$", "conout$"));

    private UploadPieces() {
    }

    /** Why a group or file name may not be used, or null when it may. */
    @Nullable
    public static String nameRefusal(String what, @Nullable String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            return "'" + what + "' is 1 to 80 letters, digits, '.', '_' or '-'.";
        }
        if (".".equals(name) || "..".equals(name) || name.endsWith(".") || name.startsWith(".")) {
            return "'" + what + "' may not start or end with '.'.";
        }
        int dot = name.indexOf('.');
        String stem = (dot < 0 ? name : name.substring(0, dot)).toLowerCase(Locale.ROOT);
        if (DEVICES.contains(stem)) {
            return "'" + name + "' is a name Windows keeps for a device; choose another " + what + ".";
        }
        return null;
    }

    /** Whether a hash is 64 hex digits. */
    public static boolean isSha256(@Nullable String hash) {
        return hash != null && HEX.matcher(hash).matches();
    }

    /**
     * The inbox owner for a caller: a companion player's UUID made safe for a folder name, or
     * {@code local} for the endpoint's own caller.
     */
    public static String owner(@Nullable String playerId) {
        if (playerId == null || playerId.isEmpty()) {
            return "local";
        }
        StringBuilder safe = new StringBuilder();
        for (char c : playerId.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '-') {
                safe.append(Character.toLowerCase(c));
            }
        }
        return safe.length() == 0 ? "player" : "player-" + safe;
    }

    /**
     * Why a piece cannot be taken, or null when it can.
     *
     * @param offset    where the piece starts
     * @param received  bytes of the file already received (0 when there is no partial file)
     * @param total     the whole file's length, as this piece says
     * @param length    the piece's own length, decoded
     * @param maxFile   the most a file may be
     */
    @Nullable
    public static String pieceRefusal(long offset, long received, long total, long length, long maxFile) {
        if (total < 0) {
            return "'total' is the whole file's length in bytes, 0 or more.";
        }
        if (total > maxFile) {
            return "That file is " + total + " bytes; regions.maxUploadFileMB allows " + maxFile + ".";
        }
        if (length > MAX_PIECE_BYTES) {
            return "A piece carries at most " + MAX_PIECE_BYTES + " bytes once decoded; this one has " + length + ".";
        }
        if (offset < 0) {
            return "'offset' is 0 or more.";
        }
        if (offset != 0 && offset != received) {
            return "Pieces arrive in order: this file has " + received + " bytes so far, so the next piece starts "
                + "at offset " + received + " (or 0 to start the file again), not " + offset + ".";
        }
        if (offset + length > total) {
            return "That piece ends at byte " + (offset + length) + ", past the file's total of " + total + ".";
        }
        return null;
    }
}
