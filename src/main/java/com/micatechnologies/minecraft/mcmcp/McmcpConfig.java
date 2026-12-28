package com.micatechnologies.minecraft.mcmcp;

import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.link.LinkSettings;
import com.micatechnologies.minecraft.mcmcp.transport.McpEndpointSettings;
import java.io.File;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraftforge.common.config.Configuration;

/**
 * MCMCP's Forge configuration.
 *
 * <h2>Defaults are the security posture</h2>
 *
 * Almost nobody reads a mod's config file, so the defaults here <em>are</em> the security model for
 * the overwhelming majority of installs. They were chosen accordingly:
 *
 * <ul>
 *   <li>Bind to loopback. An MCP endpoint is a remote-control interface for someone's game; the
 *       default must not be reachable from the network.</li>
 *   <li>Require a bearer token, generated on first launch and written back to the config. Nothing
 *       shipped in a jar can be a shared secret, and an empty token would mean every install
 *       accepts every caller.</li>
 *   <li>The client endpoint is on and the server endpoint is off. The client endpoint only ever
 *       does what the player themselves could do; the server endpoint hands out authoritative
 *       control over everyone's world and needs an explicit decision from whoever runs it.</li>
 * </ul>
 *
 * <h2>Capability switches</h2>
 *
 * The {@code permissions} category gates whole families of tools. Turning one off does not hide the
 * tools — they stay listed and return an error naming the setting that disabled them. That is
 * deliberate: a tool that vanishes leaves a model guessing why its plan is impossible, while an
 * error that says "player control is disabled by permissions.allowPlayerControl" is something it
 * can report to the human and move on from.
 */
public class McmcpConfig {

    private static final String CATEGORY_ENDPOINTS = "endpoints";
    private static final String CATEGORY_PERMISSIONS = "permissions";
    private static final String CATEGORY_LIMITS = "limits";
    private static final String CATEGORY_IDENTITY = "identity";
    private static final String CATEGORY_ORCHESTRATOR = "orchestrator";
    private static final String CATEGORY_DISPLAY = "display";
    private static final String CATEGORY_UNDO = "undo";
    private static final String CATEGORY_JOURNAL = "journal";
    private static final String CATEGORY_COMPANION = "companion";
    private static final String CATEGORY_CHUNKS = "chunks";
    private static final String CATEGORY_WRITES = "writes";
    private static final String CATEGORY_HEALTH = "health";
    private static final String CATEGORY_REGIONS = "regions";

    /**
     * Dev-launch overrides injected by {@code addon.gradle}.
     *
     * <p>System properties rather than a committed config: {@code run/} is gitignored, so a dev
     * config is recreated from defaults on every fresh checkout, and hard-coding dev ports into the
     * shipped defaults would push them onto every player. They act as defaults only — a value the
     * developer typed into {@code config/mcmcp.cfg} always wins, so editing the config is never a
     * fight with the build script.
     */
    private static final String DEV_PORT_PROPERTY = "mcmcp.dev.port";
    private static final String DEV_AUTOSTART_PROPERTY = "mcmcp.dev.autostart";

    private static Configuration configuration;

    /**
     * The game installation root, remembered from the config file's location.
     *
     * <p>{@code McmcpPaths.gameDirectory()} goes through {@code Loader}, which is fine everywhere
     * else but would tie this class to Forge's load order during {@code preInit}. The config file
     * Forge suggests is always {@code <gameDir>/config/mcmcp.cfg}, so two parent hops get there
     * with no dependency at all — and it is needed here only to name a default.
     */
    @Nullable
    private static File gameDirectory;

    // Endpoints
    private static boolean clientEndpointEnabled = true;
    private static boolean serverEndpointEnabled = false;
    private static boolean serveSingleplayerEnabled = true;
    private static String bindAddress = "127.0.0.1";
    private static int clientPort = 25585;
    private static int serverPort = 25586;
    private static String endpointPath = "/mcp";
    private static boolean requireAuth = true;
    private static boolean portFallback = true;
    private static String authToken = "";
    private static List<String> allowedOrigins =
        Arrays.asList("http://localhost", "http://127.0.0.1");

    // Permissions
    private static boolean allowCommands = true;
    private static boolean allowPlayerControl = true;
    private static boolean allowRawPayloads = false;
    private static boolean allowInventoryChanges = true;
    private static boolean allowWorldEdits = false;
    private static boolean allowScreenshots = true;
    private static List<String> notPairedBlocks = Collections.emptyList();
    private static List<String> pairedBlocks = Collections.emptyList();
    private static boolean showActivityBanner = true;
    private static boolean healChunksAfterTeleport = true;
    private static boolean undoPointsEnabled = true;
    private static boolean undoSingleBlockWrites = false;
    private static int maxUndoPoints = 50;
    private static int maxUndoMegabytes = 64;
    private static int maxUndoPointsPerClient = 500;
    private static int maxUndoPointsTotal = 0;
    private static boolean allowLogAccess = true;
    private static boolean allowChat = true;
    private static boolean allowProcessControl = true;
    private static Set<String> blockedCommands = Collections.emptySet();

    // Request journal
    private static boolean journalEnabled = false;
    private static int journalMaxFileMb = 5;
    private static int journalFiles = 3;

    /**
     * Whether this is a dedicated server, decided once at load. Several defaults differ there: a
     * server operator gets the safe choice for a machine other people connect to.
     */
    private static boolean dedicatedServer;

    // Server companion
    private static boolean companionEnabled = false;
    private static List<String> companionAllowedPlayers = Collections.emptyList();
    private static List<String> companionRegionPlayers = Collections.emptyList();
    private static int companionMaxMessageMb = 16;
    private static int companionMaxOpenMessages = 8;
    private static int companionSendBudgetKbPerTick = 512;
    private static int companionMaxQueuedMb = 32;
    private static int companionMaxSessionsPerPlayer = 4;
    private static int companionMaxConcurrentCalls = 4;
    private static int companionSlotWaitSeconds = 30;
    private static boolean companionNotifyOps = true;
    private static String companionNotifyMode = "chat";

    // Chunk loading
    private static int chunkLoadsPerTick = 8;
    private static int chunkLoadsPerMinute = 600;
    private static int chunkLoadsPerMinutePerCaller = 400;
    private static int chunkMaxHeld = 1024;
    private static int chunkLingerMax = 512;
    private static int chunkMaxHeldPerCaller = 512;
    private static int chunkMaxHeldPerPlayer = 0;
    private static int chunkReadTileChunks = 64;
    private static int chunkMaxCubesPerCall = 4096;
    private static int chunkHoldIdleSeconds = 120;
    private static int chunkHoldMaxSeconds = 900;
    private static int chunkHoldLongestLeaseSeconds = 14400;
    private static int chunkMaxWaitSeconds = 60;
    private static int chunkThrottleMspt = 40;
    private static int chunkPauseMspt = 50;
    private static int chunkPauseHeapPercent = 85;
    private static int chunkShedAfterSeconds = 30;

    // Server health
    private static boolean healthNotifyOps = true;
    private static int healthAlertIntervalSeconds = 60;
    private static int healthStallDumpSeconds = 10;
    private static int healthHoldJobsMspt = 60;
    private static int healthRefuseWritesMspt = 100;
    private static int healthHoldJobsBelowTps = 15;
    private static int healthRefuseWritesBelowTps = 8;
    private static int healthTickBudgetMs = 15;
    private static boolean healthFastTileEntityList = true;
    private static int healthStorageWarnMb = 2048;
    private static int healthStorageWarnFreePercent = 5;

    // Region import and export (#260)
    private static boolean regionImportEnabled = true;
    private static int regionChunksPerTick = 4;
    private static int regionMaxUploadFileMb = 64;
    private static int regionMaxInboxMb = 4096;

    // Identity
    private static String instanceId = "";
    private static String instanceHome = "";
    private static String instanceSecret = "";
    private static String instanceName = "";

