package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.client.CPacketCustomPayload;
import net.minecraft.network.play.server.SPacketCustomPayload;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.common.network.internal.FMLProxyPacket;
import net.minecraftforge.fml.relauncher.Side;

/**
 * {@code client_send_payload}: a hand-made packet on a mod's own network channel, and what came back on
 * it (#224).
 *
 * <p>A mod's server-side checks on what clients send (op level, an index in range, a truncated
 * message) never fire through its own GUI, which only ever sends good messages. This sends exactly the
 * bytes given, as a modified client could, so those checks can be tested live. Gated by
 * {@code permissions.allowRawPayloads}, off by default: the packet reaches whatever server the client
 * is on.
 *
 * <p>Replies are read by a handler placed ahead of FML's own in the connection's pipeline for the
 * listening window, where a mod's packets are still the custom-payload packets they arrived as (or
 * FML's proxy packets, on a singleplayer world's in-memory connection), and passed on untouched.
 */
public final class ClientPayloadTools {

    /** A client-to-server payload over this disconnects the player. */
    static final int MAX_BYTES = 32_767;
    static final int MAX_LISTEN_MS = 10_000;
    /** The most reply bytes returned, all payloads together. */
    static final int MAX_REPLY_BYTES = 65_536;
    private static final AtomicInteger NEXT = new AtomicInteger();

    private ClientPayloadTools() {
    }

    public static void register() {
        McpRegistry.registerTool(McpTool.named("client_send_payload")
            .title("Send a raw mod packet")
            .description("Send one custom-payload packet on a mod's network channel to the server this client is "
                + "on, with exactly the bytes given, as a modified client could: to test that a mod's server "
                + "refuses a forged or malformed message (a non-op's request, an id out of range, a truncated "
                + "packet). For a SimpleNetworkWrapper channel the first byte is the message's discriminator. "
                + "Then listens 'listenMs' for payloads the server sends back on the channel and returns them "
                + "(base64); with no bytes it only listens. The channel must be registered on this client. Off "
                + "unless permissions.allowRawPayloads is set in the MCMCP config.")
            .schema(JsonSchema.object()
                .string("channel", "The mod's channel name, as it registered it.")
                .string("base64", "The payload, base64. At most " + MAX_BYTES + " bytes.")
                .string("hex", "The payload as hex instead, spaces allowed.")
                .integer("listenMs", "How long to collect payloads received on the channel afterwards. Default "
                    + "1000.", 0, MAX_LISTEN_MS)
                .required("channel")
                .build())
            .clientOnly()
            .destructive()
            .closedWorld()
            .offGameThread()
            .handler(ClientPayloadTools::send)
            .build());
    }

