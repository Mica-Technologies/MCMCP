package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.anvil.UploadPieces;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code game_put_file}: bytes travelling to the game, in pieces, the mirror of {@code game_fetch_file}
 * (#260). Region files prepared on an agent's machine reach a remote server through the companion this
 * way, with no shared filesystem, and an import then reads them from the caller's inbox.
 *
 * <p>Each caller has an inbox of its own, {@code <game>/mcmcp/inbox/<owner>/<group>/<name>}: a
 * companion player's by their UUID, the endpoint caller's {@code local}. A file is written under a
 * name no file can have ({@code name~part}) until its last piece arrives and the whole file's SHA-256
 * matches; only then does it get its name, so an import never reads half a file.
 */
public final class InboxTools {

    /** One upload at a time a file: pieces of one file from two calls would interleave. */
    private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();

    private InboxTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("game_put_file")
            .title("Send a file to the game")
            .description("Put a file into your inbox on the game's machine, in pieces of up to 1 MiB, for a tool "
                + "that reads files from there (server_import_regions' source {inbox: group}). The MCMCP "
                + "orchestrator does this for you; call it by hand only without one. Pieces arrive in order: "
                + "offset is the bytes already sent (offset 0 starts the file again), total the whole file's "
                + "length, data the piece as base64, and the piece that completes the file carries sha256, the "
                + "whole file's: the file gets its name only when that matches. delete: true removes a group, or "
                + "one file of it. Your inbox holds at most regions.maxInboxMB, a file regions.maxUploadFileMB; "
                + "game_storage expires old uploads.")
            .schema(JsonSchema.object()
                .string("group", "The folder in your inbox: letters, digits, '.', '_' or '-', up to 80.")
                .string("name", "The file's name in the group, as group. Optional with delete.")
                .integer("offset", "Where this piece starts: the bytes of the file already received.")
                .integer("total", "The whole file's length in bytes.")
                .string("data", "This piece, base64; at most 1 MiB once decoded.")
                .string("sha256", "The whole file's SHA-256 in hex. Needed on the piece that completes it.")
                .bool("delete", "Remove the group, or with name the one file, instead of writing.")
                .required("group")
                .build())
            .offGameThread()
            .handler(InboxTools::put)
            .build());
    }

    /** The inbox owner of a call: a companion player's own, or the endpoint caller's. */
    static String ownerOf(ToolContext context) {
        Principal principal = context.getPrincipal();
        return UploadPieces.owner(principal.isCompanion() ? principal.getPlayerId() : null);
    }

    private static ToolResult put(ToolContext context) throws Exception {
        String group = context.getString("group", null);
        String refused = UploadPieces.nameRefusal("group", group);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        File inbox = new File(RegionFiles.inboxRoot(), ownerOf(context));
        File folder = new File(inbox, group);
        String name = context.getString("name", null);
        if (context.getBoolean("delete", false)) {
            if (name != null) {
                String bad = UploadPieces.nameRefusal("name", name);
                if (bad != null) {
                    return ToolResult.error(bad);
                }
                int deleted = 0;
                for (File file : new File[] {new File(folder, name), new File(folder, name + UploadPieces.PARTIAL_SUFFIX)}) {
                    if (file.isFile() && file.delete()) {
                        deleted++;
                    }
                }
                return ToolResult.structured(Json.obj("deleted", new com.google.gson.JsonPrimitive(deleted)));
            }
            int deleted = folder.isDirectory() ? RegionFiles.deleteTree(folder) : 0;
            return ToolResult.structured(Json.obj("deleted", new com.google.gson.JsonPrimitive(deleted)));
        }
        refused = UploadPieces.nameRefusal("name", name);
        if (refused != null) {
            return ToolResult.error(refused);
        }
        if (!context.has("offset") || !context.has("total") || !context.has("data")) {
            return ToolResult.error("A piece needs offset, total and data (base64).");
        }
        long offset = Json.getLong(context.getArguments(), "offset", -1L);
        long total = Json.getLong(context.getArguments(), "total", -1L);
        byte[] data;
        try {
            data = Base64.getDecoder().decode(context.getString("data", ""));
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error("'data' is not base64: " + e.getMessage());
        }
        String sha256 = context.getString("sha256", null);
        if (sha256 != null && !UploadPieces.isSha256(sha256)) {
            return ToolResult.error("'sha256' is the file's SHA-256 as 64 hex digits.");
        }

        File target = new File(folder, name);
        File partial = new File(folder, name + UploadPieces.PARTIAL_SUFFIX);
        Object lock = LOCKS.computeIfAbsent(partial.getAbsolutePath(), key -> new Object());
        synchronized (lock) {
            long received = offset == 0L ? 0L : partial.isFile() ? partial.length() : 0L;
            refused = UploadPieces.pieceRefusal(offset, received, total, data.length,
                McmcpConfig.getRegionMaxUploadFileBytes());
            if (refused != null) {
                return ToolResult.error(refused);
            }
            boolean completes = offset + data.length == total;
            if (completes && sha256 == null) {
                return ToolResult.error("This piece completes the file, so it needs 'sha256', the whole file's hash. "
                    + "Nothing was written.");
            }
            long held = RegionFiles.sizeOf(inbox) - (offset == 0L && partial.isFile() ? partial.length() : 0L);
            if (held + data.length > McmcpConfig.getRegionMaxInboxBytes()) {
                return ToolResult.error("Your inbox holds " + held + " bytes, and this piece would take it past "
                    + "regions.maxInboxMB. Remove groups you are done with (delete: true), or expire old uploads "
                    + "with game_storage. Nothing was written.");
            }
            if (!folder.isDirectory() && !folder.mkdirs()) {
                return ToolResult.error("Could not make the inbox folder on the game's machine.");
            }
            try (OutputStream out = new FileOutputStream(partial, offset != 0L)) {
                out.write(data);
            }
            long now = partial.length();
            JsonObject json = new JsonObject();
            json.addProperty("group", group);
            json.addProperty("name", name);
            json.addProperty("received", now);
            json.addProperty("total", total);
            if (now < total) {
                json.addProperty("complete", false);
                return ToolResult.structured(json);
            }
            String actual = hash(partial);
            if (!actual.equalsIgnoreCase(sha256)) {
                Files.deleteIfExists(partial.toPath());
                return ToolResult.error("The file's SHA-256 is " + actual + ", not the " + sha256.toLowerCase(Locale.ROOT)
                    + " given, so it was discarded. Send it again from offset 0.");
            }
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            json.addProperty("complete", true);
            json.addProperty("sha256", actual);
            return ToolResult.structured(json);
        }
    }

    private static String hash(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest()) {
                hex.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return hex.toString();
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is part of every Java runtime", e);
        }
    }
}
