package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.chunkload.HoldLedger;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.OutputFiles;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import javax.annotation.Nullable;

/**
 * Files a tool writes and returns by path, made reachable from another machine (#240).
 *
 * <p>Every such result carries the same descriptor beside its {@code path} (or {@code file}):
 * {@code bytes} and {@code sha256}. The MCMCP orchestrator recognises it, and for a call that passed
 * {@code saveTo} it fetches the bytes with {@code game_fetch_file}, checks the hash, and writes the copy
 * on its own machine. Through the companion the path is on the server's disk, and the result says so.
 */
public final class FileResults {

    /** The schema text of {@code saveTo}, the same on every tool that writes a file. */
    public static final String SAVE_TO_DESCRIPTION = "An absolute path on your machine to copy the file to (a "
        + "directory keeps the file's name). Carried out by the MCMCP orchestrator, also from a remote game.";

    private FileResults() {
    }

    /**
     * Stamps the descriptor of a file a tool just wrote and hands it to the caller.
     *
     * @param bytes the file's bytes when the caller has them, else read from disk
     */
    public static void describe(ToolContext context, JsonObject into, File file, @Nullable byte[] bytes) {
        boolean companion = context.getPrincipal().isCompanion();
        describe(into, file, bytes, ownerOf(context), companion);
        if (context.has("saveTo")) {
            // The orchestrator takes saveTo off a call before it reaches the game.
            into.addProperty("saveTo", "not done: saveTo is carried out by the MCMCP orchestrator, and this call "
                + "did not come through one (or one too old to know it). The file is at path on the game's machine; "
                + "game_fetch_file reads it in pieces.");
        }
    }

    /**
     * Stamps a file's descriptor for a caller known by its owner key (a job's).
     *
     * @param owner the companion player group, or null for an endpoint caller
     */
    public static void describe(JsonObject into, File file, @Nullable byte[] bytes, @Nullable String owner,
                                boolean companion) {
        try {
            byte[] content = bytes != null ? bytes : Files.readAllBytes(file.toPath());
            into.addProperty("bytes", content.length);
            into.addProperty("sha256", sha256(content));
            OutputFiles.issue(file.getCanonicalPath(), owner);
            if (companion) {
                into.addProperty("pathOn", "server");
            }
        }
        catch (IOException e) {
            Mcmcp.LOGGER.debug("MCMCP could not describe " + file, e);
        }
    }

    /**
     * Who a file is handed to, or who asks for one: the companion player's group, {@code player:<uuid>}, as
     * {@link HoldLedger#groupOf} names it, or null for an endpoint caller. From the principal, not the
     * caller key: inside a job that is {@code job:<id>}.
     */
    @Nullable
    static String ownerOf(ToolContext context) {
        return context.getPrincipal().isCompanion() ? "player:" + context.getPrincipal().getPlayerId() : null;
    }

    /** The owner key of a companion player's group, from a caller key, or null for anything else. */
    @Nullable
    public static String ownerOf(String callerKey) {
        return callerKey.startsWith("player:") ? HoldLedger.groupOf(callerKey) : null;
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("game_fetch_file")
            .title("Read back a file a tool wrote")
            .description("A piece of a file an MCMCP tool on this game wrote and returned the path of (a plan view, a "
                + "dump), as base64, for a caller on another machine. Only files handed out to you this session. "
                + "Prefer the tool's saveTo, which the MCMCP orchestrator carries out with this and which keeps the "
                + "bytes out of your context. Read-only.")
            .schema(JsonSchema.object()
                .string("path", "The path the tool returned.")
                .integer("offset", "Byte to start at. Default 0.")
                .integer("length", "Bytes to read, at most " + OutputFiles.MAX_PIECE + " (the default).", 1,
                    OutputFiles.MAX_PIECE)
                .required("path")
                .build())
            .readOnly()
            .handler(FileResults::fetch)
            .build());
    }

    private static ToolResult fetch(ToolContext context) throws Exception {
        String path = context.requireString("path");
        File file = new File(path).getCanonicalFile();
        String requester = ownerOf(context);
        if (!OutputFiles.mayRead(file.getPath(), requester) || !file.isFile()) {
            return ToolResult.error("'" + path + "' is not a file an MCMCP tool on this game handed you since it "
                + "started. Only those can be read back.");
        }
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long total = in.length();
            long[] piece = OutputFiles.piece(total, Math.max(0L, (long) context.getInt("offset", 0)),
                context.getInt("length", OutputFiles.MAX_PIECE));
            if (piece == null) {
                return ToolResult.error("offset is past the end of the file, which is " + total + " bytes.");
            }
            byte[] data = new byte[(int) piece[1]];
            in.seek(piece[0]);
            in.readFully(data);
            JsonObject json = new JsonObject();
            json.addProperty("offset", piece[0]);
            json.addProperty("length", data.length);
            json.addProperty("total", total);
            json.addProperty("data", Base64.getEncoder().encodeToString(data));
            // The text says what the piece is; the bytes travel once, in the structured result.
            return ToolResult.text("Bytes " + piece[0] + " to " + (piece[0] + data.length) + " of " + total + " of "
                + file.getName() + ", base64 in structuredContent.data.").withStructured(json);
        }
    }
}