    // Orchestrator link
    private static boolean orchestratorEnabled = true;
    private static String orchestratorHost = "127.0.0.1";
    private static int orchestratorPort = 25580;
    private static int orchestratorBackoffInitialMillis = 1000;
    private static int orchestratorBackoffMaxMillis = 30000;

    // Limits
    private static int maxSessions = 8;
    private static int sessionIdleTimeoutSeconds = 1800;
    private static int workerThreads = 4;
    private static int gameThreadTimeoutMillis = 5000;
    private static int maxScanRadius = 32;
    private static int maxBlockVolume = 32768;
    private static int maxInputTicks = 200;
    private static int maxInputLockSeconds = 1800;
    private static int clientStallSeconds = 15;
    private static int maxLogLines = 500;
    private static int keepAwakeSeconds = 300;
    private static int keepAwakeFps = 60;
    private static int maxPackedReadCells = 1_048_576;
    private static int maxSurfaceColumns = 262_144;
    private static int changeLogEntries = 262_144;
    private static int maxWriteCells = 1_048_576;
    private static int writeCellsPerMinutePerCaller = 1_000_000;

    private McmcpConfig() {
    }

    /**
     * Loads (and creates, on first run) the config file.
     *
     * <p>Called from {@code preInit} with Forge's suggested path. Generating a token here rather
     * than lazily means it exists before either endpoint starts, and is in the file the player can
     * read before they go looking for it.
     */
    public static void init(File configFile) {
        // <gameDir>/config/mcmcp.cfg -> <gameDir>. Only ever used to name a default instance label.
        File configDir = configFile == null ? null : configFile.getParentFile();
        gameDirectory = configDir == null ? null : configDir.getParentFile();

        dedicatedServer = net.minecraftforge.fml.common.FMLCommonHandler.instance().getSide().isServer();
        configuration = new Configuration(configFile);
        configuration.load();
        read();
        if (configuration.hasChanged()) {
            configuration.save();
        }
    }

    /** Re-reads the file from disk. Backs {@code /mcmcp reload}. */
    public static void reload() {
        if (configuration == null) {
            return;
        }
        configuration.load();
        read();
        if (configuration.hasChanged()) {
            configuration.save();
        }
    }

