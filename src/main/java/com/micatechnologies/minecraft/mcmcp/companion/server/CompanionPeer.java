package com.micatechnologies.minecraft.mcmcp.companion.server;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionOutbox;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionProtocol;
import com.micatechnologies.minecraft.mcmcp.companion.CompanionReassembler;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.Nullable;

/**
 * One connected player's companion state on the server: their frames being reassembled, the
 * principal their calls run as, the MCP sessions their client has open through the companion, and
 * the replies waiting to go back.
 *
 * <p>The player is identified by the connection the frames arrived on, never by anything inside
 * them. A client is untrusted code, and a request that names its own sender could name anyone.
 */
final class CompanionPeer {

    final UUID playerId;
    final String playerName;

    /** Fed from the netty thread only. */
    final CompanionReassembler reassembler;

    final CompanionOutbox outbox = new CompanionOutbox(CompanionProtocol.S2C_FRAME);

    /** Tool calls running and waiting, against {@code companion.maxConcurrentCalls}, shared fairly (#234). */
    final com.micatechnologies.minecraft.mcmcp.companion.CallSlots slots =
        new com.micatechnologies.minecraft.mcmcp.companion.CallSlots();

    /** Control calls running now ({@code CompanionPolicy.isControlCall}), against the same number. */
    final AtomicInteger runningControlCalls = new AtomicInteger();

    /** Probes running now ({@code CompanionPolicy.isProbeCall}), against the same number. */
    final AtomicInteger runningProbeCalls = new AtomicInteger();

    /** Calls that only wait, running now ({@code CompanionPolicy.isIdleCall}), against the same number. */
    final AtomicInteger runningIdleCalls = new AtomicInteger();

    /** Event waits open now ({@code CompanionPolicy.isWaitCall}), against {@code MAX_WAITS_PER_PLAYER}. */
    final AtomicInteger runningWaits = new AtomicInteger();

    /**
     * Who this player's calls run as. Created at hello; its grants are replaced in place when they
     * change, so every session sees the change at once.
     */
    final Principal principal;

    /** Sessions by the client's key, oldest first so the oldest is the one evicted. */
    private final Map<String, McpSession> sessions = new LinkedHashMap<>();

    /** The client asked for the companion; grants are kept current for it from then on. */
    private volatile boolean helloReceived;

    /** Set when the peer broke the protocol; its frames are ignored until it reconnects. */
    private volatile boolean broken;

    // Operator notices: calls since the last one, and when that was.
    private final List<String> unreported = new ArrayList<>();
    private long lastNoticeMillis;

    CompanionPeer(UUID playerId, String playerName, int maxMessageBytes, int maxOpenMessages) {
        this.playerId = playerId;
        this.playerName = playerName;
        this.reassembler = new CompanionReassembler(maxMessageBytes, maxOpenMessages);
        this.principal = Principal.companion(playerId.toString(), playerName, Collections.emptySet());
    }

    boolean isGranted() {
        return !broken && !principal.getClasses().isEmpty();
    }

    boolean isHelloReceived() {
        return helloReceived;
    }

    void markHelloReceived() {
        helloReceived = true;
    }

    boolean isBroken() {
        return broken;
    }

    void markBroken() {
        broken = true;
        principal.setClasses(Collections.emptySet());
    }

    /**
     * The session for a client key, created on first use, or null when there is no room for a new one.
     *
     * <p>Opening one past {@code max} closes the session idle longest, and never one with a call
     * running: closing the oldest cancelled whatever it was doing (#211). Several agents and their
     * scripts each open a session on one player, and the oldest was usually the orchestrator's,
     * mid-call, so its calls failed at random with "Session closed" or "cancelled while waiting for
     * chunks". When every session has a call running, nothing is closed and the caller is told to
     * retry. A client still using a closed session gets a new one on its next message.
     */
    @Nullable
    synchronized McpSession session(String key, int max) {
        McpSession session = sessions.get(key);
        if (session != null) {
            return session;
        }
        while (sessions.size() >= max) {
            String idlest = null;
            long idleSince = Long.MAX_VALUE;
            for (Map.Entry<String, McpSession> entry : sessions.entrySet()) {
                McpSession candidate = entry.getValue();
                // A call waiting for a slot is not in flight yet, and its session is not idle (#234).
                if (!candidate.hasInflightRequests() && !slots.hasWaiting(entry.getKey())
                    && candidate.getLastActivityMillis() < idleSince) {
                    idlest = entry.getKey();
                    idleSince = candidate.getLastActivityMillis();
                }
            }
            if (idlest == null) {
                return null;
            }
            sessions.remove(idlest).close();
            com.micatechnologies.minecraft.mcmcp.Mcmcp.LOGGER.info("MCMCP companion: closed " + playerName
                + "'s session " + idlest + ", idle " + Math.max(0L, (System.currentTimeMillis() - idleSince) / 1000L)
                + " s, to open a new one (companion.maxSessionsPerPlayer " + max + ")");
        }
        session = new McpSession(playerId + "/" + key, System.currentTimeMillis());
        session.setPrincipal(principal);
        sessions.put(key, session);
        return session;
    }

