package com.micatechnologies.minecraft.mcmcp.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.protocol.McpProtocol;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * The result of a {@code tools/call}.
 *
 * <p>The central thing to understand about MCP tool errors, and the reason this class has an
 * {@link #error} factory that produces a <em>successful</em> JSON-RPC response: a tool that ran and
 * failed is not a protocol error. "There is no player logged in", "that block is out of range",
 * "movement control is disabled in the config" — all of these are results the model needs to read
 * and react to, so they come back as {@code isError: true} with the explanation in the content.
 * A JSON-RPC error, by contrast, is consumed by the client's plumbing and frequently never reaches
 * the model, which then retries the identical call forever. Reserve
 * {@link com.micatechnologies.minecraft.mcmcp.protocol.JsonRpcException} for genuinely malformed
 * requests.
 *
 * <p>{@link #structured} attaches machine-readable output alongside the human-readable content.
 * It is only emitted to clients on protocol 2025-06-18 or newer — see
 * {@link McpProtocol#supportsToolStructuredContent} — but callers do not need to care: they always
 * set it, and {@link #toJson} decides.
 */
public final class ToolResult {

    private final List<JsonObject> content = new ArrayList<>();
    private final boolean isError;

    @Nullable
    private JsonObject structuredContent;

    /** Whether a text block already carries {@link #structuredContent} in full, as {@link #structured} writes it. */
    private boolean structuredInText;

    private ToolResult(boolean isError) {
        this.isError = isError;
    }

    // ------------------------------------------------------------------
    // Factories
    // ------------------------------------------------------------------

    /** An empty successful result; add content with the {@code with*} methods. */
    public static ToolResult ok() {
        return new ToolResult(false);
    }

    /** The common case: a successful result whose entire payload is one line of text. */
    public static ToolResult text(String message) {
        return ok().withText(message);
    }

    /**
     * A failed tool call. Comes back as a successful JSON-RPC response with {@code isError: true},
     * per the MCP spec — see the class javadoc for why that is not a mistake.
     */
    public static ToolResult error(String message) {
        return new ToolResult(true).withText(message);
    }

    /**
     * A successful result carrying both prose and structured data.
     *
     * <p>The text is generated from the structured form rather than written separately so the two
     * cannot disagree — a result whose prose says one thing and whose JSON says another is worse
     * than having only one of them.
     *
     * <p>Compact, not pretty-printed, and that is worth a sentence because the pretty form is the
     * more obvious choice and was the original one. This text block goes into a model's context and
     * is paid for on every call; Gson's pretty printer puts each array element on its own indented
     * line, so {@code server_get_blocks}' 4,096-entry palette index array — the encoding that exists
     * precisely to make a region read cheap — expanded to 4,096 lines of {@code "    3,"}. A 16³
     * region measured 29,420 bytes pretty against 8,649 compact, and the saving runs 30–40% on
     * ordinary object-shaped results too. Nothing reads this as a document: a human wanting the
     * readable form has the file that {@code game_dump_registries} writes, which is still pretty.
     */
    public static ToolResult structured(JsonObject data) {
        ToolResult result = ok();
        result.structuredContent = data;
        result.withText(Json.write(data));
        result.structuredInText = true;
        return result;
    }

    // ------------------------------------------------------------------
    // Builders
    // ------------------------------------------------------------------

    public ToolResult withText(String value) {
        content.add(McpContent.text(value));
        return this;
    }

    public ToolResult withContent(JsonObject contentBlock) {
        content.add(contentBlock);
        return this;
    }

    /**
     * Attaches structured data to a result whose text was written by hand.
     *
     * <p><b>{@code data} must be the whole answer on its own.</b> The text beside it may be a
     * one-line summary of it, never the other way round. The spec has servers repeat structured
     * content as text for clients that predate it, so a client that finds {@code structuredContent}
     * is entitled to show that and drop the text blocks — and some do. {@code game_read_log} and
     * {@code client_read_chat} once put their lines in the text and only the counts here, to avoid
     * sending the lines twice; through such a client they answered {@code "returned": 6} and none of
     * the six.
     *
     * <p>A result whose payload is prose — a log excerpt, chat — should be {@link #text} alone, with
     * any metadata as a header line.
     */
    public ToolResult withStructured(JsonObject data) {
        this.structuredContent = data;
        return this;
    }

    /**
     * Adds one field to the structured answer, and to the text when that is the same answer written out,
     * so the two go on agreeing. A result with no structured answer gets it as a line of text.
     */
    public ToolResult withField(String key, com.google.gson.JsonElement value) {
        if (structuredContent == null) {
            return withText(Json.write(Json.obj(key, value)));
        }
        structuredContent.add(key, value);
        if (structuredInText) {
            for (JsonObject block : content) {
                if ("text".equals(Json.getString(block, "type"))) {
                    block.addProperty("text", Json.write(structuredContent));
                    break;
                }
            }
        }
        return this;
    }

    public boolean isError() {
        return isError;
    }

    /** The structured payload, or null when this result has only content blocks. */
    @Nullable
    public JsonObject getStructuredContent() {
        return structuredContent;
    }

    /** Every text block, joined by newlines; empty when there are none. */
    public String getText() {
        StringBuilder text = new StringBuilder();
        for (JsonObject block : content) {
            if ("text".equals(Json.getString(block, "type"))) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(Json.getString(block, "text"));
            }
        }
        return text.toString();
    }

    // ------------------------------------------------------------------
    // Wire form
    // ------------------------------------------------------------------

    /**
     * Renders the {@code tools/call} result for a client on {@code protocolVersion}.
     *
     * <p>An empty content list is still emitted as an empty array rather than omitted: {@code
     * content} is a required field, and clients that validate strictly reject a result without it.
     */
    public JsonObject toJson(String protocolVersion) {
        JsonObject result = new JsonObject();
        JsonArray blocks = new JsonArray();
        for (JsonObject block : content) {
            blocks.add(block);
        }
        result.add("content", blocks);
        result.addProperty("isError", isError);
        if (structuredContent != null && McpProtocol.supportsToolStructuredContent(protocolVersion)) {
            result.add("structuredContent", structuredContent);
        }
        else if (structuredContent != null && !structuredInText) {
            // A client on an older protocol never sees structuredContent, so a result whose text is a
            // one-line summary of it reached that client as the summary alone: server_watch_blocks'
            // timeline (#210), and every other tool that writes its own text. The whole answer goes in
            // as text, after the summary.
            blocks.add(McpContent.text(Json.write(structuredContent)));
        }
        return result;
    }
}
