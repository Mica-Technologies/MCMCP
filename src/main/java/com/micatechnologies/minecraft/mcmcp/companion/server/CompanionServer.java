package com.micatechnologies.minecraft.mcmcp.companion.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.McmcpConstants;
import com.micatechnologies.minecraft.mcmcp.McmcpEndpoints;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionAccess;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionHandshake;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionPolicy;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionProtocol;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionProtocolException;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionReassembler;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.protocol.JsonRpc;
import com.micatechnologies.minecraft.mcmcp.protocol.JsonRpcException;
import com.micatechnologies.minecraft.mcmcp.protocol.McpDispatcher;
import com.micatechnologies.minecraft.mcmcp.protocol.McpProtocol;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import com.micatechnologies.minecraft.mcmcp.transport.McpEndpoint;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.PacketBuffer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLEventChannel;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.common.network.internal.FMLProxyPacket;
import net.minecraftforge.server.permission.DefaultPermissionLevel;
import net.minecraftforge.server.permission.PermissionAPI;

/**
 * The server half of the companion: MCMCP on a server reached through its players' game
 * connections instead of a port.
 *
 * <h2>What it serves</h2>
 *
 * The same thing the server endpoint does, through the same dispatcher class: MCP, with the
 * server-side tool catalogue, filtered per player by {@link CompanionPolicy}. A player's client
 * forwards JSON-RPC here unchanged and gets the replies back. Nothing listens: no port, no link.
 *
 * <h2>Who it serves</h2>
 *
 * A player on the companion allowlist, for the classes of call whose {@code mcmcp.companion.*}
 * permission nodes they hold, while the companion is enabled. Identity comes only from the connection
 * a frame arrived on. Grants are checked at hello and again every few seconds, so allowing, revoking,
 * turning the companion off or a permission changing hands takes effect without anyone rejoining.
 *
 * <h2>Threads</h2>
 *
 * Frames arrive on the netty thread and are only reassembled there. Access is decided on the server
 * thread, where the permission check is safe. MCP messages run on a small worker pool, never the
 * netty thread or the server thread: a tool waits on the server thread and must not be waiting from
 * it. Replies go out from the server thread, a budget per tick.
 */
public final class CompanionServer {

    /** Ticks between re-checks of every connected player's grants: five seconds. */
    private static final int REGRANT_TICKS = 100;

    /** At most one operator notice per player per this long. */
    private static final long NOTICE_INTERVAL_MILLIS = 10_000L;

    private static final AtomicInteger WORKER_COUNT = new AtomicInteger();

    @Nullable
    private static FMLEventChannel channel;

    @Nullable
    private static volatile McpDispatcher dispatcher;

    @Nullable
    private static volatile ExecutorService workers;

    /** Threads for event waits only (see {@code CompanionPolicy.WAIT_CALLS}); they block, the workers must not. */
    private static volatile ExecutorService waiters;

    /**
     * Threads for probes only (see {@code CompanionPolicy.isProbeCall}): with the four workers busy
     * with long calls, a probe counted apart but queued behind them was no quicker (#210).
     */
    private static volatile ExecutorService probers;

    /** Threads for calls that only wait (see {@code CompanionPolicy.isIdleCall}): chunks, a tick, a job (#272). */
    private static volatile ExecutorService idlers;

    /** Ends companion calls' waits for a slot. */
    @Nullable
    private static volatile java.util.concurrent.ScheduledExecutorService slotTimer;

    /** Refuses every call whose wait for one of its player's slots is over. Slot timer thread. */
    private static void expireSlots() {
        try {
            long now = System.currentTimeMillis();
            for (CompanionPeer peer : PEERS.values()) {
                for (com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket : peer.slots.expire(now)) {
                    Runnable refused = ticket.refused;
                    if (refused != null) {
                        refused.run();
                    }
                }
            }
        }
        catch (RuntimeException e) {
            // A scheduled task that throws is never run again: keep the timer alive.
            Mcmcp.LOGGER.debug("MCMCP companion slot timer", e);
        }
    }

    private static final Map<UUID, CompanionPeer> PEERS = new ConcurrentHashMap<>();

    private static int ticks;

    private CompanionServer() {
    }

    /** Registers the channel. Both sides: the client half listens on the same channel. */
    public static void preInit() {
        channel = NetworkRegistry.INSTANCE.newEventDrivenChannel(CompanionProtocol.CHANNEL);
        channel.register(new PacketHandler());
        MinecraftForge.EVENT_BUS.register(new Lifecycle());
    }

    /**
     * Registers a permission node per class of call. Permission nodes can only be registered from init
     * on. Console authority is granted to nobody by default: running as oneself already carries an
     * operator's own command rights, and console authority is a deliberate grant through a permission
     * mod.
     */
    public static void init() {
        node(Principal.CLASS_READ, DefaultPermissionLevel.OP, "Read world and player state through the MCMCP companion.");
        node(Principal.CLASS_WRITE, DefaultPermissionLevel.OP,
            "Write blocks, restore undo points and move players through the MCMCP companion.");
        node(Principal.CLASS_COMMAND, DefaultPermissionLevel.OP,
            "Run commands as yourself, and message players, through the MCMCP companion.");
        node(Principal.CLASS_LOAD, DefaultPermissionLevel.OP,
            "Keep chunks loaded through the MCMCP companion (server_keep_loaded, load: true), within the "
                + "chunk-loading limits in the MCMCP config.");
        node(Principal.CLASS_USE, DefaultPermissionLevel.OP,
            "Use items on blocks and activate blocks from any distance through the MCMCP companion "
                + "(server_use_item_on_block, server_activate_block). Protection mods still apply.");
        node(Principal.CLASS_PROFILE, DefaultPermissionLevel.OP,
            "Profile the server through the MCMCP companion (game_cpu_sample, server_profile_ticking, "
                + "server_profile_sections, server_census). A profile costs tick time while it runs.");
        node(Principal.CLASS_LOGS, DefaultPermissionLevel.OP,
            "Read the server's log through the MCMCP companion (game_read_log), with network addresses "
                + "masked. The log holds every player's chat and commands.");
        // NONE, not OP: an import replaces whole chunks a region file at a time, so even an operator has
        // it only once it is granted on purpose (#260).
        node(Principal.CLASS_REGIONS, DefaultPermissionLevel.NONE,
            "Import, export and regenerate whole chunks through the MCMCP companion (server_import_regions, "
                + "server_export_regions, server_regen_chunks, game_put_file), and list and remove the player's own "
                + "exports (server_list_exports, server_remove_export). An import replaces up to a region "
                + "file of chunks a call, with a backup server_undo restores.");
        node(Principal.CLASS_OTHERS, DefaultPermissionLevel.OP,
            "Name players other than yourself in MCMCP companion tools (state, inventory, teleport, asPlayer).");
        node(Principal.CLASS_CONSOLE, DefaultPermissionLevel.NONE,
            "Run commands through the MCMCP companion with the server console's authority.");
    }

