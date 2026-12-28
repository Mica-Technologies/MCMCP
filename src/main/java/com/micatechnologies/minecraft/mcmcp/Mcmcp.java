package com.micatechnologies.minecraft.mcmcp;

import com.micatechnologies.minecraft.mcmcp.companion.server.CompanionServer;
import com.micatechnologies.minecraft.mcmcp.command.CommandMcmcp;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.game.ServerThreadBridge;
import com.micatechnologies.minecraft.mcmcp.prompts.CommonPrompts;
import com.micatechnologies.minecraft.mcmcp.resources.CommonResources;
import com.micatechnologies.minecraft.mcmcp.tools.CommonTools;
import com.micatechnologies.minecraft.mcmcp.transport.McpEndpoint;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.Mod.EventHandler;
import net.minecraftforge.fml.common.SidedProxy;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPostInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.event.FMLServerStartingEvent;
import net.minecraftforge.fml.common.event.FMLServerStoppingEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * MCMCP — a Model Context Protocol server embedded in Minecraft.
 *
 * <p>MCMCP exposes a running game as an MCP server, so any MCP client (an editor, an agent
 * framework, a CLI) can inspect and act on it through the same protocol it uses for everything
 * else. It runs two independent endpoints:
 *
 * <ul>
 *   <li><b>Client endpoint</b> — inside a player's game client, controlling that player. This is
 *       the one that works everywhere: it needs nothing installed on the server, no operator
 *       rights, and no inbound port, so it works on any server the player can join. It can do
 *       exactly what the player could do by hand, and nothing more.</li>
 *   <li><b>Server endpoint</b> — inside a dedicated or integrated server. Authoritative world state
 *       for every player, commands with server authority, no camera and no input. Off by default;
 *       it is a much larger grant and belongs to whoever operates the server.</li>
 * </ul>
 *
 * <p>The two are not alternatives. A singleplayer world with both running gives a model a camera
 * and player control on one port and authoritative world queries on another.
 *
 * <h2>Lifecycle ordering</h2>
 *
 * Registration happens in {@code preInit}/{@code init}; endpoints bind later — the client endpoint
 * in {@code postInit}, the server endpoint on {@code FMLServerStartingEvent}. Binding earlier would
 * accept calls while registries are still being populated, and the first tool call would observe a
 * half-constructed game.
 */
@Mod(modid = McmcpConstants.MOD_NAMESPACE,
     version = McmcpConstants.MOD_VERSION,
     name = McmcpConstants.MOD_NAME,
     acceptedMinecraftVersions = "[1.12.2]",
     // Any version, or none, on the other side. Without this FML refuses every player whose MCMCP is
     // missing or differs from the server's, vanilla clients included, the moment a server installs
     // MCMCP. Whether two MCMCP builds can work together is the companion's hello to decide.
     acceptableRemoteVersions = "*",
     // No dependencies. MCMCP integrates with other mods by letting them register tools against it,
     // never by requiring them — the mod has to be droppable into any 1.12.2 pack.
     dependencies = "")
public class Mcmcp {

    public static final Logger LOGGER = LogManager.getLogger(McmcpConstants.MOD_NAMESPACE);

    @SidedProxy(clientSide = "com.micatechnologies.minecraft.mcmcp.McmcpClientProxy",
                serverSide = "com.micatechnologies.minecraft.mcmcp.McmcpCommonProxy")
    public static McmcpProxy proxy;

    @Mod.Instance(McmcpConstants.MOD_NAMESPACE)
    public static Mcmcp instance;

    @Nullable
    private static volatile McpEndpoint serverEndpoint;

    /** Seconds between session sweeps. */
    private static final long SWEEP_INTERVAL_SECONDS = 30L;

    /**
     * Housekeeping that must run whether or not a world is open.
     *
     * <p>Session expiry used to hang off {@code TickEvent.ServerTickEvent}, which does not fire on a
     * client sitting at the main menu — there is no integrated server there to tick. That was
     * invisible while the only way in was an HTTP port, because nobody connects to a game that has
     * not loaded a world. It stops being invisible with an orchestrator link, which is up from the
     * moment the game finishes loading and can hold a session across the whole main-menu-to-world
     * journey.
     *
     * <p>A scheduler rather than a client tick handler because the work is neither client-specific
     * nor game-thread work: it walks a concurrent map and drops entries.
     */
    @Nullable
    private static volatile ScheduledExecutorService housekeeping;