    private static ToolResult send(ToolContext context) throws Exception {
        if (!McmcpConfig.isAllowRawPayloads()) {
            return ToolResult.error("Sending raw payloads is off: permissions.allowRawPayloads in this client's "
                + "MCMCP config. It is meant for a dev environment, since the packet reaches whatever server "
                + "the client is on.");
        }
        final String channel = context.getString("channel", "").trim();
        if (channel.isEmpty()) {
            return ToolResult.error("'channel' names the mod's network channel.");
        }
        final byte[] bytes;
        try {
            bytes = payloadOf(context.getString("base64", null), context.getString("hex", null));
        }
        catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage() + " Nothing was sent.");
        }
        if (bytes != null && bytes.length > MAX_BYTES) {
            return ToolResult.error("That payload is " + bytes.length + " bytes; a client may send at most "
                + MAX_BYTES + ", and more disconnects the player. Nothing was sent.");
        }
        final int listenMs = context.getBoundedInt("listenMs", 1000, 0, MAX_LISTEN_MS);
        final List<byte[]> received = Collections.synchronizedList(new ArrayList<>());
        final String name = "mcmcp_payload_listen_" + NEXT.incrementAndGet();
        final Channel[] attached = {null};
        String refusal = context.onGameThread(() -> {
            NetHandlerPlayClient connection = Minecraft.getMinecraft().getConnection();
            if (connection == null) {
                return "This client is not connected to a server or world.";
            }
            if (!NetworkRegistry.INSTANCE.hasChannel(channel, Side.CLIENT)) {
                return "No channel '" + channel + "' is registered on this client; a mod's channel is the name "
                    + "it gave NetworkRegistry.newSimpleChannel or newEventDrivenChannel. Nothing was sent.";
            }
            Channel netty = connection.getNetworkManager().channel();
            if (listenMs > 0 && netty != null && netty.isOpen()) {
                String before = netty.pipeline().get("fml:packet_handler") != null ? "fml:packet_handler"
                    : "packet_handler";
                if (netty.pipeline().get(before) != null) {
                    netty.pipeline().addBefore(before, name, new Listener(channel, received));
                    attached[0] = netty;
                }
            }
            if (bytes != null) {
                connection.sendPacket(new CPacketCustomPayload(channel,
                    new PacketBuffer(Unpooled.wrappedBuffer(bytes))));
            }
            return null;
        });
        if (refusal != null) {
            return ToolResult.error(refusal);
        }
        if (attached[0] != null) {
            try {
                Thread.sleep(listenMs);
            }
            finally {
                final Channel netty = attached[0];
                netty.eventLoop().execute(() -> {
                    if (netty.pipeline().get(name) != null) {
                        netty.pipeline().remove(name);
                    }
                });
            }
        }
        JsonObject json = new JsonObject();
        json.addProperty("channel", channel);
        json.addProperty("sentBytes", bytes == null ? 0 : bytes.length);
        json.addProperty("listenedMs", attached[0] == null ? 0 : listenMs);
        JsonArray replies = new JsonArray();
        int total = 0;
        int dropped = 0;
        synchronized (received) {
            for (byte[] reply : received) {
                if (total + reply.length > MAX_REPLY_BYTES) {
                    dropped++;
                    continue;
                }
                total += reply.length;
                JsonObject item = new JsonObject();
                item.addProperty("bytes", reply.length);
                item.addProperty("base64", Base64.getEncoder().encodeToString(reply));
                if (reply.length > 0) {
                    item.addProperty("discriminator", reply[0] & 0xFF);
                }
                replies.add(item);
            }
        }
        json.add("received", replies);
        if (dropped > 0) {
            json.addProperty("receivedDropped", dropped);
        }
        return ToolResult.structured(json);
    }

    /** The bytes given as base64 or hex, or null for none. */
    @Nullable
    static byte[] payloadOf(@Nullable String base64, @Nullable String hex) {
        if (base64 != null && hex != null) {
            throw new IllegalArgumentException("Give 'base64' or 'hex', not both.");
        }
        if (base64 != null) {
            try {
                return Base64.getDecoder().decode(base64.trim());
            }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("'base64' is not base64: " + e.getMessage() + ".");
            }
        }
        if (hex == null) {
            return null;
        }
        String digits = hex.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (digits.startsWith("0x")) {
            digits = digits.substring(2);
        }
        if (digits.length() % 2 != 0 || !digits.matches("[0-9a-f]*")) {
            throw new IllegalArgumentException("'hex' is pairs of hex digits, such as \"00 2a ff\".");
        }
        byte[] bytes = new byte[digits.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(digits.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    /** Notes the payloads on one channel as they pass, and passes everything on. Event loop only. */
    private static final class Listener extends ChannelInboundHandlerAdapter {
        private final String channel;
        private final List<byte[]> into;

        Listener(String channel, List<byte[]> into) {
            this.channel = channel;
            this.into = into;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) throws Exception {
            try {
                if (message instanceof SPacketCustomPayload) {
                    SPacketCustomPayload packet = (SPacketCustomPayload) message;
                    if (channel.equals(packet.getChannelName())) {
                        into.add(copy(packet.getBufferData()));
                    }
                }
                else if (message instanceof FMLProxyPacket) {
                    FMLProxyPacket packet = (FMLProxyPacket) message;
                    if (channel.equals(packet.channel())) {
                        into.add(copy(packet.payload()));
                    }
                }
            }
            catch (RuntimeException e) {
                // Noting a reply must never stop it reaching the game.
            }
            super.channelRead(context, message);
        }

        private static byte[] copy(ByteBuf buffer) {
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), bytes);
            return bytes;
        }
    }
}