    private static void node(String callClass, DefaultPermissionLevel level, String description) {
        PermissionAPI.registerNode(CompanionPolicy.NODE_PREFIX + callClass, level,
            description + " The player must also be on companion.allowedPlayers in the MCMCP config.");
    }

    public static FMLEventChannel channel() {
        if (channel == null) {
            throw new IllegalStateException("The companion channel is registered in preInit");
        }
        return channel;
    }

    /** Builds the dispatcher and workers, and resolves names on the allowlist to UUIDs. */
    public static synchronized void serverStarting(MinecraftServer server) {
        McpDispatcher built = new McpDispatcher(McmcpSide.SERVER, new ServerThreadBridge(),
            McmcpConfig.settingsFor(McmcpSide.SERVER).getGameThreadTimeoutMillis(),
            // The endpoint's own text says commands run with server authority, which a companion
            // caller's do not unless they hold the console class (#217).
            McpEndpoint.instructionsFor(McmcpSide.SERVER) + "\n\nYou reach this server through a player's game "
                + "connection (the MCMCP companion), with that player's access. A command with no asPlayer runs "
                + "as that player, not the console, unless an operator has granted them "
                + CompanionPolicy.NODE_PREFIX + Principal.CLASS_CONSOLE + ".");
        built.setJournal(McmcpEndpoints.journal(McmcpSide.SERVER));
        built.setFilter(new CompanionPolicy());
        // Replies leave on the server's tick; while it is stalled the watchdog's thread sends them.
        com.micatechnologies.minecraft.mcmcp.game.ServerWatchdog.setWhileStalled(CompanionServer::flushOffTick);
        dispatcher = built;
        workers = Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "MCMCP-companion-" + WORKER_COUNT.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        waiters = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "MCMCP-companion-wait-" + WORKER_COUNT.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        idlers = Executors.newFixedThreadPool(24, runnable -> {
            Thread thread = new Thread(runnable, "MCMCP-companion-idle-" + WORKER_COUNT.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        probers = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "MCMCP-companion-probe-" + WORKER_COUNT.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        // Refuses calls whose wait for a slot is over (#234).
        java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "MCMCP-companion-slots");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleAtFixedRate(CompanionServer::expireSlots, 250L, 250L, java.util.concurrent.TimeUnit.MILLISECONDS);
        slotTimer = timer;
        resolveAllowlist(server);
    }

    /** Ends every peer and the workers. */
    public static synchronized void serverStopping() {
        for (CompanionPeer peer : PEERS.values()) {
            peer.close();
        }
        PEERS.clear();
        ExecutorService pool = workers;
        ExecutorService waiting = waiters;
        ExecutorService probing = probers;
        ExecutorService idling = idlers;
        java.util.concurrent.ScheduledExecutorService timer = slotTimer;
        slotTimer = null;
        if (timer != null) {
            timer.shutdownNow();
        }
        workers = null;
        waiters = null;
        probers = null;
        idlers = null;
        dispatcher = null;
        if (idling != null) {
            idling.shutdownNow();
        }
        if (pool != null) {
            pool.shutdownNow();
        }
        if (probing != null) {
            probing.shutdownNow();
        }
        if (waiting != null) {
            waiting.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // Access
    // ------------------------------------------------------------------

    /** The classes {@code player} holds now. Server thread. */
    static Set<String> grantsFor(EntityPlayerMP player) {
        boolean allowlisted = CompanionAccess.isAllowlisted(player.getUniqueID(), player.getName(),
            McmcpConfig.getCompanionAllowedPlayers());
        // The regions class is also held by a player named in companion.regionPlayers, for a server with
        // no permission mod to grant the node. The allowlist is still needed first.
        boolean regionPlayer = allowlisted && CompanionAccess.isAllowlisted(player.getUniqueID(), player.getName(),
            McmcpConfig.getCompanionRegionPlayers());
        String regionsNode = CompanionPolicy.NODE_PREFIX + Principal.CLASS_REGIONS;
        return CompanionPolicy.grants(McmcpConfig.isCompanionEnabled(), allowlisted,
            node -> PermissionAPI.hasPermission(player, node) || (regionPlayer && regionsNode.equals(node)));
    }

    /**
     * Why {@code player} holds nothing. The reasons name what to ask an operator for, never who else
     * is allowed.
     */
    static String refusalFor(EntityPlayerMP player) {
        if (!McmcpConfig.isCompanionEnabled()) {
            return "The MCMCP companion is turned off on this server.";
        }
        if (!CompanionAccess.isAllowlisted(player.getUniqueID(), player.getName(),
            McmcpConfig.getCompanionAllowedPlayers())) {
            return "You are not on this server's MCMCP companion allowlist. Ask an operator to run "
                + "/mcmcp companion allow " + player.getName() + ".";
        }
        return "You hold none of the " + CompanionPolicy.NODE_PREFIX + "* permission nodes on this server.";
    }

    /**
     * Brings one player's grants up to date and tells their client what changed: a welcome when access
     * is newly granted, a bye when it is gone, a tool-list change when it shrank or grew. Server thread.
     */
    private static void regrant(CompanionPeer peer, @Nullable EntityPlayerMP player, boolean answeringHello) {
        if (peer.isBroken()) {
            return;
        }
        Set<String> granted = player == null ? Collections.emptySet() : grantsFor(player);
        boolean wasGranted = peer.isGranted();
        boolean changed = peer.principal.setClasses(granted);
        if (granted.isEmpty()) {
            String reason = player == null ? "You left the server." : refusalFor(player);
            if (wasGranted) {
                peer.closeSessions();
                com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.releaseCaller("player:" + peer.playerId, true,
                    "its player lost companion access");
                com.micatechnologies.minecraft.mcmcp.tools.ServerPlayerLeaseTools.holderGoneLater("player:" + peer.playerId);
                send(peer, CompanionProtocol.TYPE_BYE, CompanionHandshake.bye(reason));
                Mcmcp.LOGGER.info("MCMCP companion: " + peer.playerName + " no longer has access: " + reason);
            }
            else if (answeringHello) {
                send(peer, CompanionProtocol.TYPE_WELCOME, CompanionHandshake.refused(McmcpConstants.MOD_VERSION, reason));
                Mcmcp.LOGGER.info("MCMCP companion: refused " + peer.playerName + ": " + reason);
            }
            return;
        }
        if (!wasGranted || answeringHello) {
            send(peer, CompanionProtocol.TYPE_WELCOME, CompanionHandshake.granted(McmcpConstants.MOD_VERSION, granted));
            Mcmcp.LOGGER.info("MCMCP companion: " + peer.playerName + " connected with " + granted);
        }
        else if (changed) {
            for (McpSession session : peer.sessions()) {
                session.enqueue(JsonRpc.notification(McpProtocol.NOTIFICATION_TOOLS_LIST_CHANGED, null));
            }
            Mcmcp.LOGGER.info("MCMCP companion: " + peer.playerName + "'s access is now " + granted);
        }
    }

    /**
     * Re-checks every player who has asked for the companion. Called after the allowlist or the
     * enabled switch changes, so the change is immediate. Server thread.
     */
    public static void accessChanged() {
        MinecraftServer server = ServerThreadBridge.server();
        if (server == null) {
            return;
        }
        for (CompanionPeer peer : PEERS.values()) {
            if (peer.isHelloReceived()) {
                regrant(peer, server.getPlayerList().getPlayerByUUID(peer.playerId), false);
            }
        }
    }

    /**
     * Replaces names on the allowlist with UUIDs from the server's profile cache, so an entry keeps
     * meaning the same player after a name change. Names it cannot resolve stay as they are and still
     * match by name.
     */
    static void resolveAllowlist(MinecraftServer server) {
        List<String> allowed = resolveNames(server, McmcpConfig.getCompanionAllowedPlayers(), "allowlist");
        if (allowed != null) {
            McmcpConfig.setCompanionAllowedPlayers(allowed);
        }
        List<String> regions = resolveNames(server, McmcpConfig.getCompanionRegionPlayers(), "regions list");
        if (regions != null) {
            McmcpConfig.setCompanionRegionPlayers(regions);
        }
    }

    /** {@code entries} with names turned into UUIDs where the profile cache knows them, or null when none were. */
    @Nullable
    private static List<String> resolveNames(MinecraftServer server, List<String> entries, String listName) {
        List<String> resolved = new ArrayList<>(entries.size());
        boolean changed = false;
        for (String entry : entries) {
            String value = entry.trim();
            if (value.isEmpty() || looksLikeUuid(value)) {
                resolved.add(value);
                continue;
            }
            GameProfile profile = server.getPlayerProfileCache().getGameProfileForUsername(value);
            if (profile != null && profile.getId() != null) {
                resolved.add(profile.getId().toString());
                changed = true;
                Mcmcp.LOGGER.info("MCMCP companion: " + listName + " entry '" + value + "' is " + profile.getId());
            }
            else {
                resolved.add(value);
            }
        }
        return changed ? resolved : null;
    }

    static boolean looksLikeUuid(String value) {
        try {
            UUID.fromString(value);
            return value.length() == 36;
        }
        catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Operator controls
    // ------------------------------------------------------------------

    /** Drops one player's companion state; their running calls are cancelled. */
    public static void drop(UUID playerId) {
        CompanionPeer peer = PEERS.remove(playerId);
        if (peer != null) {
            // Nobody is left to answer: their waiting calls are dropped with the connection.
            peer.slots.clearWaiting();
            peer.close();
        }
    }

    /** A snapshot for status reports: who is connected, with what, and how much is queued for them. */
    public static JsonObject status() {
        JsonObject json = new JsonObject();
        json.addProperty("enabled", McmcpConfig.isCompanionEnabled());
        json.addProperty("allowedPlayers", McmcpConfig.getCompanionAllowedPlayers().size());
        json.addProperty("regionPlayers", McmcpConfig.getCompanionRegionPlayers().size());
        JsonArray peers = new JsonArray();
        for (CompanionPeer peer : PEERS.values()) {
            if (!peer.isHelloReceived()) {
                continue;
            }
            JsonObject entry = new JsonObject();
            entry.addProperty("player", peer.playerName);
            entry.add("classes", Json.arrayOfStrings(peer.principal.getClasses()));
            entry.addProperty("sessions", peer.sessions().size());
            entry.addProperty("runningCalls", peer.slots.runningCount());
            entry.addProperty("waitingCalls", peer.slots.waitingCount());
            // Who holds the call slots and who waits for one (#234).
            entry.add("callSlots", peer.slots.toJson(System.currentTimeMillis()));
            entry.addProperty("queuedBytes", peer.outbox.queuedBytes());
            peers.add(entry);
        }
        json.add("players", peers);
        return json;
    }

    // ------------------------------------------------------------------
    // Inbound
    // ------------------------------------------------------------------

    private static void onFrame(EntityPlayerMP player, byte[] frame) {
        UUID id = player.getUniqueID();
        CompanionPeer peer = PEERS.computeIfAbsent(id, key -> new CompanionPeer(key, player.getName(),
            McmcpConfig.getCompanionMaxMessageBytes(), McmcpConfig.getCompanionMaxOpenMessages()));
        if (peer.isBroken()) {
            return;
        }
        CompanionReassembler.Message message;
        try {
            message = peer.reassembler.accept(frame);
        }
        catch (CompanionProtocolException e) {
            Mcmcp.LOGGER.warn("MCMCP companion: dropping " + player.getName() + "'s companion session: "
                + e.getMessage());
            peer.markBroken();
            peer.close();
            return;
        }
        if (message == null) {
            return;
        }
        switch (message.type) {
            case CompanionProtocol.TYPE_HELLO:
                onHello(peer, message.bytes);
                break;
            case CompanionProtocol.TYPE_MCP:
                onMcp(peer, message.bytes);
                break;
            case CompanionProtocol.TYPE_BYE:
                onBye(peer, message.bytes);
                break;
            case CompanionProtocol.TYPE_INPUT:
                // Only ever about the sender's own player: all a client can do with it is make its
                // own player wait.
                com.micatechnologies.minecraft.mcmcp.mcp.HumanPresence.get().note(peer.playerName,
                    System.currentTimeMillis());
                break;
            default:
                // A newer client's message type this build does not know. Ignored, not fatal.
                break;
        }
    }

    private static void onHello(final CompanionPeer peer, byte[] bytes) {
        final JsonObject hello = CompanionHandshake.parse(bytes);
        final MinecraftServer server = ServerThreadBridge.server();
        if (server == null) {
            return;
        }
        // Decided on the server thread: the permission handler may read the player list.
        server.addScheduledTask(() -> {
            peer.markHelloReceived();
            if (CompanionHandshake.protocolOf(hello) != CompanionProtocol.VERSION) {
                send(peer, CompanionProtocol.TYPE_WELCOME, CompanionHandshake.refused(McmcpConstants.MOD_VERSION,
                    "This server's MCMCP speaks companion protocol " + CompanionProtocol.VERSION
                        + " and your client speaks " + CompanionHandshake.protocolOf(hello)
                        + ". Update whichever MCMCP is older."));
                return;
            }
            if (dispatcher == null) {
                send(peer, CompanionProtocol.TYPE_WELCOME,
                    CompanionHandshake.refused(McmcpConstants.MOD_VERSION, "The server is not ready."));
                return;
            }
            regrant(peer, server.getPlayerList().getPlayerByUUID(peer.playerId), true);
            com.micatechnologies.minecraft.mcmcp.game.Estop.Stop stop = com.micatechnologies.minecraft.mcmcp.game.Estop.current();
            if (stop != null && stop.source == com.micatechnologies.minecraft.mcmcp.game.Estop.Source.LOCAL) {
                send(peer, CompanionProtocol.TYPE_ESTOP, CompanionHandshake.bytes(stop.toJson()));
            }
        });
    }

    /**
     * Tells every client that has said hello about the server's emergency stop, set or lifted, so
     * their MCMCP stops driving their players too. Sent whether or not the player has companion
     * access: an agent driving a player by keyboard needs stopping as much as one using server tools.
     */
    public static void broadcastEstop(@Nullable com.micatechnologies.minecraft.mcmcp.game.Estop.Stop stop) {
        byte[] message = CompanionHandshake.bytes(stop == null ? new JsonObject() : stop.toJson());
        for (CompanionPeer peer : PEERS.values()) {
            if (peer.isHelloReceived() && !peer.isBroken()) {
                send(peer, CompanionProtocol.TYPE_ESTOP, message);
            }
        }
    }

    /** Closes a player's companion sessions, cancelling their calls. @return false if they had none */
    public static boolean closeSessions(String playerName) {
        for (CompanionPeer peer : PEERS.values()) {
            if (peer.playerName.equalsIgnoreCase(playerName)) {
                peer.closeSessions();
                return true;
            }
        }
        return false;
    }

    /** Queues an MCP notification on one player's companion sessions. */
    public static void notifyPlayer(UUID playerId, JsonObject notification) {
        CompanionPeer peer = PEERS.get(playerId);
        if (peer == null) {
            return;
        }
        for (McpSession session : peer.sessions()) {
            session.enqueue(notification);
        }
    }

    private static void onMcp(final CompanionPeer peer, byte[] bytes) {
        final McpDispatcher handler = dispatcher;
        ExecutorService pool = workers;
        if (handler == null || pool == null) {
            return;
        }
        JsonElement parsed;
        try {
            parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8));
        }
        catch (RuntimeException e) {
            return;
        }
        if (parsed == null || !parsed.isJsonObject()) {
            return;
        }
        JsonObject envelope = parsed.getAsJsonObject();
        final String key = Json.getString(envelope, CompanionProtocol.FIELD_SESSION);
        final JsonObject message = Json.getObject(envelope, CompanionProtocol.FIELD_MESSAGE);
        if (key == null || message == null) {
            return;
        }
        if (!peer.isGranted()) {
            // Access went between the client sending and this arriving: answer, so nothing waits.
            refuse(peer, key, message, "You no longer have MCMCP companion access on this server.");
            return;
        }
        boolean fresh = peer.existingSession(key) == null;
        final McpSession session = peer.session(key, McmcpConfig.getCompanionMaxSessionsPerPlayer());
        if (session == null) {
            // Every one of the player's sessions has a call running: closing one would cancel it (#211).
            JsonObject busy = new JsonObject();
            busy.addProperty("reason", "limit");
            busy.addProperty("limit", "companion.maxSessionsPerPlayer");
            busy.addProperty("retryAfterMs", 1000);
            refuse(peer, key, message, "All " + McmcpConfig.getCompanionMaxSessionsPerPlayer() + " of your MCP "
                + "sessions on this server (companion.maxSessionsPerPlayer) have a call running, every agent and "
                + "script of yours counted together, so none was closed to open this one. Nothing was done; "
                + "retry after busy.retryAfterMs, or reuse one session per script.", Json.obj("busy", busy));
            return;
        }
        session.touch(System.currentTimeMillis());
        if (fresh && !McpProtocol.METHOD_INITIALIZE.equals(JsonRpc.getMethod(message))) {
            // A client session this server evicted (past maxSessionsPerPlayer) and the client still
            // uses. It initialized long ago; treating the new one as initialized beats refusing every
            // call on it with "not initialized", which the client cannot recover from.
            session.applyInitialize(McpProtocol.LATEST_VERSION, new JsonObject(), new JsonObject());
            session.markInitialized();
        }
        if (McpProtocol.NOTIFICATION_CANCELLED.equals(JsonRpc.getMethod(message))) {
            // A call still waiting for a slot is not in flight, so the dispatcher cannot find it: taken
            // out of the queue here, and answered as cancelled, as a running one would be (#234).
            JsonElement requestId = Json.getObjectOrEmpty(message, "params").get("requestId");
            if (requestId != null) {
                for (com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket
                    : peer.slots.removeWaiting(key, requestId.toString())) {
                    peer.outbox.offer(CompanionProtocol.TYPE_MCP, CompanionHandshake.bytes(CompanionPeer.envelope(key,
                        JsonRpc.error(requestId, JsonRpcException.REQUEST_CANCELLED,
                            "Request cancelled while it waited for a companion call slot"))), Long.MAX_VALUE);
                }
            }
        }
        if (JsonRpc.isNotification(message) || JsonRpc.isResponse(message)) {
            // In arrival order, on this thread: on the pool an 'initialized' could be overtaken by the
            // request behind it, and a 'cancelled' could wait behind the call it cancels.
            handler.dispatch(session, message);
            return;
        }
        final boolean toolCall = McpProtocol.METHOD_TOOLS_CALL.equals(JsonRpc.getMethod(message));
        // A return teleport, a lease, a release or a stop is counted apart from the calls doing the
        // work, so a full set of those cannot strand a player or keep a stop out (#194).
        final String toolName = toolCall
            ? Json.getString(Json.getObjectOrEmpty(message, "params"), "name", null) : null;
        final boolean wait = toolCall && CompanionPolicy.isWaitCall(toolName);
        if (wait) {
            ExecutorService waiting = waiters;
            if (waiting != null) {
                pool = waiting;
            }
            if (peer.runningWaits.incrementAndGet() > CompanionPolicy.MAX_WAITS_PER_PLAYER) {
                peer.runningWaits.decrementAndGet();
                JsonObject busy = new JsonObject();
                busy.addProperty("reason", "limit");
                busy.addProperty("retryAfterMs", 5000);
                refuse(peer, key, message, "You already have " + CompanionPolicy.MAX_WAITS_PER_PLAYER
                    + " event waits open on this server, every agent of yours counted together. Nothing "
                    + "was done; retry after busy.retryAfterMs, or share one subscription.",
                    Json.obj("busy", busy));
                return;
            }
        }
        // A probe of one block or one number has an allowance of its own too, so a monitoring loop is
        // not starved by its player's long calls (#210).
        final boolean probe = toolCall && !wait && CompanionPolicy.isProbeCall(toolName,
            Json.getObject(Json.getObjectOrEmpty(message, "params"), "arguments"));
        if (probe) {
            ExecutorService probing = probers;
            if (probing != null) {
                pool = probing;
            }
        }
        final boolean control = toolCall && CompanionPolicy.isControlCall(toolName);
        // Waiting for chunks, a tick or a job is not work: it takes no working slot and no worker (#272).
        final boolean idle = toolCall && !wait && !probe && !control && CompanionPolicy.isIdleCall(toolName,
            Json.getObject(Json.getObjectOrEmpty(message, "params"), "arguments"));
        if (idle) {
            ExecutorService idling = idlers;
            if (idling != null) {
                pool = idling;
            }
        }
        if (toolCall && !wait && !control && !probe && !idle) {
            // The player's ordinary call slots, shared fairly between their agents and scripts (#234).
            admitToSlot(peer, key, message, session, toolName, pool);
            return;
        }
        final java.util.concurrent.atomic.AtomicInteger running = wait ? peer.runningWaits
            : control ? peer.runningControlCalls : idle ? peer.runningIdleCalls : peer.runningProbeCalls;
        if (toolCall && !wait && running.incrementAndGet() > McmcpConfig.getCompanionMaxConcurrentCalls()) {
            running.decrementAndGet();
            // Said as busy with a wait, like every other refusal that passes on its own: as bare text
            // a caller could not tell it from a refusal that would never clear.
            JsonObject busy = new JsonObject();
            busy.addProperty("reason", "limit");
            busy.addProperty("limit", CompanionPolicy.LIMIT_CONCURRENT_CALLS);
            busy.addProperty("retryAfterMs", 1000);
            refuse(peer, key, message, "You already have " + McmcpConfig.getCompanionMaxConcurrentCalls()
                + " companion calls running on this server (companion.maxConcurrentCalls), every agent of yours "
                + "counted together. Nothing was done; retry after busy.retryAfterMs.", Json.obj("busy", busy));
            return;
        }
        try {
            pool.execute(() -> {
                try {
                    JsonObject response = handler.dispatch(session, message);
                    if (response != null) {
                        reply(peer, key, response, session);
                        if (toolCall) {
                            audit(peer, message, response);
                        }
                    }
                }
                finally {
                    if (toolCall) {
                        running.decrementAndGet();
                    }
                }
            });
        }
        catch (RejectedExecutionException e) {
            if (toolCall) {
                running.decrementAndGet();
            }
        }
    }

    /** The most a call may ask to wait for a slot, in seconds. */
    static final int MAX_SLOT_WAIT_SECONDS = 100;

    /**
     * Gives an ordinary tool call one of its player's slots, now or when its turn comes (#234), or
     * refuses it when its wait ends first. Its priority and wait come from {@code _meta}
     * ({@code "mcmcp/priority"}, {@code "mcmcp/slotWaitSeconds"}), its caller from the call as a hold's.
     */
    private static void admitToSlot(final CompanionPeer peer, final String key, final JsonObject message,
                                    final McpSession session, final String toolName, final ExecutorService pool) {
        final McpDispatcher handler = dispatcher;
        JsonObject params = Json.getObjectOrEmpty(message, "params");
        JsonObject meta = Json.getObjectOrEmpty(params, "_meta");
        com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Priority priority =
            com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Priority.parse(
                Json.getString(meta, "mcmcp/priority", null));
        int waitSeconds = Math.max(0, Math.min(MAX_SLOT_WAIT_SECONDS, Json.getInt(meta, "mcmcp/slotWaitSeconds",
            McmcpConfig.getCompanionSlotWaitSeconds())));
        com.micatechnologies.minecraft.mcmcp.mcp.CallerId caller =
            com.micatechnologies.minecraft.mcmcp.mcp.CallerId.of(session, params);
        // A companion session's id starts with the player's UUID, so a caller with no orchestrator stamp
        // (a script on the client's own endpoint) is named by its session key instead, to be told apart.
        String label = caller.id().startsWith("session:")
            ? session.describeClient() + " (session " + (key.length() > 8 ? key.substring(0, 8) : key) + ")"
            : caller.label();
        final int capacity = McmcpConfig.getCompanionMaxConcurrentCalls();
        final com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket[] self = {null};
        final com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket =
            new com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket(caller.id(), label,
                toolName == null ? "?" : toolName, priority, System.currentTimeMillis(), waitSeconds * 1000L, () -> {
                    try {
                        pool.execute(() -> runInSlot(peer, key, message, session, handler, self[0], capacity));
                    }
                    catch (RejectedExecutionException e) {
                        startAll(peer.slots.finished(self[0], capacity, System.currentTimeMillis()));
                    }
                });
        self[0] = ticket;
        ticket.sessionKey = key;
        JsonElement id = JsonRpc.getId(message);
        ticket.requestId = id == null ? null : id.toString();
        ticket.refused =() -> refuse(peer, key, message, slotRefusal(peer, capacity, ticket),
            Json.obj("busy", slotBusy(ticket)));
        List<com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket> start =
            peer.slots.offer(ticket, capacity, System.currentTimeMillis());
        startAll(start);
        if (!start.contains(ticket) && !peer.slots.isWaiting(ticket)) {
            ticket.refused.run();
        }
    }

    private static void startAll(List<com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket> tickets) {
        for (com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket : tickets) {
            ticket.start.run();
        }
    }

    /** Worker thread: one slotted call, its slot handed on when it ends. */
    private static void runInSlot(CompanionPeer peer, String key, JsonObject message, McpSession session,
                                  McpDispatcher handler,
                                  com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket,
                                  int capacity) {
        try {
            JsonObject response = handler.dispatch(session, message);
            if (response != null) {
                long waited = ticket.waitedMillis(System.currentTimeMillis());
                JsonObject result = Json.getObject(response, "result");
                if (result != null && waited >= 50L) {
                    // How long it waited for its slot, where any MCP client keeps a result's extras.
                    JsonObject resultMeta = Json.getObject(result, "_meta");
                    if (resultMeta == null) {
                        resultMeta = new JsonObject();
                        result.add("_meta", resultMeta);
                    }
                    resultMeta.addProperty("mcmcp/slotWaitMs", waited);
                }
                reply(peer, key, response, session);
                audit(peer, message, response);
            }
        }
        finally {
            startAll(peer.slots.finished(ticket, capacity, System.currentTimeMillis()));
        }
    }

    private static JsonObject slotBusy(com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket) {
        JsonObject busy = new JsonObject();
        busy.addProperty("reason", "limit");
        busy.addProperty("limit", CompanionPolicy.LIMIT_CONCURRENT_CALLS);
        busy.addProperty("retryAfterMs", 1000);
        busy.addProperty("waitedMs", ticket.waitedMillis(System.currentTimeMillis()));
        return busy;
    }

    private static String slotRefusal(CompanionPeer peer, int capacity,
                                      com.micatechnologies.minecraft.mcmcp.companion.CallSlots.Ticket ticket) {
        long waited = ticket.waitedMillis(System.currentTimeMillis());
        return "All " + capacity + " of your companion call slots on this server (companion.maxConcurrentCalls) "
            + "are in use, every agent and script of yours counted together"
            + (waited >= 1000L ? ", and none came free in the " + waited / 1000L + " s this call waited" : "")
            + ". Nothing was done; retry after busy.retryAfterMs. A call waits its turn for up to "
            + "companion.slotWaitSeconds, or its own _meta {\"mcmcp/slotWaitSeconds\": n}; {\"mcmcp/priority\": "
            + "\"high\"} gives it the next free slot. server_tick_stats lists who holds them.";
    }

    private static void onBye(CompanionPeer peer, byte[] bytes) {
        JsonObject bye = CompanionHandshake.parse(bytes);
        String key = bye == null ? null : Json.getString(bye, CompanionProtocol.FIELD_SESSION);
        if (key != null) {
            peer.closeSession(key);
        }
        else {
            drop(peer.playerId);
        }
    }

    /** Answers a request that will not be run: a tool error for a tool call, a JSON-RPC error otherwise. */
    private static void refuse(CompanionPeer peer, String key, JsonObject message, String why) {
        refuse(peer, key, message, why, null);
    }

    /** As above, with structured content beside a tool call's refusal: its {@code busy} block. */
    private static void refuse(CompanionPeer peer, String key, JsonObject message, String why,
                               @Nullable JsonObject structured) {
        JsonElement id = JsonRpc.getId(message);
        if (id == null || !JsonRpc.isRequest(message)) {
            return;
        }
        ToolResult refusal = ToolResult.error(why);
        if (structured != null) {
            refusal.withStructured(structured);
        }
        JsonObject response = McpProtocol.METHOD_TOOLS_CALL.equals(JsonRpc.getMethod(message))
            ? JsonRpc.result(id, refusal.toJson(McpProtocol.LATEST_VERSION))
            : JsonRpc.error(id, JsonRpcException.INTERNAL_ERROR, why);
        peer.outbox.offer(CompanionProtocol.TYPE_MCP,
            CompanionHandshake.bytes(CompanionPeer.envelope(key, response)), Long.MAX_VALUE);
    }

    /**
     * Records a call that changed something: one INFO line in the server log, and a line for the
     * operators in chat (rate-limited). Reads are in the request journal only.
     */
    private static void audit(CompanionPeer peer, JsonObject request, JsonObject response) {
        JsonObject params = Json.getObjectOrEmpty(request, "params");
        String tool = Json.getString(params, "name", "?");
        String callClass = CompanionPolicy.classOf(tool);
        if (callClass == null || Principal.CLASS_READ.equals(callClass)) {
            return;
        }
        if ("server_undo".equals(tool)
            && !"restore".equals(Json.getString(Json.getObjectOrEmpty(params, "arguments"), "op", "list"))) {
            // Listing undo points changes nothing.
            return;
        }
        // An upload piece, an export and a dry run change nothing in the world, and a region job sends
        // hundreds of the first (#260): only an applied import or regeneration is worth an operator's line.
        if ("game_put_file".equals(tool) || "server_export_regions".equals(tool)
            || "server_list_exports".equals(tool) || "server_remove_export".equals(tool)
            || (("server_import_regions".equals(tool) || "server_regen_chunks".equals(tool))
                && !"apply".equals(Json.getString(Json.getObjectOrEmpty(params, "arguments"), "mode", "dryRun")))) {
            return;
        }
        JsonObject result = Json.getObject(response, "result");
        if (result == null || Json.getBoolean(result, "isError", false)) {
            return;
        }
        JsonObject structured = Json.getObject(result, "structuredContent");
        StringBuilder line = new StringBuilder(tool);
        if (structured != null) {
            for (String field : new String[] {"written", "command", "ranAs", "undoPoint"}) {
                JsonElement value = structured.get(field);
                if (value != null && value.isJsonPrimitive()) {
                    line.append(' ').append(field).append('=').append(value.getAsString());
                }
            }
        }
        Mcmcp.LOGGER.info("MCMCP companion: " + peer.playerName + " " + line);
        peer.noteForOperators(line.toString());
    }

    // ------------------------------------------------------------------
    // Outbound
    // ------------------------------------------------------------------

    /**
     * Queues a reply. One too large for the player's queue becomes a tool error, so the caller learns
     * why rather than waiting for a reply that will never come.
     */
    private static void reply(CompanionPeer peer, String key, JsonObject response, McpSession session) {
        byte[] bytes = CompanionHandshake.bytes(CompanionPeer.envelope(key, response));
        if (peer.outbox.offer(CompanionProtocol.TYPE_MCP, bytes, McmcpConfig.getCompanionMaxQueuedBytes())) {
            return;
        }
        JsonElement id = JsonRpc.getId(response);
        if (id == null) {
            return;
        }
        JsonObject refused = JsonRpc.result(id, ToolResult.error("The reply was " + bytes.length
                + " bytes, and this player's companion queue is full (companion.maxQueuedMB). Ask for "
                + "less at once, or wait for earlier replies to arrive.")
            .toJson(session.getProtocolVersion()));
        peer.outbox.offer(CompanionProtocol.TYPE_MCP,
            CompanionHandshake.bytes(CompanionPeer.envelope(key, refused)), Long.MAX_VALUE);
    }

    private static void send(CompanionPeer peer, byte type, byte[] message) {
        peer.outbox.offer(type, message, Long.MAX_VALUE);
    }

    /** Sends what is queued from a thread that is not the server's: the watchdog's, during a stall. */
    public static void flushOffTick() {
        MinecraftServer server = ServerThreadBridge.server();
        // tryLock, never lock: the watchdog's thread must not wait on anything the server thread may
        // hold, or it would stop seeing the stall end.
        if (server != null && !PEERS.isEmpty() && FLUSHING.tryLock()) {
            try {
                flushLocked(server);
            }
            finally {
                FLUSHING.unlock();
            }
        }
    }

    /** One sender at a time: the outbox's pacing is not made for two. Its own lock, not this class's. */
    private static final java.util.concurrent.locks.ReentrantLock FLUSHING = new java.util.concurrent.locks.ReentrantLock();

    private static void flush(MinecraftServer server) {
        FLUSHING.lock();
        try {
            flushLocked(server);
        }
        finally {
            FLUSHING.unlock();
        }
    }

    /**
     * Synchronized: from the server's tick, and from the watchdog's thread while the server is stalled
     * ({@link #flushOffTick}), which may overlap for a moment as ticks come back. Sending a packet is
     * safe from any thread; the outbox's own pacing is what needs the one sender at a time.
     */
    /* Moves session notifications into the outbox, then sends a budget's worth to each player. */
    private static void flushLocked(MinecraftServer server) {
        int budget = McmcpConfig.getCompanionSendBudgetBytesPerTick();
        for (CompanionPeer peer : PEERS.values()) {
            for (Map.Entry<String, McpSession> entry : peer.sessionEntries()) {
                JsonObject notification;
                try {
                    while ((notification = entry.getValue().pollOutbound(0L)) != null) {
                        peer.outbox.offer(CompanionProtocol.TYPE_MCP, CompanionHandshake.bytes(
                            CompanionPeer.envelope(entry.getKey(), notification)),
                            McmcpConfig.getCompanionMaxQueuedBytes());
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (peer.outbox.queuedBytes() == 0L) {
                continue;
            }
            final EntityPlayerMP player = server.getPlayerList().getPlayerByUUID(peer.playerId);
            if (player == null || player.connection == null) {
                continue;
            }
            // A connection that cannot take more gets nothing this tick; the queue waits instead of
            // netty's buffer growing.
            if (!player.connection.netManager.channel().isWritable()) {
                continue;
            }
            peer.outbox.drain(budget, frame -> {
                ByteBuf buffer = Unpooled.wrappedBuffer(frame);
                channel().sendTo(new FMLProxyPacket(new PacketBuffer(buffer), CompanionProtocol.CHANNEL), player);
            });
        }
    }

    /**
     * Tells online operators what agents changed, each the way they chose (#177): a chat line per
     * player every ten seconds, the same line on the action bar, one summary line per player every
     * five minutes, or nothing. Several agents at once had pushed the real conversation out of chat,
     * and people stopped answering agents' questions in game.
     */
    private static void noticeOperators(MinecraftServer server) {
        if (!McmcpConfig.isCompanionNotifyOps()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<EntityPlayerMP> operators = new ArrayList<>();
        for (EntityPlayerMP online : server.getPlayerList().getPlayers()) {
            if (server.getPlayerList().canSendCommands(online.getGameProfile())) {
                operators.add(online);
            }
        }
        for (CompanionPeer peer : PEERS.values()) {
            String notice = peer.takeNotice(now, NOTICE_INTERVAL_MILLIS);
            String summary = peer.takeSummary(now, SUMMARY_INTERVAL_MILLIS);
            if (notice == null && summary == null) {
                continue;
            }
            for (EntityPlayerMP operator : operators) {
                String mode = noticeModeOf(operator);
                if (notice != null && ("chat".equals(mode) || "actionbar".equals(mode))) {
                    TextComponentString text = new TextComponentString("[MCMCP] " + peer.playerName + "'s agent: "
                        + notice);
                    text.getStyle().setColor(TextFormatting.GRAY).setItalic(true);
                    operator.sendStatusMessage(text, "actionbar".equals(mode));
                }
                else if (summary != null && "summary".equals(mode)) {
                    TextComponentString text = new TextComponentString("[MCMCP] " + peer.playerName + "'s agent: "
                        + summary + " (/mcmcp notices to change how you see these)");
                    text.getStyle().setColor(TextFormatting.GRAY).setItalic(true);
                    operator.sendMessage(text);
                }
            }
        }
    }

    /** How often an operator taking summaries gets one per player. */
    private static final long SUMMARY_INTERVAL_MILLIS = 5L * 60_000L;

    /** Where a player's own choice of notice mode is kept, in their persisted data. */
    private static final String NOTICE_MODE_KEY = "mcmcpNotices";

    private static final java.util.Set<String> NOTICE_MODES = new java.util.HashSet<>(
        java.util.Arrays.asList("chat", "actionbar", "summary", "off"));

    /** How {@code player} sees agent notices: their own choice, else the config's default. Server thread. */
    public static String noticeModeOf(EntityPlayerMP player) {
        String own = persisted(player).getString(NOTICE_MODE_KEY);
        if (NOTICE_MODES.contains(own)) {
            return own;
        }
        String fallback = McmcpConfig.getCompanionNotifyMode();
        return NOTICE_MODES.contains(fallback) ? fallback : "chat";
    }

    /** Whether {@code player} has chosen a notice mode for themselves. Server thread. */
    public static boolean hasOwnNoticeMode(EntityPlayerMP player) {
        return NOTICE_MODES.contains(persisted(player).getString(NOTICE_MODE_KEY));
    }

    /**
     * Sets {@code player}'s own notice mode, or with "default" goes back to the config's. Server thread.
     *
     * @return false when {@code mode} is not one
     */
    public static boolean setNoticeMode(EntityPlayerMP player, String mode) {
        net.minecraft.nbt.NBTTagCompound data = player.getEntityData();
        net.minecraft.nbt.NBTTagCompound kept = persisted(player);
        if ("default".equals(mode)) {
            kept.removeTag(NOTICE_MODE_KEY);
        }
        else if (NOTICE_MODES.contains(mode)) {
            kept.setString(NOTICE_MODE_KEY, mode);
        }
        else {
            return false;
        }
        data.setTag(net.minecraft.entity.player.EntityPlayer.PERSISTED_NBT_TAG, kept);
        return true;
    }

    /** Forge's per-player data that outlives death and dimension changes. */
    private static net.minecraft.nbt.NBTTagCompound persisted(EntityPlayerMP player) {
        return player.getEntityData().getCompoundTag(net.minecraft.entity.player.EntityPlayer.PERSISTED_NBT_TAG);
    }

    // ------------------------------------------------------------------
    // Event handlers
    // ------------------------------------------------------------------

    /** On the channel's own bus. */
    public static final class PacketHandler {

        /**
         * Never lets anything escape: an exception thrown from a custom-payload handler makes FML
         * terminate the player's whole connection. A companion fault must cost the companion, not
         * the player's session on the server.
         */
        @SubscribeEvent
        public void onServerPacket(FMLNetworkEvent.ServerCustomPacketEvent event) {
            EntityPlayerMP player = null;
            try {
                player = ((NetHandlerPlayServer) event.getHandler()).player;
                ByteBuf payload = event.getPacket().payload();
                byte[] frame = new byte[payload.readableBytes()];
                payload.readBytes(frame);
                onFrame(player, frame);
            }
            catch (Throwable t) {
                Mcmcp.LOGGER.error("MCMCP companion: failed handling a message"
                    + (player == null ? "" : " from " + player.getName()) + "; dropping their companion session", t);
                if (player != null) {
                    drop(player.getUniqueID());
                }
            }
        }
    }

    /** On Forge's event bus. */
    public static final class Lifecycle {

        @SubscribeEvent
        public void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
            drop(event.player.getUniqueID());
        }

        @SubscribeEvent
        public void onTick(TickEvent.ServerTickEvent event) {
            if (event.phase != TickEvent.Phase.END || PEERS.isEmpty()) {
                return;
            }
            MinecraftServer server = ServerThreadBridge.server();
            if (server == null) {
                return;
            }
            if (++ticks % REGRANT_TICKS == 0) {
                accessChanged();
            }
            noticeOperators(server);
            flush(server);
        }
    }
}
