package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.network.NetHandlerLoginClient;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.INetHandler;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Every network connection this client has open, so none is left running behind a world (#255).
 *
 * <h2>How a connection was left open</h2>
 *
 * A client connection's packets are read and handled on Netty's thread, not by the game loop:
 * {@code NetworkManager.channelRead0} hands each one to its handler at once, a keep-alive is answered
 * from there, and the rest are queued for the client thread through {@code addScheduledTask}. So a
 * connection nobody holds a reference to anymore goes on working by itself: it stays logged in, and
 * its packets keep landing in whatever {@code mc.world} is now. Nothing in Minecraft closes it; only
 * Netty's channel, and so the event loop, still holds it.
 *
 * <p>That is what {@code launchIntegratedServer} leaves behind. It calls {@code loadWorld(null)}, which
 * drops the player and with it the only reference to the server connection, but never closes the
 * channel; vanilla's own buttons never launch a world over a multiplayer one, since its Disconnect
 * button sends the quit first ({@code sendQuittingDisconnectingPacket}). MCMCP's world load did, and
 * the remote server's time packets went on being applied to the singleplayer world once a second.
 * A later {@code client_world_leave} closed only the connection the new world had, the one
 * {@code mc.world} knows, so nothing short of a restart closed the old one.
 *
 * <p>A connection still logging in is the same: {@code GuiConnecting} holds it, and replacing the
 * screen drops the reference while the login goes on and, when it completes, loads its world over
 * whatever is there.
 *
 * <h2>What this keeps</h2>
 *
 * A weak set of every connection seen: each one Forge announces when it starts its handshake
 * ({@code ClientConnectedToServerEvent}), the one a {@code GuiConnecting} on screen is logging in on,
 * and the one the player plays on. Weak because Netty holds an open channel's manager strongly, so an
 * entry lasts exactly as long as it can matter.
 */
@SideOnly(Side.CLIENT)
public final class ClientConnections {

    /** Every connection seen. Guarded by itself: Forge announces connections on Netty's thread. */
    private static final Map<NetworkManager, Boolean> SEEN = new WeakHashMap<>();

    /**
     * Login screens aborted, and until when to keep closing a connection their connector thread
     * makes after the abort: vanilla's Cancel button has the same race. Client thread only.
     */
    private static final Map<GuiConnecting, Long> ABORTED = new WeakHashMap<>();

    /** How long an aborted login is watched for a connection made after the abort. */
    private static final long ABORT_WATCH_MILLIS = 30_000L;

    /** {@code GuiConnecting.networkManager} and {@code .cancel}, by SRG name; null when not found. */
    @Nullable
    private static Field loginManagerField;
    @Nullable
    private static Field loginCancelField;
    private static boolean fieldsLookedUp;

    private static boolean registered;

    private ClientConnections() {
    }

    /** Subscribes to connection events and the client tick. Safe to call more than once. */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        MinecraftForge.EVENT_BUS.register(new Events());
        registered = true;
    }

    private static void note(@Nullable NetworkManager manager) {
        if (manager == null) {
            return;
        }
        synchronized (SEEN) {
            SEEN.put(manager, Boolean.TRUE);
        }
    }

    private static synchronized void lookUpFields() {
        if (fieldsLookedUp) {
            return;
        }
        fieldsLookedUp = true;
        // Private, so read by SRG name, which Forge maps to the development name when run unobfuscated.
        try {
            loginManagerField = ObfuscationReflectionHelper.findField(GuiConnecting.class, "field_146371_g");
        }
        catch (RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP cannot read GuiConnecting's connection; a login in progress is not "
                + "closed before a world is loaded", e);
        }
        try {
            loginCancelField = ObfuscationReflectionHelper.findField(GuiConnecting.class, "field_146373_h");
        }
        catch (RuntimeException e) {
            Mcmcp.LOGGER.warn("MCMCP cannot cancel GuiConnecting's connector", e);
        }
    }

    /** The connection a login screen is logging in on, or null when it has none yet. Client thread. */
    @Nullable
    private static NetworkManager loginOf(GuiConnecting screen) {
        lookUpFields();
        if (loginManagerField == null) {
            return null;
        }
        try {
            return (NetworkManager) loginManagerField.get(screen);
        }
        catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    /** The connection the player plays on, or null. Client thread. */
    @Nullable
    public static NetworkManager current(Minecraft mc) {
        NetHandlerPlayClient connection = mc.getConnection();
        return connection == null ? null : connection.getNetworkManager();
    }

    /** Every connection this client has open, the one the player plays on included. Client thread. */
    public static List<NetworkManager> open(Minecraft mc) {
        note(current(mc));
        if (mc.currentScreen instanceof GuiConnecting) {
            note(loginOf((GuiConnecting) mc.currentScreen));
        }
        List<NetworkManager> open = new ArrayList<>();
        synchronized (SEEN) {
            for (NetworkManager manager : SEEN.keySet()) {
                if (manager.isChannelOpen()) {
                    open.add(manager);
                }
            }
        }
        return open;
    }

    /**
     * Open connections other than the one the player plays on: a login in progress, or one left
     * running behind a world. Client thread.
     */
    public static List<NetworkManager> others(Minecraft mc) {
        NetworkManager current = current(mc);
        List<NetworkManager> others = open(mc);
        others.remove(current);
        return others;
    }

    /** {address, local, state} for each, for a reply. Client thread. */
    public static JsonArray describe(List<NetworkManager> managers) {
        JsonArray array = new JsonArray();
        for (NetworkManager manager : managers) {
            JsonObject json = new JsonObject();
            json.addProperty("address", String.valueOf(manager.getRemoteAddress()));
            json.addProperty("local", manager.isLocalChannel());
            json.addProperty("state", stateOf(manager.getNetHandler()));
            array.add(json);
        }
        return array;
    }

    private static String stateOf(@Nullable INetHandler handler) {
        if (handler instanceof NetHandlerPlayClient) {
            return "play";
        }
        if (handler instanceof NetHandlerLoginClient) {
            return "login";
        }
        return handler == null ? "handshake" : handler.getClass().getSimpleName();
    }

    /**
     * Aborts a login screen's connection the way its Cancel button does: the connector thread told
     * to stop, the connection closed. The screen stays watched for a while, since a connector thread
     * already past its check makes the connection after this. Client tick only: closing waits for
     * Netty, whose close posts Forge's disconnect event, and that must not wait on the scheduled-task
     * lock (see {@link ClientDeferredTasks}).
     *
     * @return 1 when a connection was closed, else 0
     */
    public static int abortLogin(GuiConnecting screen) {
        lookUpFields();
        if (loginCancelField != null) {
            try {
                loginCancelField.setBoolean(screen, true);
            }
            catch (IllegalAccessException | RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP could not cancel a connection being made", e);
            }
        }
        ABORTED.put(screen, System.currentTimeMillis() + ABORT_WATCH_MILLIS);
        NetworkManager manager = loginOf(screen);
        if (manager != null && manager.isChannelOpen()) {
            manager.closeChannel(new TextComponentString("Aborted"));
            return 1;
        }
        return 0;
    }

    /**
     * Closes every open connection but {@code keep}, a login on screen included, as the Cancel and
     * Disconnect buttons close theirs. Client tick only, for the reason {@link #abortLogin} is.
     *
     * @param keep the connection to leave alone, or null to close them all
     * @return how many were closed
     */
    public static int closeAllBut(Minecraft mc, @Nullable NetworkManager keep) {
        int closed = 0;
        if (mc.currentScreen instanceof GuiConnecting) {
            closed += abortLogin((GuiConnecting) mc.currentScreen);
        }
        for (NetworkManager manager : open(mc)) {
            if (manager == keep) {
                continue;
            }
            try {
                manager.closeChannel(new TextComponentString("Quitting"));
                closed++;
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP could not close a connection to "
                    + manager.getRemoteAddress(), e);
            }
        }
        return closed;
    }

    /** Closes a connection an aborted login's connector made after the abort. Client tick. */
    private static void closeLateLogins() {
        if (ABORTED.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<GuiConnecting, Long>> it = ABORTED.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<GuiConnecting, Long> entry = it.next();
            NetworkManager manager = loginOf(entry.getKey());
            if (manager != null && manager.isChannelOpen()) {
                manager.closeChannel(new TextComponentString("Aborted"));
                it.remove();
            }
            else if (now > entry.getValue()) {
                it.remove();
            }
        }
    }

    /** Nested so a second register() cannot subscribe twice. */
    public static class Events {

        @SubscribeEvent
        public void onConnected(FMLNetworkEvent.ClientConnectedToServerEvent event) {
            // Netty's thread. Only noted: nothing here may touch the game or block.
            note(event.getManager());
        }

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            Minecraft mc = Minecraft.getMinecraft();
            try {
                if (mc.currentScreen instanceof GuiConnecting) {
                    note(loginOf((GuiConnecting) mc.currentScreen));
                }
                note(current(mc));
                closeLateLogins();
            }
            catch (RuntimeException e) {
                // Never onto the client thread.
                Mcmcp.LOGGER.warn("MCMCP connection tracking failed", e);
            }
        }
    }
}