    @Nullable
    synchronized McpSession existingSession(String key) {
        return sessions.get(key);
    }

    synchronized void closeSession(String key) {
        McpSession session = sessions.remove(key);
        if (session != null) {
            session.close();
        }
        // Its calls still waiting for a slot go with it: run later, nobody would be waiting (#234).
        slots.removeWaiting(key, null);
    }

    /** Every session, with its key, for draining their notification queues. */
    synchronized List<Map.Entry<String, McpSession>> sessionEntries() {
        return new ArrayList<>(sessions.entrySet());
    }

    synchronized Collection<McpSession> sessions() {
        return Collections.unmodifiableList(new ArrayList<>(sessions.values()));
    }

    /** Closes every session, cancelling what they had running. The outbox is left to drain. */
    synchronized void closeSessions() {
        // And what they had waiting for a slot (#234): access revoked, it must not run later.
        slots.clearWaiting();
        for (McpSession session : sessions.values()) {
            session.close();
        }
        sessions.clear();
    }

    /** Ends everything: running calls are cancelled, queued replies dropped. */
    synchronized void close() {
        slots.clearWaiting();
        closeSessions();
        outbox.clear();
        principal.setClasses(Collections.emptySet());
    }

    // ------------------------------------------------------------------
    // Operator notices
    // ------------------------------------------------------------------

    synchronized void noteForOperators(String what) {
        if (unreported.size() < 100) {
            unreported.add(what);
        }
        summaryCount++;
        summaryLatest = what;
    }

    /** Changes since the last summary line, for operators who take one every few minutes (#177). */
    private int summaryCount;
    @Nullable
    private String summaryLatest;
    private long lastSummaryMillis = System.currentTimeMillis();

    /**
     * The summary line due now, or null: at most one per {@code intervalMillis}, counting every change
     * since the last and naming the latest.
     */
    @Nullable
    synchronized String takeSummary(long nowMillis, long intervalMillis) {
        if (summaryCount == 0 || nowMillis - lastSummaryMillis < intervalMillis) {
            return null;
        }
        long minutes = Math.max(1L, Math.round((nowMillis - lastSummaryMillis) / 60_000.0D));
        String line = summaryCount + (summaryCount == 1 ? " change" : " changes") + " in the last " + minutes
            + " min; latest: " + summaryLatest;
        summaryCount = 0;
        summaryLatest = null;
        lastSummaryMillis = nowMillis;
        return line;
    }

    /**
     * What to tell operators now, or null when nothing is due: at most one line per
     * {@code intervalMillis}, naming the first call and counting the rest.
     */
    @Nullable
    synchronized String takeNotice(long nowMillis, long intervalMillis) {
        if (unreported.isEmpty() || nowMillis - lastNoticeMillis < intervalMillis) {
            return null;
        }
        String first = unreported.get(0);
        int more = unreported.size() - 1;
        unreported.clear();
        lastNoticeMillis = nowMillis;
        return first + (more > 0 ? " (and " + more + " more)" : "");
    }

    /** The envelope a message to this peer's client travels in. */
    static JsonObject envelope(String sessionKey, JsonObject message) {
        JsonObject envelope = new JsonObject();
        envelope.addProperty(CompanionProtocol.FIELD_SESSION, sessionKey);
        envelope.add(CompanionProtocol.FIELD_MESSAGE, message);
        return envelope;
    }
}