    private static void read() {
        int devBasePort = Integer.getInteger(DEV_PORT_PROPERTY, 25585);
        boolean devAutostart = Boolean.getBoolean(DEV_AUTOSTART_PROPERTY);
        SideDefaults defaults = new SideDefaults(dedicatedServer, devAutostart);

        clientEndpointEnabled = configuration.getBoolean("enableClientEndpoint", CATEGORY_ENDPOINTS, true,
            "Run an MCP endpoint inside the game client.\n"
                + "This is the endpoint that works everywhere: it controls the local player on whatever "
                + "server they are connected to, needs no server-side install, no operator rights and no "
                + "inbound port on the server. It can do exactly what the player could do by hand.");

        serverEndpointEnabled = configuration.getBoolean("enableServerEndpoint", CATEGORY_ENDPOINTS,
            defaults.serverEndpoint(),
            "Run an MCP endpoint inside the server (dedicated, or the integrated server behind a "
                + "singleplayer world).\n"
                + "This endpoint sees authoritative world state for every player and runs commands with "
                + "server authority. Off by default: it is a much larger grant than the client endpoint "
                + "and should be an explicit decision by whoever operates the server. A server that only "
                + "wants agents reaching it through players' own MCMCP needs none: see the companion section.");

        serveSingleplayerEnabled = configuration.getBoolean("serveSingleplayer", CATEGORY_ENDPOINTS, true,
            "While enableServerEndpoint is off, serve a singleplayer world's server tools over the "
                + "orchestrator link, as this game's server endpoint.\n"
                + "No port is opened for them, and only the orchestrator this client already dials can reach "
                + "them. The permissions section still decides what they may do. Has no effect on a dedicated "
                + "server, or with the orchestrator link off.");

        bindAddress = configuration.getString("bindAddress", CATEGORY_ENDPOINTS, "127.0.0.1",
            "Network interface both endpoints bind to.\n"
                + "Leave this as 127.0.0.1 unless you know why you are changing it. Any other value makes "
                + "a remote-control interface for this game reachable from the network. To reach it from "
                + "another machine, forward the port over SSH rather than binding a public address.");

        clientPort = configuration.getInt("clientPort", CATEGORY_ENDPOINTS, devBasePort, 1024, 65535,
            "TCP port for the client endpoint.");

        serverPort = configuration.getInt("serverPort", CATEGORY_ENDPOINTS, devBasePort + 1, 1024, 65535,
            "TCP port for the server endpoint.\n"
                + "Must differ from clientPort: a singleplayer world runs both endpoints in one process.");

        portFallback = configuration.getBoolean("portFallback", CATEGORY_ENDPOINTS, true,
            "When clientPort or serverPort is taken (usually by another game), listen on a free port instead "
                + "of leaving HTTP off. The port used is logged and shown by mcmcp_instances, and every response "
                + "carries an Mcmcp-Instance header naming the game that answered.");

        endpointPath = configuration.getString("endpointPath", CATEGORY_ENDPOINTS, "/mcp",
            "URL path the MCP endpoint is served from. A liveness probe is served at this path + "
                + "'/health' and needs no authentication.");

        requireAuth = configuration.getBoolean("requireAuth", CATEGORY_ENDPOINTS, true,
            "Require an 'Authorization: Bearer <token>' header on every request.\n"
                + "Turning this off means any process on this machine — including any web page you visit, "
                + "if it can guess the port — can control the game. Only ever appropriate on an isolated "
                + "test instance.");

        authToken = configuration.getString("authToken", CATEGORY_ENDPOINTS, "",
            "Bearer token clients must present. Generated automatically on first launch if left empty.\n"
                + "Treat this like a password: anyone holding it can act as you in-game. Rotate it by "
                + "clearing this value and restarting.");

        allowedOrigins = Arrays.asList(configuration.getStringList("allowedOrigins", CATEGORY_ENDPOINTS,
            new String[] { "http://localhost", "http://127.0.0.1" },
            "Origins accepted on cross-origin requests, matched ignoring port.\n"
                + "This is the DNS-rebinding defence: without it, a web page you visit could have your "
                + "browser POST to this endpoint and drive your game. Requests with no Origin header — "
                + "which is every non-browser MCP client — are unaffected. '*' disables the check."));

        // Identity
        instanceId = configuration.getString("instanceId", CATEGORY_IDENTITY, "",
            "Stable id for this game instance, generated on first launch if left empty.\n"
                + "An orchestrator stores its approval of this instance against this id, so changing "
                + "it means being asked to approve the instance again. It survives moving or renaming "
                + "the instance folder; that is the point of it.\n"
                + "A COPY of this folder is a different game: it is given an id and secret of its own the "
                + "first time it starts, as long as the original is still where instanceHome says. If a "
                + "copy still comes up with this id (the orchestrator refuses it as a duplicate), clear "
                + "instanceId and instanceSecret in the copy and restart it.");

        instanceHome = configuration.getString("instanceHome", CATEGORY_IDENTITY, "",
            "The game folder this identity was generated in. Written by MCMCP; it is how a copied "
                + "folder is told from a moved one. Leave it alone.");

        instanceSecret = configuration.getString("instanceSecret", CATEGORY_IDENTITY, "",
            "Secret this instance proves its identity with when connecting to an orchestrator. "
                + "Generated automatically on first launch.\n"
                + "Treat this like a password. Without it, any process on this machine could claim to "
                + "be this instance and inherit whatever access you have granted it. Rotate it by "
                + "clearing this value and restarting — you will be asked to approve the instance "
                + "again.");

        instanceName = configuration.getString("instanceName", CATEGORY_IDENTITY, "",
            "Human-readable name for this instance, shown in an orchestrator's roster and in tool "
                + "results. Defaults to this instance folder's name.\n"
                + "This is the one field here meant to be edited. Name it after what you are doing in "
                + "it — 'mymod dev', 'vanilla control' — because it is how you and a model will tell "
                + "several running games apart.");

        // Display
        showActivityBanner = configuration.getBoolean("showActivityBanner", CATEGORY_DISPLAY, true,
            "Show a small line at the top of the screen while an agent is working in this game: the "
                + "tool it is running and how far through it is, and its current task when it keeps a "
                + "task list in the orchestrator. It fades a few seconds after the work stops, hides "
                + "with F1, and is left out of client_screenshot captures. Takes effect at once.");
        healChunksAfterTeleport = configuration.getBoolean("healChunksAfterTeleport", CATEGORY_DISPLAY, true,
            "After the player is moved a long way at once (a teleport), check a few seconds later that the "
                + "chunks around them arrived and were drawn. Sections the renderer never built are "
                + "rebuilt, as F3+A does; chunks that never arrived are asked of the server again through "
                + "the companion. Each check is logged. Takes effect at once.");

        // Undo points
        undoPointsEnabled = configuration.getBoolean("enableUndoPoints", CATEGORY_UNDO, true,
            "Before server_set_blocks writes, record what each block it changes was, so the write can "
                + "be put back with server_undo or from the orchestrator app. Recorded only for blocks "
                + "the write actually changes, as it changes them, so it costs no extra pass over the "
                + "region. Kept in the world's mcmcp-undo folder. Takes effect at once.");
        undoSingleBlockWrites = configuration.getBoolean("recordSingleBlockWrites", CATEGORY_UNDO, false,
            "Also record an undo point for every server_set_block call, not only for batches. Useful "
                + "as an audit trail of an agent placing blocks one at a time; off by default because "
                + "each is a file of its own.");
        maxUndoPoints = configuration.getInt("maxUndoPoints", CATEGORY_UNDO, 50, 1, 1000,
            "How many undo points each writer keeps in a world: each companion player, and each agent\n"
                + "connection. The writer's oldest go first, so one busy agent does not push out another's.");
        maxUndoMegabytes = configuration.getInt("maxUndoMegabytes", CATEGORY_UNDO, 64, 0, 65536,
            "The most room, in megabytes, a world's undo points may take. The oldest go first; the "
                + "newest is always kept. A count alone does not bound the folder, because one large "
                + "fill over tile entities can outweigh hundreds of small writes. 0 for no size limit.");
        maxUndoPointsPerClient = configuration.getInt("maxUndoPointsPerClient", CATEGORY_UNDO, 500, 0, 1000000,
            "The most undo points all the connections of one client program keep in a world between them,\n"
                + "on top of maxUndoPoints for each connection. A script that connects afresh for every run is\n"
                + "a new writer each time, and without this each run's points stayed for good: one world\n"
                + "reached 8,900. The oldest go first. 0 for no ceiling.");
        maxUndoPointsTotal = configuration.getInt("maxUndoPointsTotal", CATEGORY_UNDO, 0, 0, 1000000,
            "The most undo points a world keeps, whoever made them. The oldest go first. 0 for no ceiling,\n"
                + "which is the default: maxUndoMegabytes already bounds the folder's size.");

        // Request journal
        journalEnabled = configuration.getBoolean("enabled", CATEGORY_JOURNAL, defaults.journal(),
            "Record each tool call as it starts and as it ends, one line each, in "
                + "mcmcp/journal/<side>-requests.log. After a crash, game_health's previousRun names the "
                + "calls that started and never finished. Arguments are summarised, never stored whole. "
                + "On by default on a dedicated server, where it is also the record of what was done and "
                + "by whom; off by default on a client. Takes effect at once.");
        journalMaxFileMb = configuration.getInt("maxFileMB", CATEGORY_JOURNAL, 5, 1, 100,
            "Size at which the journal starts a new file.");
        journalFiles = configuration.getInt("files", CATEGORY_JOURNAL, 3, 1, 20,
            "How many journal files are kept, the current one included. The oldest goes when a new one "
                + "starts; nothing is removed by age.");

        // Server companion
        companionEnabled = configuration.getBoolean("enabled", CATEGORY_COMPANION, defaults.companion(),
            "Let players' own MCMCP reach this server's tools over their game connection, with no MCP "
                + "port and no orchestrator link on the server. Only players named in allowedPlayers can "
                + "use it, and only if they also hold the mcmcp.companion.* permission nodes (operators "
                + "do by default). On by default on a dedicated server, where the empty allowlist keeps it "
                + "unused until you name someone: /mcmcp companion allow <player>. Takes effect at once.");
        companionAllowedPlayers = Arrays.asList(configuration.getStringList("allowedPlayers",
            CATEGORY_COMPANION, new String[0],
            "Players who may use the companion, by UUID (a name is accepted and resolved to a UUID when "
                + "the server starts). Empty means nobody. Being an operator is not enough on its own: a "
                + "player must be listed here as well. Read at once."));
        companionRegionPlayers = Arrays.asList(configuration.getStringList("regionPlayers",
            CATEGORY_COMPANION, new String[0],
            "Players who may replace, export and regenerate whole chunks through the companion "
                + "(server_import_regions, server_export_regions, server_regen_chunks, game_put_file), and list "
                + "and remove their own exports (server_list_exports, server_remove_export), by UUID "
                + "(a name is accepted and resolved to a UUID when the server starts). Empty means nobody. "
                + "They must also be on allowedPlayers. A permission mod granting mcmcp.companion.regions "
                + "works as well. Read at once."));
        companionMaxMessageMb = configuration.getInt("maxMessageMB", CATEGORY_COMPANION, 16, 1, 256,
            "Largest single message a player's client may send, after decompression. A client that "
                + "sends more loses its companion session; it is not kicked.");
        companionMaxOpenMessages = configuration.getInt("maxOpenMessages", CATEGORY_COMPANION, 8, 1, 64,
            "How many messages one client may have part-sent at once.");
        companionSendBudgetKbPerTick = configuration.getInt("sendBudgetKBPerTick", CATEGORY_COMPANION, 512,
            16, 16384,
            "Most data sent to one player's companion per tick (512 KB is about 10 MB/s). Keeps a large "
                + "result from crowding out the game's own traffic on that connection.");
        companionMaxQueuedMb = configuration.getInt("maxQueuedMB", CATEGORY_COMPANION, 32, 1, 1024,
            "Most data waiting to be sent to one player's companion. A reply that would pass it fails "
                + "with a tool error instead of growing the queue.");
        companionMaxSessionsPerPlayer = configuration.getInt("maxSessionsPerPlayer", CATEGORY_COMPANION, 8,
            1, 16,
            "MCP sessions one player's client may hold open through the companion at once. The one idle "
                + "longest is closed to make room, never one with a call running; when all have one, the "
                + "new session is refused until one finishes.");

        companionMaxConcurrentCalls = configuration.getInt("maxConcurrentCalls", CATEGORY_COMPANION, 4, 1, 16,
            "Tool calls one player may have running through the companion at once, all their agents "
                + "together. A call past it waits for a slot (slotWaitSeconds), and a freed slot goes to the "
                + "waiting call with the highest priority, then to the agent or script with the fewest calls "
                + "running. Teleports, leases, releases and stops are counted apart, up to the same number, "
                + "and so are single-position reads that load nothing (a block, a few tile entities, a "
                + "player's state).");
        companionSlotWaitSeconds = configuration.getInt("slotWaitSeconds", CATEGORY_COMPANION, 30, 0, 100,
            "How long a companion call waits for one of its player's call slots before it is refused "
                + "(maxConcurrentCalls). 0 refuses at once, as before. A call may ask for its own wait, and a "
                + "priority, in _meta: {\"mcmcp/slotWaitSeconds\": 90, \"mcmcp/priority\": \"high\"}.");
        companionNotifyOps = configuration.getBoolean("notifyOps", CATEGORY_COMPANION, true,
            "Tell online operators in chat when a player's agent changes something through the companion "
                + "(a write, a command): at most one grey line per player every ten seconds. Every such call "
                + "is also logged, and every call journalled, whether or not this is on.");
        companionNotifyMode = configuration.getString("notifyMode", CATEGORY_COMPANION, "chat",
            "How operators see those notices unless they chose for themselves with '/mcmcp notices': 'chat' "
                + "(a grey line per player every ten seconds), 'actionbar' (the same line above the hotbar, "
                + "kept out of the chat history), 'summary' (one chat line per player every five minutes with "
                + "a count and the latest change) or 'off'.",
            new String[] {"chat", "actionbar", "summary", "off"});

        maxPackedReadCells = configuration.getInt("maxPackedReadCells", CATEGORY_LIMITS, 1_048_576, 4096,
            16_777_216, "Most cells one server_get_blocks call with encoding 'packed' reads. Read in game-thread "
                + "slices of about 25 ms, so a large read never holds one tick.");
        maxSurfaceColumns = configuration.getInt("maxSurfaceColumns", CATEGORY_LIMITS, 262_144, 256, 4_194_304,
            "Most columns one server_get_blocks call with mode 'surface' reads (262,144 is 512 x 512).");
        changeLogEntries = configuration.getInt("changeLogEntries", CATEGORY_LIMITS, 262_144, 1024, 4_194_304,
            "How many block changes server_changes_since remembers; about 50 bytes each. Changes MCMCP makes "
                + "itself are not stored. Takes effect when the server starts.");

        maxWriteCells = configuration.getInt("maxWriteCells", CATEGORY_LIMITS, 1_048_576, 1024, 16_777_216,
            "Most cells one palette-mode server_set_blocks call writes. Written in game-thread batches of "
                + "maxBlockVolume.");
        writeCellsPerMinutePerCaller = configuration.getInt("writeCellsPerMinutePerCaller", CATEGORY_LIMITS,
            1_000_000, 1024, 100_000_000, "Most cells one caller (one agent, on the endpoint or of a companion player, or one job) writes "
                + "with palette-mode server_set_blocks in any minute.");

        // Chunk loading
        configuration.setCategoryComment(CATEGORY_CHUNKS, "How MCMCP loads chunks that are not already in "
            + "memory: server_keep_loaded, and load: true on a read or write. Every such load is rationed, "
            + "watched against the server's tick time and memory, and given back as soon as nothing needs "
            + "it. All read live.");
        chunkLoadsPerTick = configuration.getInt("loadsPerTick", CATEGORY_CHUNKS, 8, 1, 64,
            "Most chunks MCMCP loads from disk in one tick. About half a millisecond each for a vanilla "
                + "chunk; more for a modded one. Never more than 2 while the server is throttled.");
        chunkLoadsPerMinute = configuration.getInt("loadsPerMinute", CATEGORY_CHUNKS, 600, 20, 100000,
            "Most chunk loads MCMCP causes in any minute, for everyone together.");
        chunkLoadsPerMinutePerCaller = configuration.getInt("loadsPerMinutePerCaller", CATEGORY_CHUNKS, 400, 20,
            100000, "Most chunk loads one caller (one agent, on the endpoint or of a companion player, or one\n"
                + "job) causes in any minute.");
        chunkLingerMax = configuration.getInt("lingerMaxChunks", CATEGORY_CHUNKS, 512, 0, 4096,
            "Most chunks a screenshot's remote camera (or server_refresh_chunks) leaves loaded for up to 60 s\n"
                + "after it is done, so a contact sheet going back to a place it drew does not load it from disk\n"
                + "again and run out of loads per minute. They are already released, count toward no hold cap,\n"
                + "and are unloaded at once when chunk loading is not ok. /mcmcp chunks shows them. 0 turns it off.");
        chunkMaxHeld = configuration.getInt("maxHeldChunks", CATEGORY_CHUNKS, 1024, 1, 65536,
            "Most chunks MCMCP keeps loaded at once, for everyone together: the bound on its memory.");
        chunkMaxHeldPerCaller = configuration.getInt("maxHeldChunksPerCaller", CATEGORY_CHUNKS, 512, 0, 65536,
            "Most chunks one caller keeps loaded at once, so one agent cannot take the whole of\n"
                + "maxHeldChunks. A caller is one agent (on the endpoint, or of a companion player; each agent\n"
                + "through the orchestrator counts apart) or one background job. Other callers' holds never\n"
                + "count toward it. 512 chunks is about 360 x 360 blocks. 0 for no per-caller limit.");
        // A new key rather than a change to maxHeldChunksPerCaller's meaning alone: Forge writes every
        // default into the file, so 0 here must mean "the server's", not a number an install keeps (#214).
        chunkMaxHeldPerPlayer = configuration.getInt("maxHeldChunksPerPlayer", CATEGORY_CHUNKS, 0, 0, 65536,
            "Most chunks every agent of one companion player keeps loaded at once, together, so one\n"
                + "player's agents cannot take the whole of maxHeldChunks from other players. 0 (the default)\n"
                + "for no cap but maxHeldChunks. Each agent is still held to maxHeldChunksPerCaller.");
        chunkReadTileChunks = configuration.getInt("readTileChunks", CATEGORY_CHUNKS, 64, 16, 4096,
            "A load: true read over a large box (server_plan_view, server_count_blocks, server_find_blocks,\n"
                + "server_get_blocks surface and packed) loads, reads and gives back a piece of at most this\n"
                + "many chunks at a time, so a long survey never holds more than one piece. 64 chunks is\n"
                + "about 128 x 128 blocks.");
        chunkMaxCubesPerCall = configuration.getInt("maxCubesPerCall", CATEGORY_CHUNKS, 4096, 16, 65536,
            "Cubic Chunks worlds only: the most saved cubes (16 x 16 x 16 blocks) one call's load: true, or one\n"
                + "server_keep_loaded hold, loads at once. A call over it is refused before anything loads. A tiled\n"
                + "read counts each piece apart, and cuts a tall box into smaller pieces to stay within it. Cubes\n"
                + "ride on their column's hold and count toward no maxHeldChunks cap. 4096 is 64 chunks by 1,024\n"
                + "blocks of height.");
        chunkHoldIdleSeconds = configuration.getInt("holdIdleSeconds", CATEGORY_CHUNKS, 120, 10, 3600,
            "A hold nothing has read from or written to for this long is released.");
        chunkHoldMaxSeconds = configuration.getInt("holdMaxSeconds", CATEGORY_CHUNKS, 900, 60, 3600,
            "The lease a hold gets when it does not ask for one: how long it lasts before it must be\n"
                + "renewed (server_keep_loaded op=renew).");
        // A separate key rather than a wider holdMaxSeconds: Forge writes every default into the file, so
        // an existing install would keep its 900 whatever the new default said (#91).
        chunkHoldLongestLeaseSeconds = configuration.getInt("holdLongestLeaseSeconds", CATEGORY_CHUNKS, 14400,
            60, 86400, "The longest lease a hold may ask for with maxSeconds, for long tests. The idle\n"
                + "release (holdIdleSeconds, or the hold's own idleSeconds) still applies.");
        chunkMaxWaitSeconds = configuration.getInt("maxWaitSeconds", CATEGORY_CHUNKS, 60, 5, 600,
            "How long a call waits without any of its chunks loading before giving up with a 'server busy' "
                + "error. Counted from the last chunk it got, so a call that is still moving keeps waiting.");
        chunkThrottleMspt = configuration.getInt("throttleMspt", CATEGORY_CHUNKS, 40, 10, 500,
            "Mean tick time, in milliseconds, above which MCMCP loads at most 2 chunks a tick.");
        chunkPauseMspt = configuration.getInt("pauseMspt", CATEGORY_CHUNKS, 50, 10, 1000,
            "Mean tick time above which MCMCP loads nothing new. 50 ms is 20 ticks a second.");
        chunkPauseHeapPercent = configuration.getInt("pauseHeapPercent", CATEGORY_CHUNKS, 85, 10, 100,
            "Old-generation heap in use after garbage collection, in percent, above which MCMCP loads "
                + "nothing new.");
        chunkShedAfterSeconds = configuration.getInt("shedAfterSeconds", CATEGORY_CHUNKS, 30, 5, 3600,
            "After loading has been paused this long, MCMCP starts giving back what it holds, the "
                + "longest-idle hold first, until the server recovers.");

        // Server health
        configuration.setCategoryComment(CATEGORY_HEALTH, "How a server's MCMCP watches its own server: the "
            + "tick-time states of the chunks category (throttled, paused), a stall when the server thread\n"
            + "finishes no tick at all, and who is told. All read live.");
        healthStallDumpSeconds = configuration.getInt("stallDumpSeconds", CATEGORY_HEALTH, 10, 3, 600,
            "A dedicated server's thread that has finished no tick for this long is stalled: every thread's "
                + "stack is written\nto mcmcp/stalls/ under the game folder (once per stall), and calls that "
                + "change the world are refused\nuntil it ticks again.");
        healthHoldJobsMspt = configuration.getInt("holdJobsMspt", CATEGORY_HEALTH, 60, 10, 2000,
            "Mean tick time, in milliseconds, above which background jobs wait (and ops are told in yellow).\n"
                + "Looser than chunks.throttleMspt: a server at 45 ms is still at 20 TPS.");
        healthRefuseWritesMspt = configuration.getInt("refuseWritesMspt", CATEGORY_HEALTH, 100, 10, 5000,
            "Mean tick time above which calls that change the world are refused before they run (and ops are\n"
                + "told in red). 100 ms is 10 TPS. Old-generation heap above chunks.pauseHeapPercent refuses them too.");
        healthHoldJobsBelowTps = configuration.getInt("holdJobsBelowTps", CATEGORY_HEALTH, 15, 0, 20,
            "Real TPS (ticks a dedicated server finished in the last 5 s, by the wall clock) below which jobs\n"
                + "wait, as for holdJobsMspt. The mean tick time leaves out the time between ticks, so a server\n"
                + "thread that stops for seconds between quick ticks reads fast by it and slow by this. 0 turns it off.");
        healthRefuseWritesBelowTps = configuration.getInt("refuseWritesBelowTps", CATEGORY_HEALTH, 8, 0, 20,
            "Real TPS below which calls that change the world are refused, as for refuseWritesMspt. 0 turns it off.");
        healthTickBudgetMs = configuration.getInt("mcmcpTickBudgetMs", CATEGORY_HEALTH, 15, 1, 50,
            "Most of each server tick MCMCP spends running its calls' work, in milliseconds, taking turns\n"
                + "between callers. At most 5 while jobs are held, and one task a tick while writes are refused.\n"
                + "A task already started always finishes, and at least one runs every tick.");
        healthFastTileEntityList = configuration.getBoolean("fastTileEntityList", CATEGORY_HEALTH, true,
            "Replace each server world's list of loaded tile entities with one that looks an entry up in a\n"
                + "set. Vanilla scans the whole list for every tile entity added while tile entities tick, which\n"
                + "on a server with tens of thousands of them makes chunk loads cost seconds. Read as a world\n"
                + "loads, so a change needs a server restart.");
        healthStorageWarnMb = configuration.getInt("storageWarnMegabytes", CATEGORY_HEALTH, 2048, 0, 1048576,
            "Once MCMCP's own files in this game's folder (undo points, region exports and backups, uploads,\n"
                + "dumps) take this much, calls that add more carry a storageWarning. Nothing is deleted. 0 turns\n"
                + "the size warning off.");
        healthStorageWarnFreePercent = configuration.getInt("storageWarnFreePercent", CATEGORY_HEALTH, 5, 0, 50,
            "The same warning when the disk has less than this share free, whatever MCMCP's own files take.\n"
                + "0 turns it off.");
        healthNotifyOps = configuration.getBoolean("notifyOps", CATEGORY_HEALTH, true,
            "Tell online operators in chat when the server's health changes: throttled, paused or stalled, "
                + "and back to OK. Only while MCMCP has a call or job going (or within a minute of one), or for "
                + "a stall; MCP sessions are told every change regardless.");
        healthAlertIntervalSeconds = configuration.getInt("alertIntervalSeconds", CATEGORY_HEALTH, 60, 10, 3600,
            "At most one chat alert per health state in this many seconds, so a server hovering at a "
                + "threshold does not flood chat.");

        // Region import and export (#260)
        configuration.setCategoryComment(CATEGORY_REGIONS, "Whole-chunk import, export and regeneration of Anvil "
            + "region data on a running server\n(server_import_regions, server_export_regions, server_regen_chunks, "
            + "game_put_file). All read live.");
        regionImportEnabled = configuration.getBoolean("enableRegionImport", CATEGORY_REGIONS, true,
            "Allow server_import_regions and server_regen_chunks to replace chunks. Endpoint callers also need\n"
                + "permissions.allowWorldEdits; companion callers need the mcmcp.companion.regions node.");
        regionChunksPerTick = configuration.getInt("chunksPerTick", CATEGORY_REGIONS, 4, 1, 32,
            "Most chunks an import or regeneration replaces in one server tick.");
        regionMaxUploadFileMb = configuration.getInt("maxUploadFileMB", CATEGORY_REGIONS, 64, 1, 1024,
            "Largest single file game_put_file accepts, in megabytes. A region file is at most a few.");
        regionMaxInboxMb = configuration.getInt("maxInboxMB", CATEGORY_REGIONS, 4096, 1, 1_048_576,
            "Most one caller's upload inbox (mcmcp/inbox/<caller>/ under the game folder) may hold, in megabytes.\n"
                + "game_storage expires old uploads; game_put_file with delete: true removes a group.");

        // Orchestrator link
        orchestratorEnabled = configuration.getBoolean("enableOrchestratorLink", CATEGORY_ORCHESTRATOR,
            defaults.orchestratorLink(),
            "Connect out to an MCMCP orchestrator, so several running game instances can be driven "
                + "through one MCP endpoint.\n"
                + "Harmless when no orchestrator is running: the link retries quietly in the "
                + "background and the game is unaffected. This does not replace the HTTP endpoint "
                + "above — both run, and either can be used on its own.");

        orchestratorHost = configuration.getString("orchestratorHost", CATEGORY_ORCHESTRATOR, "127.0.0.1",
            "Host the orchestrator is listening on.\n"
                + "Only loopback is supported today. The link carries this instance's secret and then "
                + "full control of this game, and it is not encrypted yet — do not point it across a "
                + "network.");

        orchestratorPort = configuration.getInt("orchestratorPort", CATEGORY_ORCHESTRATOR, 25580, 1024, 65535,
            "TCP port the orchestrator is listening on.");

        orchestratorBackoffInitialMillis = configuration.getInt("reconnectBackoffMillis",
            CATEGORY_ORCHESTRATOR, 1000, 100, 60000,
            "How long to wait before the first reconnect attempt, in milliseconds. The delay doubles "
                + "after each failure up to reconnectBackoffMaxMillis.");

        orchestratorBackoffMaxMillis = configuration.getInt("reconnectBackoffMaxMillis",
            CATEGORY_ORCHESTRATOR, 30000, 1000, 600000,
            "Longest gap between reconnect attempts, in milliseconds.\n"
                + "The common case is no orchestrator installed at all, so this wants to be long "
                + "enough that retrying costs nothing and short enough that starting the app is "
                + "noticed within a few seconds of it being ready.");

        // Permissions
        allowCommands = configuration.getBoolean("allowCommands", CATEGORY_PERMISSIONS, defaults.endpointCommands(),
            "Allow tools that run chat commands. On the client endpoint these execute with the player's "
                + "own permission level, exactly as if typed.");

        blockedCommands = new HashSet<>(Arrays.asList(configuration.getStringList("blockedCommands",
            CATEGORY_PERMISSIONS, new String[] { "stop", "op", "deop", "ban", "ban-ip", "whitelist" },
            "Command names refused by the command tools, without the leading slash.\n"
                + "A blocklist is a backstop, not a security boundary — commands can be spelled in ways "
                + "this does not catch. The real boundary is the permission level the command runs at.")));

        allowPlayerControl = configuration.getBoolean("allowPlayerControl", CATEGORY_PERMISSIONS, true,
            "Allow tools that move the player, turn the camera, and press keys or mouse buttons. "
                + "Client endpoint only.");

        allowInventoryChanges = configuration.getBoolean("allowInventoryChanges", CATEGORY_PERMISSIONS, true,
            "Allow tools that change inventory: selecting a hotbar slot, swapping, dropping items.");

        allowWorldEdits = configuration.getBoolean("allowWorldEdits", CATEGORY_PERMISSIONS, false,
            "Allow tools that write world state directly (setting blocks, spawning or removing entities) "
                + "rather than through player actions.\n"
                + "Off by default. Direct world writes bypass protections, claims and event handlers that "
                + "other mods rely on, so they are a fundamentally different grant from 'act as the "
                + "player'.");

        notPairedBlocks = Arrays.asList(configuration.getStringList("notPairedBlocks", CATEGORY_WRITES,
            new String[] { "lbe:*_table" },
            "Blocks the bulk writes never write as two-part, though they carry a stored 'upper' or 'top' "
                + "flag: one block class can be a tall cabinet and a one-cell table, and only the class "
                + "knows which. Patterns as server_find_blocks takes them: 'mod:block', 'mod:*_table'. "
                + "LBE's casino tables are one cell, its cabinets two."));

        pairedBlocks = Arrays.asList(configuration.getStringList("pairedBlocks", CATEGORY_WRITES,
            new String[] { "csm:portable_toilet" },
            "Blocks the bulk writes write as two-part because of their stored 'upper' or 'top' flag. "
                + "A flag alone is not enough: CSM's cable trays use 'top' for a tray hung high in one "
                + "cell. Without this list a flagged block pairs only when its upper half drops nothing "
                + "and its lower half drops an item, as doors do; otherwise the write leaves it one cell "
                + "and names it under pairs.suspected. notPairedBlocks wins over this list. Patterns as "
                + "server_find_blocks takes them. CSM's portable toilet drops from both halves."));

        allowScreenshots = configuration.getBoolean("allowScreenshots", CATEGORY_PERMISSIONS, true,
            "Allow the screenshot tools. Client endpoint only. Screenshots capture whatever is on screen, "
                + "including any other window content composited into the game's framebuffer.");

        allowLogAccess = configuration.getBoolean("allowLogAccess", CATEGORY_PERMISSIONS, true,
            "Allow reading the tail of the game log. Useful for debugging; note that logs can contain "
                + "server addresses, player names and mod diagnostics.");

        allowChat = configuration.getBoolean("allowChat", CATEGORY_PERMISSIONS, true,
            "Allow sending chat messages as the player. Client endpoint only.");

        allowRawPayloads = configuration.getBoolean("allowRawPayloads", CATEGORY_PERMISSIONS, false,
            "Allow client_send_payload: send hand-made custom-payload packets on a mod's network channel "
                + "to the server this client is on, as a modified client could, to test that mod's "
                + "server-side checks. Client endpoint only.\n"
                + "Off by default. A forged packet reaches whatever server the client has joined, live ones "
                + "included; turn it on in a dev environment.");

        allowProcessControl = configuration.getBoolean("allowProcessControl", CATEGORY_PERMISSIONS,
            defaults.endpointProcessControl(),
            "Allow tools that end the game process: client_quit, and server_stop on the server "
                + "endpoint.\n"
                + "On by default, and a switch of its own rather than a corner of allowPlayerControl, "
                + "because it is the one capability whose exercise also ends the endpoint that has "
                + "it. On a dev instance that is the point -- stop cleanly, relaunch, re-measure -- "
                + "and gating it by default would defeat it. Turn it off on anything somebody else "
                + "is playing on.\n"
                + "Worlds are saved on the way out either way, the same as the Quit Game button and "
                + "the /stop command.");

        // Limits
        maxSessions = configuration.getInt("maxSessions", CATEGORY_LIMITS, 8, 1, 64,
            "Concurrent MCP sessions per endpoint. Each permitted session reserves an HTTP worker "
                + "thread so its event stream cannot starve request handling.");

        sessionIdleTimeoutSeconds = configuration.getInt("sessionIdleTimeoutSeconds", CATEGORY_LIMITS,
            1800, 30, 86400,
            "Drop a session after this many seconds without traffic. Clients crash without saying "
                + "goodbye; without this, their sessions accumulate until the game restarts.");

        workerThreads = configuration.getInt("workerThreads", CATEGORY_LIMITS, 4, 2, 32,
            "HTTP worker threads for handling requests, on top of the one reserved per session.");

        gameThreadTimeoutMillis = configuration.getInt("gameThreadTimeoutMillis", CATEGORY_LIMITS, 5000,
            100, 60000,
            "How long a tool waits for the game thread to run its work before failing.\n"
                + "This is a timeout on the game thread getting around to the task, not on the task "
                + "itself. A loaded server can take several ticks; 5 seconds is generous for that and "
                + "short enough that a stuck endpoint is noticed.");

        maxScanRadius = configuration.getInt("maxScanRadius", CATEGORY_LIMITS, 32, 1, 128,
            "Largest radius, in blocks, that block-scanning tools will search. Entity searches are\n"
                + "not bound by it: they cost the chunks they cross, not the cube of the radius.\n"
                + "Scans run on the game thread, and cost grows with the cube of this number. 32 is "
                + "already 260,000 blocks per call.");

        maxBlockVolume = configuration.getInt("maxBlockVolume", CATEGORY_LIMITS, 32768, 64, 262144,
            "Most blocks a single bulk read or write may touch, counted as the volume of the region.\n"
                + "The default is a 32x32x32 cube. Bulk operations run in one game-thread task, so this "
                + "is directly a bound on how long one MCP call can stall the tick loop — a 64x64x64 "
                + "region is 262,144 block writes and will visibly freeze the server.");

        maxInputTicks = configuration.getInt("maxInputTicks", CATEGORY_LIMITS, 200, 1, 1200,
            "Longest a single input tool may hold a key or button down, in ticks (20 ticks = 1 second). "
                + "Bounds how far one call can move the player before the model gets to look again.");

        maxInputLockSeconds = configuration.getInt("maxInputLockSeconds", CATEGORY_LIMITS, 1800, 5, 7200,
            "Longest client_input_lock may hold the keyboard and mouse away from the player, in "
                + "seconds. The lock always expires on its own, so a model that stops answering "
                + "cannot leave the machine locked; this is the ceiling on how long that takes. "
                + "Pressing Escape twice releases it immediately whatever this is set to.");

        clientStallSeconds = configuration.getInt("clientStallSeconds", CATEGORY_LIMITS, 15, 5, 600,
            "How long the client thread may go without finishing a frame or tick before MCMCP treats it "
                + "as stalled: it releases the mouse cursor if the game had captured it and reports the stall "
                + "through game_health and the orchestrator. A stall that lasts a minute also logs the "
                + "thread's stack.\n"
                + "A world load stops frames too, which is why this is not shorter. Releasing the cursor "
                + "during a load is harmless; the game has not captured it under a loading screen.");

        keepAwakeSeconds = configuration.getInt("keepAwakeSeconds", CATEGORY_LIMITS, 300, 0, 3600,
            "How long after a client tool call MCMCP keeps the client's frame rate up while its window "
                + "is in the background, in seconds; also for as long as client_input_lock is held. "
                + "0 turns this off.\n"
                + "A mod such as FPS Reducer drops an unfocused client to a few frames a second, and "
                + "everything an agent does goes through those frames: chunks arrive and render slowly, "
                + "and surveys read whole regions as unloaded.");

        keepAwakeFps = configuration.getInt("keepAwakeFps", CATEGORY_LIMITS, 60, 10, 260,
            "The frame limit MCMCP holds the client at while keeping it awake. Only ever raises the "
                + "limit, never lowers it, and gives the previous value back afterwards. 260 is "
                + "unlimited.");

        maxLogLines = configuration.getInt("maxLogLines", CATEGORY_LIMITS, 500, 10, 5000,
            "Most log lines returnable in one call.");

        ensureAuthToken();
        ensureIdentity();
    }

