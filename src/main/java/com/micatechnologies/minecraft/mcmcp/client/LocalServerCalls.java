package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.McmcpConstants;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.protocol.JsonRpc;
import com.micatechnologies.minecraft.mcmcp.protocol.McpDispatcher;
import com.micatechnologies.minecraft.mcmcp.protocol.McpProtocol;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.server.integrated.IntegratedServer;

/**
 * Calls one of the integrated server's tools for this client, in singleplayer: what
 * {@link com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion#callServerTool} does on a
 * remote server, through a dispatcher of this client's own rather than the companion. It needs no server
 * endpoint to be switched on, and its calls go through every check a server call does (the governor,
 * health, the permission switches), as the endpoint caller.
 *
 * <p>Blocks until the call ends. Never call it on the client thread: its game-thread steps are the
 * server thread's, which the client thread does not run, but a tool may wait on frames.
 */
public final class LocalServerCalls {

    private static final AtomicLong IDS = new AtomicLong(1L);

    @Nullable
    private static McpDispatcher dispatcher;
    @Nullable
    private static McpSession session;
    @Nullable
    private static IntegratedServer builtFor;

    private LocalServerCalls() {
    }

    /** Whether there is an integrated server to call. */
    public static boolean available() {
        return Minecraft.getMinecraft().getIntegratedServer() != null;
    }

    /**
     * @param meta the calling agent's {@code CallerId.stamp()}, so its holds count as that agent's
     * @return the call's {@code result}
     * @throws IllegalStateException when there is no integrated server, or the call fails at the protocol level
     */
    public static synchronized JsonObject call(String name, JsonObject arguments, @Nullable JsonObject meta) {
        IntegratedServer server = Minecraft.getMinecraft().getIntegratedServer();
        if (server == null) {
            throw new IllegalStateException("There is no singleplayer world's server to ask for " + name + ".");
        }
        if (dispatcher == null || session == null || builtFor != server) {
            McpDispatcher built = new McpDispatcher(McmcpSide.SERVER, new ServerThreadBridge(),
                McmcpConfig.settingsFor(McmcpSide.SERVER).getGameThreadTimeoutMillis(), "");
            McpSession opened = new McpSession("mcmcp-client-local-" + IDS.getAndIncrement(), System.currentTimeMillis());
            JsonObject params = new JsonObject();
            params.addProperty("protocolVersion", McpProtocol.LATEST_VERSION);
            params.add("capabilities", new JsonObject());
            JsonObject clientInfo = new JsonObject();
            clientInfo.addProperty("name", "mcmcp-client");
            clientInfo.addProperty("version", McmcpConstants.MOD_VERSION);
            params.add("clientInfo", clientInfo);
            built.dispatch(opened, JsonRpc.request(new JsonPrimitive(IDS.getAndIncrement()), McpProtocol.METHOD_INITIALIZE,
                params));
            built.dispatch(opened, JsonRpc.notification(McpProtocol.NOTIFICATION_INITIALIZED, null));
            dispatcher = built;
            session = opened;
            builtFor = server;
        }
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", arguments);
        if (meta != null) {
            params.add("_meta", meta);
        }
        JsonObject reply = dispatcher.dispatch(session, JsonRpc.request(new JsonPrimitive(IDS.getAndIncrement()),
            McpProtocol.METHOD_TOOLS_CALL, params));
        JsonObject result = Json.getObject(reply, "result");
        if (result == null) {
            JsonObject error = Json.getObject(reply, "error");
            throw new IllegalStateException("The singleplayer server did not run " + name + ": "
                + Json.getString(error, "message", "no answer"));
        }
        return result;
    }
}