    @EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        McmcpConfig.init(event.getSuggestedConfigurationFile());
        CommonTools.register();
        CommonResources.register();
        CommonPrompts.register();
        proxy.preInit(event);
        CompanionServer.preInit();
        LOGGER.info(McmcpConstants.MOD_NAME + " " + McmcpConstants.MOD_VERSION + " loaded.");
    }

    @EventHandler
    public void init(FMLInitializationEvent event) {
        proxy.init(event);
        CompanionServer.init();
        com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.init();
        com.micatechnologies.minecraft.mcmcp.regions.ChangeTracker.init();
        com.micatechnologies.minecraft.mcmcp.tools.WorldHeight.register();
        com.micatechnologies.minecraft.mcmcp.tools.AfterCall.register();
        com.micatechnologies.minecraft.mcmcp.game.EndpointNotices.register();
        com.micatechnologies.minecraft.mcmcp.game.ServerHealthNotices.register();
        com.micatechnologies.minecraft.mcmcp.game.ServerTaskPump.register();
        com.micatechnologies.minecraft.mcmcp.game.ServerEventHooks.register();
        proxy.registerSideSpecific();
    }

    /**
     * Starts the client endpoint.
     *
     * <p>{@code postInit} is the earliest point where every mod's registration has run, so the tool
     * catalogue a connecting client sees is complete. Any mod that registers tools later still
     * works — the registry emits {@code notifications/tools/list_changed} — but starting here means
     * the common case needs no such notification.
     */
    @EventHandler
    public void postInit(FMLPostInitializationEvent event) {
        proxy.startClientEndpoint();
        startHousekeeping();
        // Endpoints run on daemon threads, so they cannot keep the JVM alive; this hook exists to
        // release the ports and close sessions cleanly on a normal quit. The client has no Forge
        // shutdown event to hang this on.
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                shutdownEndpoints();
                McmcpEndpoints.closeJournals();
            }
        }, "MCMCP-shutdown"));
    }

    @EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        // Anything offered between servers was for the last one.
        com.micatechnologies.minecraft.mcmcp.game.ServerTaskPump.open();
        // Before the first tick, whether or not the endpoint is on: whoever turns the profiler on
        // later, an unbalanced endSection must not take the server down (#134).
        com.micatechnologies.minecraft.mcmcp.tools.PerformanceTools.guardServerProfiler(event.getServer());
        event.registerServerCommand(new CommandMcmcp());
        CompanionServer.serverStarting(event.getServer());
        com.micatechnologies.minecraft.mcmcp.regions.ChangeTracker.serverStarting();
        com.micatechnologies.minecraft.mcmcp.jobs.ServerJobs.serverStarting(event.getServer());
        com.micatechnologies.minecraft.mcmcp.game.ServerWatchdog.serverStarting(event.getServer());
        reportServerExposure(event.getServer().isDedicatedServer());

        serverEndpoint = startServerEndpoint(event.getServer().isDedicatedServer());
    }

    /**
     * The server endpoint this config asks for: the ordinary one when it is enabled; otherwise, behind
     * a singleplayer world, the integrated server's tools over the orchestrator link with no port of
     * their own (#215); otherwise none.
     */
    @Nullable
    private static McpEndpoint startServerEndpoint(boolean dedicated) {
        if (McmcpConfig.isServerEndpointEnabled()) {
            return McmcpEndpoints.start(McmcpSide.SERVER, new ServerThreadBridge());
        }
        if (!dedicated && McmcpConfig.isServeSingleplayerEnabled()) {
            McpEndpoint endpoint = McmcpEndpoints.startSingleplayer(new ServerThreadBridge());
            if (endpoint != null) {
                LOGGER.info("MCMCP: this singleplayer world's server tools are served over the orchestrator link "
                    + "(endpoints.serveSingleplayer). No port was opened for them.");
            }
            return endpoint;
        }
        return null;
    }

    /**
     * Stops the server endpoint when the world does.
     *
     * <p>{@code FMLServerStoppingEvent} rather than {@code Stopped}: on a client, "server stopping"
     * is the player leaving a singleplayer world, and the endpoint's tools reference that world.
     * Holding the port open past that point leaves a live MCP endpoint answering questions about a
     * world that no longer exists.
     */
    @EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        // First: the server thread runs no more queued work, so callers waiting on some hear so now
        // rather than at their timeouts, before anything below waits for them.
        com.micatechnologies.minecraft.mcmcp.game.ServerTaskPump.close(
            "The server stopped before this call's work ran: nothing changed.");
        McpEndpoint endpoint = serverEndpoint;
        if (endpoint != null) {
            endpoint.stop();
            serverEndpoint = null;
        }
        CompanionServer.serverStopping();
        com.micatechnologies.minecraft.mcmcp.game.ServerWatchdog.serverStopping();
        com.micatechnologies.minecraft.mcmcp.game.ServerHealthNotices.serverStopping();
        com.micatechnologies.minecraft.mcmcp.chunkload.ChunkLoadGovernor.serverStopping();
        com.micatechnologies.minecraft.mcmcp.regions.ChangeTracker.serverStopping();
        com.micatechnologies.minecraft.mcmcp.tools.ServerWatchTools.serverStopping();
        com.micatechnologies.minecraft.mcmcp.tools.StorageWatch.SERVER.reset();
        com.micatechnologies.minecraft.mcmcp.jobs.ServerJobs.serverStopping();
        // After the endpoint stops, so no call can start between the close line and the end.
        McmcpEndpoints.closeJournal(McmcpSide.SERVER);
    }

    /**
     * Says, once at start, what this server exposes, so an operator can see it without reading the
     * config: what the companion allows, and a warning for anything that listens or dials out.
     */
    private static void reportServerExposure(boolean dedicated) {
        if (!dedicated) {
            return;
        }
        int allowed = McmcpConfig.getCompanionAllowedPlayers().size();
        if (!McmcpConfig.isCompanionEnabled()) {
            LOGGER.info("MCMCP companion is off.");
        }
        else if (allowed == 0) {
            LOGGER.info("MCMCP companion mode: nothing listens, and nobody is allowed yet. To let a "
                + "player's MCMCP use this server's tools: /mcmcp companion allow <player>");
        }
        else {
            LOGGER.info("MCMCP companion mode: nothing listens; " + allowed + " player"
                + (allowed == 1 ? "" : "s") + " allowed.");
        }
        if (McmcpConfig.isServerEndpointEnabled()) {
            LOGGER.warn("MCMCP: endpoints.enableServerEndpoint is on, so this server runs an MCP endpoint "
                + "at " + McmcpConfig.settingsFor(McmcpSide.SERVER).describeUrl() + ". Turn it off unless "
                + "you mean to drive this server through that port.");
        }
        if (McmcpConfig.isOrchestratorLinkEnabled()) {
            LOGGER.warn("MCMCP: orchestrator.enableOrchestratorLink is on, so this server dials an "
                + "orchestrator. Turn it off unless one runs on this machine for this server.");
        }
    }

    /**
     * Starts the housekeeping scheduler. Idempotent.
     *
     * <p>One daemon thread, so a sweep in progress can never delay the game exiting, and every
     * failure is swallowed — an exception escaping a scheduled task cancels all future runs of it
     * silently, and losing session expiry for the rest of the session because one sweep hit an edge
     * case is not a trade worth making.
     */
    private static synchronized void startHousekeeping() {
        if (housekeeping != null) {
            return;
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "MCMCP-housekeeping");
                    thread.setDaemon(true);
                    return thread;
                }
            });
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    for (McpEndpoint endpoint : allEndpoints()) {
                        endpoint.tick();
                    }
                    if (ServerThreadBridge.server() != null) {
                        com.micatechnologies.minecraft.mcmcp.tools.StorageWatch.SERVER.measureIfDue(
                            com.micatechnologies.minecraft.mcmcp.game.McmcpPaths.gameDirectory(),
                            System.currentTimeMillis());
                    }
                }
                catch (Throwable t) {
                    LOGGER.error("MCMCP session sweep failed", t);
                }
            }
        }, SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        housekeeping = scheduler;
    }

    private static synchronized void stopHousekeeping() {
        ScheduledExecutorService scheduler = housekeeping;
        housekeeping = null;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // Endpoint access
    // ------------------------------------------------------------------

    @Nullable
    public static McpEndpoint getServerEndpoint() {
        return serverEndpoint;
    }

    @Nullable
    public static McpEndpoint getClientEndpoint() {
        return proxy == null ? null : proxy.getClientEndpoint();
    }

    /** Every endpoint currently running in this process: the client's, the companion's, the server's. */
    public static List<McpEndpoint> allEndpoints() {
        List<McpEndpoint> endpoints = new ArrayList<>(3);
        McpEndpoint client = getClientEndpoint();
        if (client != null) {
            endpoints.add(client);
        }
        McpEndpoint companion = proxy == null ? null : proxy.getCompanionEndpoint();
        if (companion != null) {
            endpoints.add(companion);
        }
        McpEndpoint server = serverEndpoint;
        if (server != null) {
            endpoints.add(server);
        }
        return endpoints;
    }

    /** Stops every endpoint. Backs {@code /mcmcp stop} and the JVM shutdown hook. */
    public static void shutdownEndpoints() {
        stopHousekeeping();
        McpEndpoint server = serverEndpoint;
        if (server != null) {
            server.stop();
            serverEndpoint = null;
        }
        if (proxy != null) {
            proxy.stopClientEndpoint();
        }
    }

    /**
     * Re-reads the config and restarts every endpoint that should be running.
     *
     * <p>A full stop and start rather than mutating live settings: the bind address, port and worker
     * pool are fixed at socket-creation time, so "reload" that did not rebind would silently apply
     * only half the file.
     */
    public static void restartEndpoints() {
        shutdownEndpoints();
        McmcpConfig.reload();
        startHousekeeping();
        if (proxy != null) {
            proxy.startClientEndpoint();
        }
        net.minecraft.server.MinecraftServer running = ServerThreadBridge.server();
        if (running != null) {
            serverEndpoint = startServerEndpoint(running.isDedicatedServer());
        }
    }
}