    /**
     * Generates and persists the instance id, secret and default label when they are missing.
     *
     * <p>Runs on every load, not just the first: clearing any one of the three in the file is the
     * documented way to rotate it, and each is regenerated independently so clearing the secret does
     * not silently change the id and cost the user their orchestrator approval as well.
     *
     * <p>Unlike {@link #ensureAuthToken()} this is unconditional — it does not check whether the
     * orchestrator link is enabled. The identity is also what {@code /mcmcp status} and
     * {@code mcmcp_endpoint_info} report, and an instance that can be told apart from its neighbours
     * is useful whether or not it is currently linked to anything.
     */
    private static String canonicalPath(File directory) {
        try {
            return directory.getCanonicalPath();
        }
        catch (java.io.IOException e) {
            return directory.getAbsolutePath();
        }
    }

    private static void ensureIdentity() {
        String directoryName = gameDirectory == null ? null : gameDirectory.getName();
        boolean changed = false;

        // A copied game folder carries the original's id and secret, and with them took its place in
        // an orchestrator's roster (#188). Where the identity was generated is recorded, so a copy can
        // be told from a move: the original is still there, with this id.
        String here = gameDirectory == null ? "" : canonicalPath(gameDirectory);
        if (!here.isEmpty() && !instanceId.trim().isEmpty() && !instanceHome.trim().isEmpty()
            && McmcpIdentity.isCopyOf(new File(instanceHome.trim()), gameDirectory, instanceId)) {
            Mcmcp.LOGGER.warn("MCMCP: this game folder (" + here + ") is a copy of " + instanceHome.trim()
                + ", which still has the instance id " + instanceId + ". Two games cannot share one identity, "
                + "so this one is being given its own; an orchestrator will ask to approve it as a new game.");
            String originalName = new File(instanceHome.trim()).getName();
            if (instanceName.trim().equals(originalName)) {
                // The label was the original folder's name by default; this folder has its own.
                instanceName = "";
            }
            instanceId = "";
            instanceSecret = "";
        }
        if (!here.isEmpty() && !here.equals(instanceHome.trim())) {
            instanceHome = here;
            configuration.get(CATEGORY_IDENTITY, "instanceHome", "").set(instanceHome);
            changed = true;
        }

        if (instanceId.trim().isEmpty()) {
            instanceId = McmcpIdentity.generateInstanceId(directoryName);
            configuration.get(CATEGORY_IDENTITY, "instanceId", "").set(instanceId);
            changed = true;
        }
        if (instanceSecret.trim().isEmpty()) {
            instanceSecret = McmcpIdentity.generateSecret();
            configuration.get(CATEGORY_IDENTITY, "instanceSecret", "").set(instanceSecret);
            changed = true;
        }
        if (instanceName.trim().isEmpty()) {
            instanceName = directoryName == null || directoryName.isEmpty() ? instanceId : directoryName;
            configuration.get(CATEGORY_IDENTITY, "instanceName", "").set(instanceName);
            changed = true;
        }

        if (changed) {
            configuration.save();
            Mcmcp.LOGGER.info("MCMCP instance identity: " + instanceId + " (\"" + instanceName + "\")");
        }
    }

