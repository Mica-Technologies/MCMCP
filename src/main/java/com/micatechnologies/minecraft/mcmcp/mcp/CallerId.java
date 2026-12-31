package com.micatechnologies.minecraft.mcmcp.mcp;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import javax.annotation.Nullable;

/**
 * Which agent made a call (#94).
 *
 * <p>Through the orchestrator, every agent's calls reach the game over the one link session, so the
 * session cannot tell them apart. The orchestrator names the agent connection a call came from in
 * {@code _meta["mcmcp/caller"]}, and that is used when present. A client talking to the endpoint
 * directly has a session of its own, and that names it.
 */
public final class CallerId {

    /** The schema text of the {@code agent} argument, on the tools whose holds it separates. */
    public static final String AGENT_ARGUMENT = "Your own short name, when several agents share one connection "
        + "(sub-agents of one client): holds, locks and leases are then yours alone, not every agent's on it.";

    /** The {@code _meta} key the orchestrator puts the caller under; {@code caller.rs} writes it. */
    public static final String META_KEY = "mcmcp/caller";

    private final String id;
    private final String label;
    /** The client program's name, the same for every connection it makes. */
    private final String name;
    /** The orchestrator's stamp this came from, to pass on to the server over the companion; or null. */
    @Nullable
    private final JsonObject stamp;

    private CallerId(String id, String label, String name) {
        this(id, label, name, null);
    }

    private CallerId(String id, String label, String name, @Nullable JsonObject stamp) {
        this.id = id;
        this.label = label;
        this.name = name;
        this.stamp = stamp;
    }

    /**
     * Who sent a {@code tools/call} with these params on this session, told apart further by the
     * call's own {@code agent} argument where the tool takes one (#178). Sub-agents of one client
     * share its connection, so nothing else can separate them: two took bringPlayer screenshots at
     * once, and the input lock answered "yours" to both.
     */
    public static CallerId of(McpSession session, @Nullable JsonObject params) {
        CallerId base = connectionOf(session, params);
        JsonObject arguments = params == null ? null : Json.getObject(params, "arguments");
        String agent = arguments == null ? null : Json.getString(arguments, "agent", null);
        if (agent == null || agent.trim().isEmpty()) {
            return base;
        }
        String name = agent.trim().length() > 40 ? agent.trim().substring(0, 40) : agent.trim();
        return new CallerId(base.id + "/agent:" + name, name + " via " + base.label, base.name, base.stamp);
    }

    /**
     * The connection id the orchestrator stamped on a call, unprefixed ({@code c3},
     * {@code pipeline-p1x2}), or null. For showing whose call it is, never for deciding what it may do.
     */
    @Nullable
    public static String stampedId(@Nullable JsonObject params) {
        JsonObject meta = params == null ? null : Json.getObject(params, "_meta");
        JsonObject stamped = meta == null ? null : Json.getObject(meta, META_KEY);
        return stamped == null ? null : Json.getString(stamped, "id", null);
    }

    private static CallerId connectionOf(McpSession session, @Nullable JsonObject params) {
        JsonObject meta = params == null ? null : Json.getObject(params, "_meta");
        JsonObject stamped = meta == null ? null : Json.getObject(meta, META_KEY);
        if (session.isOrchestratorLink() && stamped != null && Json.getString(stamped, "id", null) != null) {
            String connection = Json.getString(stamped, "id", "");
            String name = Json.getString(stamped, "name", null);
            String known = name == null || name.isEmpty() ? "agent" : name;
            return new CallerId("orchestrator:" + connection, known + " (" + connection + ")", known, stamped);
        }
        if (!session.isOrchestratorLink() && session.getPrincipal().isCompanion() && stamped != null
            && Json.getString(stamped, "id", null) != null) {
            // Through the companion, every agent the orchestrator routes to one player arrives on one
            // session; the client forwards the orchestrator's stamp unchanged. It names which agent, so
            // one agent's 'release all' is its own (#142). It cannot widen anything: access is the
            // player's, and the player's cap still counts all their agents together.
            String connection = Json.getString(stamped, "id", "");
            String name = Json.getString(stamped, "name", null);
            String known = name == null || name.isEmpty() ? "agent" : name;
            return new CallerId("agent:" + connection, known + " (" + connection + ")", known);
        }
        if (session.isOrchestratorLink()) {
            // An orchestrator too old to stamp callers: all its agents are one caller, as before.
            return new CallerId("orchestrator", "an agent through the orchestrator", "orchestrator");
        }
        String shortId = session.getId().length() > 8 ? session.getId().substring(0, 8) : session.getId();
        return new CallerId("session:" + session.getId(), session.describeClient() + " (session " + shortId + ")",
            session.describeClient());
    }

    /**
     * The {@code _meta} stamp to put on a call this client makes to the server for this agent, such as
     * {@code bringPlayer}'s teleport, so the server sees the same agent the call came from (#144). Null
     * when the call did not come through the orchestrator.
     */
    @Nullable
    public JsonObject stamp() {
        if (stamp == null) {
            return null;
        }
        JsonObject meta = new JsonObject();
        meta.add(META_KEY, Json.parse(Json.write(stamp)));
        return meta;
    }

    /** Stable for the life of the agent's connection; compare these, never labels. */
    public String id() {
        return id;
    }

    /**
     * The client program's name, without its connection: what stays the same when a script connects
     * again for its next run (#256). Many agents can share one, so it separates nothing.
     */
    public String name() {
        return name;
    }

    /** For people and models to read: the client's name and its connection. */
    public String label() {
        return label;
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("id", id);
        json.addProperty("label", label);
        return json;
    }
}