    /**
     * Generates and persists a token when authentication is on and none is set.
     *
     * <p>128 bits from {@link SecureRandom}. The alternative — a token derived from something in the
     * install, or a fixed default — would be identical across every copy of the mod, which is the
     * same as having no token at all.
     */
    private static void ensureAuthToken() {
        if (!requireAuth || !authToken.trim().isEmpty()) {
            return;
        }

        byte[] entropy = new byte[16];
        new SecureRandom().nextBytes(entropy);
        StringBuilder token = new StringBuilder(32);
        for (byte b : entropy) {
            token.append(Character.forDigit((b >> 4) & 0xF, 16));
            token.append(Character.forDigit(b & 0xF, 16));
        }
        authToken = token.toString();

        configuration.get(CATEGORY_ENDPOINTS, "authToken", "").set(authToken);
        configuration.save();
        Mcmcp.LOGGER.info("MCMCP generated a new API token and saved it to the config file. "
            + "Retrieve it with '/mcmcp token' in-game, or read config/mcmcp.cfg.");
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    public static boolean isClientEndpointEnabled() {
        return clientEndpointEnabled;
    }

    public static boolean isServeSingleplayerEnabled() {
        return serveSingleplayerEnabled;
    }

    public static boolean isServerEndpointEnabled() {
        return serverEndpointEnabled;
    }

    public static String getAuthToken() {
        return authToken;
    }

    public static boolean isAllowCommands() {
        return allowCommands;
    }

    public static boolean isCommandBlocked(String command) {
        if (command == null) {
            return true;
        }
        String name = command.trim();
        if (name.startsWith("/")) {
            name = name.substring(1);
        }
        int space = name.indexOf(' ');
        if (space > 0) {
            name = name.substring(0, space);
        }
        return blockedCommands.contains(name.toLowerCase(java.util.Locale.ROOT));
    }

    public static boolean isAllowRawPayloads() {
        return allowRawPayloads;
    }

    public static boolean isAllowPlayerControl() {
        return allowPlayerControl;
    }

    public static boolean isAllowInventoryChanges() {
        return allowInventoryChanges;
    }

    public static boolean isAllowWorldEdits() {
        return allowWorldEdits;
    }

    public static List<String> getNotPairedBlocks() {
        return notPairedBlocks;
    }

    public static List<String> getPairedBlocks() {
        return pairedBlocks;
    }

    public static boolean isAllowScreenshots() {
        return allowScreenshots;
    }

    /** Whether the in-game activity line is shown. Read live, every frame. */
    /** Whether server_set_blocks records undo points. Read live. */
    public static boolean isUndoPointsEnabled() {
        return undoPointsEnabled;
    }

    /** Whether server_set_block records one too. Read live. */
    public static boolean isUndoSingleBlockWrites() {
        return undoSingleBlockWrites;
    }

    public static int getMaxUndoPoints() {
        return maxUndoPoints;
    }

    /** The most megabytes a world's undo points may take, or 0 for no limit. Read live. */
    public static int getMaxUndoMegabytes() {
        return maxUndoMegabytes;
    }

    public static int getMaxUndoPointsPerClient() {
        return maxUndoPointsPerClient;
    }

    public static int getMaxUndoPointsTotal() {
        return maxUndoPointsTotal;
    }

    public static boolean isShowActivityBanner() {
        return showActivityBanner;
    }

    public static boolean isHealChunksAfterTeleport() {
        return healChunksAfterTeleport;
    }

    public static boolean isAllowLogAccess() {
        return allowLogAccess;
    }

    public static boolean isAllowChat() {
        return allowChat;
    }

    public static boolean isAllowProcessControl() {
        return allowProcessControl;
    }

    public static int getMaxScanRadius() {
        return maxScanRadius;
    }

    public static int getMaxBlockVolume() {
        return maxBlockVolume;
    }

    public static int getMaxInputTicks() {
        return maxInputTicks;
    }

    public static int getMaxInputLockSeconds() {
        return maxInputLockSeconds;
    }

    public static int getClientStallSeconds() {
        return clientStallSeconds;
    }

    public static int getKeepAwakeSeconds() {
        return keepAwakeSeconds;
    }

    public static int getKeepAwakeFps() {
        return keepAwakeFps;
    }

    public static int getMaxLogLines() {
        return maxLogLines;
    }

    public static boolean isCompanionEnabled() {
        return companionEnabled;
    }

    /**
     * Turns the companion on or off and saves the change. Backs {@code /mcmcp companion on|off}.
     */
    public static synchronized void setCompanionEnabled(boolean enabled) {
        companionEnabled = enabled;
        if (configuration != null) {
            configuration.get(CATEGORY_COMPANION, "enabled", enabled).set(enabled);
            configuration.save();
        }
    }

    /** The allowlist as written: UUIDs, and any names not yet resolved. */
    public static List<String> getCompanionAllowedPlayers() {
        return companionAllowedPlayers;
    }

    /** Replaces the allowlist and saves it. Backs {@code /mcmcp companion allow|revoke}. */
    public static synchronized void setCompanionAllowedPlayers(List<String> players) {
        companionAllowedPlayers = new ArrayList<>(players);
        if (configuration != null) {
            configuration.get(CATEGORY_COMPANION, "allowedPlayers", new String[0])
                .set(players.toArray(new String[0]));
            configuration.save();
        }
    }

    /** The players who hold the regions class without a permission mod: UUIDs, and names not yet resolved. */
    public static List<String> getCompanionRegionPlayers() {
        return companionRegionPlayers;
    }

    /** Replaces the regions list and saves it. Backs {@code /mcmcp companion regions allow|revoke}. */
    public static synchronized void setCompanionRegionPlayers(List<String> players) {
        companionRegionPlayers = new ArrayList<>(players);
        if (configuration != null) {
            configuration.get(CATEGORY_COMPANION, "regionPlayers", new String[0])
                .set(players.toArray(new String[0]));
            configuration.save();
        }
    }

    public static int getCompanionMaxMessageBytes() {
        return companionMaxMessageMb * 1024 * 1024;
    }

    public static int getCompanionMaxOpenMessages() {
        return companionMaxOpenMessages;
    }

    public static int getCompanionSendBudgetBytesPerTick() {
        return companionSendBudgetKbPerTick * 1024;
    }

    public static long getCompanionMaxQueuedBytes() {
        return companionMaxQueuedMb * 1024L * 1024L;
    }

    public static int getCompanionMaxSessionsPerPlayer() {
        return companionMaxSessionsPerPlayer;
    }

    public static int getCompanionSlotWaitSeconds() {
        return companionSlotWaitSeconds;
    }

    public static int getCompanionMaxConcurrentCalls() {
        return companionMaxConcurrentCalls;
    }

    /** How operators see agent notices unless they chose for themselves: chat, actionbar, summary or off. */
    public static String getCompanionNotifyMode() {
        return companionNotifyMode;
    }

    public static boolean isCompanionNotifyOps() {
        return companionNotifyOps;
    }

    public static int getMaxPackedReadCells() {
        return maxPackedReadCells;
    }

    public static int getMaxSurfaceColumns() {
        return maxSurfaceColumns;
    }

    public static int getChangeLogEntries() {
        return changeLogEntries;
    }

    public static int getGameThreadTimeoutMillis() {
        return gameThreadTimeoutMillis;
    }

    public static int getMaxWriteCells() {
        return maxWriteCells;
    }

    public static int getWriteCellsPerMinutePerCaller() {
        return writeCellsPerMinutePerCaller;
    }

    public static int getChunkLoadsPerTick() {
        return chunkLoadsPerTick;
    }

    public static int getChunkLoadsPerMinute() {
        return chunkLoadsPerMinute;
    }

    public static int getChunkLoadsPerMinutePerCaller() {
        return chunkLoadsPerMinutePerCaller;
    }

    public static int getChunkMaxHeld() {
        return chunkMaxHeld;
    }

    public static int getChunkLingerMax() {
        return chunkLingerMax;
    }

    public static int getChunkMaxHeldPerCaller() {
        return chunkMaxHeldPerCaller;
    }

    /** 0 for the server's cap: see HoldLedger.Caps#playerLimit. */
    public static int getChunkMaxHeldPerPlayer() {
        return chunkMaxHeldPerPlayer;
    }

    public static int getChunkReadTileChunks() {
        return chunkReadTileChunks;
    }

    /** Cubic Chunks worlds: the most cubes one call loads at once (#252). */
    public static int getChunkMaxCubesPerCall() {
        return chunkMaxCubesPerCall;
    }

    public static int getChunkHoldIdleSeconds() {
        return chunkHoldIdleSeconds;
    }

    public static int getChunkHoldMaxSeconds() {
        return chunkHoldMaxSeconds;
    }

    /** The longest lease a hold may ask for; never shorter than the default lease. */
    public static int getChunkHoldLongestLeaseSeconds() {
        return Math.max(chunkHoldMaxSeconds, chunkHoldLongestLeaseSeconds);
    }

    public static int getChunkMaxWaitSeconds() {
        return chunkMaxWaitSeconds;
    }

    public static int getChunkThrottleMspt() {
        return chunkThrottleMspt;
    }

    public static int getChunkPauseMspt() {
        return chunkPauseMspt;
    }

    public static int getChunkPauseHeapPercent() {
        return chunkPauseHeapPercent;
    }

    public static int getChunkShedAfterSeconds() {
        return chunkShedAfterSeconds;
    }

    public static boolean isHealthNotifyOps() {
        return healthNotifyOps;
    }

    public static int getHealthAlertIntervalSeconds() {
        return healthAlertIntervalSeconds;
    }

    public static int getHealthStallDumpSeconds() {
        return healthStallDumpSeconds;
    }

    public static int getHealthHoldJobsMspt() {
        return healthHoldJobsMspt;
    }

    public static int getHealthRefuseWritesMspt() {
        return healthRefuseWritesMspt;
    }

    public static int getHealthHoldJobsBelowTps() {
        return healthHoldJobsBelowTps;
    }

    public static int getHealthRefuseWritesBelowTps() {
        return healthRefuseWritesBelowTps;
    }

    public static boolean isHealthFastTileEntityList() {
        return healthFastTileEntityList;
    }

    public static long getHealthStorageWarnBytes() {
        return healthStorageWarnMb * 1024L * 1024L;
    }

    public static int getHealthStorageWarnFreePercent() {
        return healthStorageWarnFreePercent;
    }

    public static int getHealthTickBudgetMs() {
        return healthTickBudgetMs;
    }

    public static boolean isRegionImportEnabled() {
        return regionImportEnabled;
    }

    public static int getRegionChunksPerTick() {
        return regionChunksPerTick;
    }

    public static long getRegionMaxUploadFileBytes() {
        return regionMaxUploadFileMb * 1024L * 1024L;
    }

    public static long getRegionMaxInboxBytes() {
        return regionMaxInboxMb * 1024L * 1024L;
    }

    public static boolean isJournalEnabled() {
        return journalEnabled;
    }

    public static long getJournalMaxFileBytes() {
        return journalMaxFileMb * 1024L * 1024L;
    }

    public static int getJournalFiles() {
        return journalFiles;
    }

    public static boolean isDedicatedServer() {
        return dedicatedServer;
    }

    public static boolean isOrchestratorLinkEnabled() {
        return orchestratorEnabled;
    }

    /** This instance's identity. Never put {@code getInstanceSecret()} anywhere a human can read it. */
    public static McmcpIdentity identity() {
        return new McmcpIdentity(instanceId, instanceSecret, instanceName);
    }

    /** Builds the immutable settings snapshot the orchestrator link runs with. */
    public static LinkSettings linkSettings() {
        return LinkSettings.builder()
            .enabled(orchestratorEnabled)
            .host(orchestratorHost)
            .port(orchestratorPort)
            .backoffInitialMillis(orchestratorBackoffInitialMillis)
            .backoffMaxMillis(orchestratorBackoffMaxMillis)
            .workerThreads(workerThreads)
            .build();
    }

    /** Builds the immutable settings snapshot one endpoint runs with. */
    public static McpEndpointSettings settingsFor(McmcpSide side) {
        return McpEndpointSettings.builder()
            .bindAddress(bindAddress)
            .port(side.isClient() ? clientPort : serverPort)
            .portFallback(portFallback)
            .path(endpointPath)
            .requireAuth(requireAuth)
            .authToken(authToken)
            .allowedOrigins(allowedOrigins)
            .maxSessions(maxSessions)
            .sessionIdleTimeoutMillis(sessionIdleTimeoutSeconds * 1000L)
            .workerThreads(workerThreads)
            .gameThreadTimeoutMillis(gameThreadTimeoutMillis)
            .build();
    }
}
