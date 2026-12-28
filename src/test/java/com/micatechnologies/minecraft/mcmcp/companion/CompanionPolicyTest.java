package com.micatechnologies.minecraft.mcmcp.companion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.Capability;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.Principal;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.protocol.McpSession;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Who may call what through the companion, and as whom. */
class CompanionPolicyTest {

    private final CompanionPolicy policy = new CompanionPolicy();

    private static McpTool tool(String name) {
        return McpTool.named(name).description("test").schema(JsonSchema.noArguments())
            .handler(context -> ToolResult.text("ok")).build();
    }

    private static McpSession session(String... classes) {
        McpSession session = new McpSession("s", 0L);
        session.setPrincipal(Principal.companion("d04d5aaa-c6c9-386f-97c8-ff8571aa906a", "Builder",
            new HashSet<>(Arrays.asList(classes))));
        return session;
    }

    @Test
    void bothKeysAreNeededAndANodeGrantsOnlyItsClass() {
        Set<String> granted = CompanionPolicy.grants(true, true,
            node -> node.equals("mcmcp.companion.read") || node.equals("mcmcp.companion.write"));
        assertEquals(new HashSet<>(Arrays.asList("read", "write")), granted);
        assertTrue(CompanionPolicy.grants(true, false, node -> true).isEmpty(), "an op not on the allowlist gets nothing");
        assertTrue(CompanionPolicy.grants(false, true, node -> true).isEmpty(), "a disabled companion grants nothing");
    }

    @Test
    void aToolInNoClassIsNeitherListedNorRunEvenWithEveryGrant() {
        McpSession everything = session("read", "write", "command", "load", "use", "profile", "logs", "others",
            "command.console");
        for (String name : new String[] {"server_stop", "server_save_world", "game_set_log_level", "game_storage",
            "server_broadcast", "game_heap_histogram", "a_tool_added_next_year"}) {
            assertFalse(policy.lists(everything, tool(name)), name);
            assertNotNull(policy.admit(everything, tool(name), new JsonObject()), name);
        }
        assertFalse(policy.servesResourcesAndPrompts(everything));
    }

    @Test
    void theCallsThatPutAPlayerBackOrStopSomethingAreCountedApartFromTheWork() {
        for (String name : new String[] {"server_teleport_player", "server_player_lease", "server_release_loaded",
            "server_estop", "server_job_cancel", "server_job_pause"}) {
            assertTrue(CompanionPolicy.isControlCall(name), name);
            assertNotNull(CompanionPolicy.classOf(name), name + " must still need a class");
        }
        for (String name : new String[] {"server_set_blocks", "server_get_blocks", "server_run_commands",
            "server_job_submit", "server_keep_loaded", "a_tool_added_next_year"}) {
            assertFalse(CompanionPolicy.isControlCall(name), name);
        }
        assertFalse(CompanionPolicy.isControlCall(null));
    }

    @Test
    void aReadOfOnePlaceThatLoadsNothingIsAProbeAndABoxOrALoadIsNot() {
        JsonObject none = new JsonObject();
        assertTrue(CompanionPolicy.isProbeCall("server_get_block", none));
        assertTrue(CompanionPolicy.isProbeCall("server_player_state", null));
        assertFalse(CompanionPolicy.isProbeCall("server_get_block",
            com.micatechnologies.minecraft.mcmcp.json.Json.obj("load", new com.google.gson.JsonPrimitive(true))),
            "a load is real work");
        assertFalse(CompanionPolicy.isProbeCall("server_get_blocks", none));
        assertFalse(CompanionPolicy.isProbeCall(null, none));

        JsonObject two = com.micatechnologies.minecraft.mcmcp.json.Json.parse(
            "{\"positions\":[{\"x\":1,\"y\":2,\"z\":3},{\"x\":1,\"y\":3,\"z\":3}]}").getAsJsonObject();
        assertTrue(CompanionPolicy.isProbeCall("server_get_tile_entities", two));
        assertFalse(CompanionPolicy.isProbeCall("server_get_tile_entities",
            com.micatechnologies.minecraft.mcmcp.json.Json.parse("{\"x\":0,\"z\":0,\"toX\":500,\"toZ\":500}")
                .getAsJsonObject()), "a box scan is not a probe");
        StringBuilder many = new StringBuilder("{\"positions\":[");
        for (int i = 0; i <= CompanionPolicy.MAX_PROBE_POSITIONS; i++) {
            many.append(i == 0 ? "" : ",").append("{\"x\":").append(i).append(",\"y\":0,\"z\":0}");
        }
        assertFalse(CompanionPolicy.isProbeCall("server_get_tile_entities",
            com.micatechnologies.minecraft.mcmcp.json.Json.parse(many.append("]}").toString()).getAsJsonObject()));
        for (String name : new String[] {"server_get_block", "server_get_tile_entities", "server_player_state"}) {
            assertNotNull(CompanionPolicy.classOf(name), name + " must still need a class");
        }
    }

    @Test
    void theServerLogNeedsItsOwnNodeAndNoOtherClassReachesIt() {
        McpSession logs = session("logs");
        McpSession everythingElse = session("read", "write", "command", "load", "use", "profile", "others",
            "command.console");
        assertFalse(policy.lists(everythingElse, tool("game_read_log")));
        assertNotNull(policy.admit(everythingElse, tool("game_read_log"), new JsonObject()));
        assertTrue(policy.lists(logs, tool("game_read_log")));
        assertNull(policy.admit(logs, tool("game_read_log"), new JsonObject()));
        assertTrue(CompanionPolicy.grants(true, true, node -> node.equals("mcmcp.companion.logs")).contains("logs"));
    }

    @Test
    void theProfilersNeedTheirOwnNodeAndReadAloneDoesNotReachThem() {
        McpSession reader = session("read");
        McpSession profiler = session("profile");
        for (String name : new String[] {"game_cpu_sample", "server_profile_ticking", "server_profile_sections",
            "server_census"}) {
            assertFalse(policy.lists(reader, tool(name)), name);
            assertNotNull(policy.admit(reader, tool(name), new JsonObject()), name);
            assertTrue(policy.lists(profiler, tool(name)), name);
            assertNull(policy.admit(profiler, tool(name), new JsonObject()), name);
        }
    }

    @Test
    void wholeChunkRegionWorkNeedsItsOwnNodeAndNoOtherClassReachesIt() {
        McpSession regions = session("regions");
        McpSession everythingElse = session("read", "write", "command", "load", "use", "profile", "logs", "others",
            "command.console");
        for (String name : new String[] {"server_import_regions", "server_export_regions", "server_regen_chunks",
            "game_put_file", "server_list_exports", "server_remove_export"}) {
            assertEquals(Principal.CLASS_REGIONS, CompanionPolicy.classOf(name), name);
            assertFalse(policy.lists(everythingElse, tool(name)), name);
            assertNotNull(policy.admit(everythingElse, tool(name), new JsonObject()), name);
            assertTrue(policy.lists(regions, tool(name)), name);
            assertNull(policy.admit(regions, tool(name), new JsonObject()), name);
        }
        assertTrue(CompanionPolicy.ALL_CLASSES.contains("regions"));
        assertTrue(CompanionPolicy.grants(true, true, node -> node.equals("mcmcp.companion.regions")).contains("regions"));
    }

    @Test
    void removingOnesOwnExportsOpensNoWayIntoGameStorage() {
        McpSession everything = session(CompanionPolicy.ALL_CLASSES.toArray(new String[0]));
        for (String op : new String[] {"usage", "expire", "remove"}) {
            JsonObject arguments = new JsonObject();
            arguments.addProperty("op", op);
            arguments.addProperty("kind", "exports");
            assertNotNull(policy.admit(everything, tool("game_storage"), arguments), op);
        }
        assertFalse(policy.lists(everything, tool("game_storage")));
    }

    @Test
    void aRegionPlayerWithoutAPermissionModHoldsRegionsOnlyWhenAllowlisted() {
        String regionsNode = CompanionPolicy.NODE_PREFIX + Principal.CLASS_REGIONS;
        // The server composes its predicate this way: the permission node, or being on regionPlayers.
        Set<String> listed = CompanionPolicy.grants(true, true, node -> node.equals(regionsNode));
        assertEquals(java.util.Collections.singleton(Principal.CLASS_REGIONS), listed,
            "a player on regionPlayers holds regions and nothing else");
        assertTrue(CompanionPolicy.grants(true, false, node -> node.equals(regionsNode)).isEmpty(),
            "being on regionPlayers without being allowlisted grants nothing");
        assertTrue(CompanionPolicy.grants(false, true, node -> node.equals(regionsNode)).isEmpty(),
            "a disabled companion grants no regions access either");
    }

    @Test
    void aCallerSeesAndRunsOnlyTheClassesTheyHold() {
        McpSession reader = session("read");
        assertTrue(policy.lists(reader, tool("server_get_blocks")));
        assertFalse(policy.lists(reader, tool("server_set_blocks")));
        String refusal = policy.admit(reader, tool("server_set_blocks"), new JsonObject());
        assertNotNull(refusal);
        assertTrue(refusal.contains("mcmcp.companion.write"), refusal);
        assertNull(policy.admit(reader, tool("server_get_blocks"), new JsonObject()));
    }

    @Test
    void aCommandWithNoPlayerNamedRunsAsTheCallerNotTheConsole() {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("command", "fill 0 0 0 1 1 1 stone");
        assertNull(policy.admit(session("command"), tool("server_run_command"), arguments));
        assertEquals("Builder", arguments.get("asPlayer").getAsString());

        JsonObject console = new JsonObject();
        assertNull(policy.admit(session("command", "command.console"), tool("server_run_command"), console));
        assertFalse(console.has("asPlayer"), "console authority is left to whoever holds it");
    }

    @Test
    void aRemoteCamerasChunksAreAReadForTheCallingPlayerAndLoadingThemNeedsLoad() {
        assertEquals(Principal.CLASS_READ, CompanionPolicy.classOf("server_camera_chunks"));
        JsonObject own = new JsonObject();
        own.addProperty("x", 0);
        own.addProperty("z", 0);
        assertNull(policy.admit(session("read"), tool("server_camera_chunks"), own));
        assertEquals("Builder", own.get("player").getAsString(), "with no player named it streams to the caller");

        JsonObject other = new JsonObject();
        other.addProperty("player", "MicaAlex");
        assertNotNull(policy.admit(session("read"), tool("server_camera_chunks"), other), "another's client needs others");

        JsonObject loading = new JsonObject();
        loading.addProperty("load", true);
        String refusal = policy.admit(session("read"), tool("server_camera_chunks"), loading);
        assertNotNull(refusal);
        assertTrue(refusal.contains("load"), refusal);
        assertNull(policy.admit(session("read", "load"), tool("server_camera_chunks"), loading));
    }

    @Test
    void namingAnotherPlayerNeedsTheOthersClass() {
        JsonObject other = new JsonObject();
        other.addProperty("player", "SomeoneElse");
        String refusal = policy.admit(session("read"), tool("server_player_inventory"), other);
        assertNotNull(refusal);
        assertTrue(refusal.contains("mcmcp.companion.others"), refusal);

        JsonObject self = new JsonObject();
        self.addProperty("player", "builder");
        assertNull(policy.admit(session("read"), tool("server_player_inventory"), self), "case does not matter");

        JsonObject allowed = new JsonObject();
        allowed.addProperty("asPlayer", "SomeoneElse");
        assertNull(policy.admit(session("command", "others"), tool("server_run_command"), allowed));
        assertEquals("SomeoneElse", allowed.get("asPlayer").getAsString());
    }

    @Test
    void capabilitiesFollowTheGrantsNotTheEndpointSwitches() {
        Principal writer = Principal.companion("id", "Builder", Collections.singleton("write"));
        assertTrue(writer.allows(Capability.WORLD_EDITS));
        assertFalse(writer.allows(Capability.COMMANDS));
        Principal everything = Principal.companion("id", "Builder",
            new HashSet<>(Arrays.asList("read", "write", "command", "others", "command.console")));
        assertFalse(everything.allows(Capability.PROCESS_CONTROL), "stopping the server is never granted");
        assertFalse(everything.allows(Capability.LOG_ACCESS));
    }

    @Test
    void grantsChangeInPlaceSoEverySessionSeesThemAtOnce() {
        Principal principal = Principal.companion("id", "Builder", Collections.singleton("read"));
        McpSession a = new McpSession("a", 0L);
        McpSession b = new McpSession("b", 0L);
        a.setPrincipal(principal);
        b.setPrincipal(principal);
        assertTrue(principal.setClasses(Collections.emptySet()));
        assertFalse(policy.lists(a, tool("server_get_blocks")));
        assertFalse(policy.lists(b, tool("server_get_blocks")));
        assertFalse(principal.setClasses(Collections.emptySet()), "no change is reported as none");
    }

    @Test
    void theJournalNamesACompanionCallerAndOmitsTheEndpoint() {
        assertNull(Principal.ENDPOINT.toJournal());
        JsonObject line = Principal.companion("uuid-1", "Builder", Collections.singleton("read")).toJournal();
        assertEquals("Builder", line.get("player").getAsString());
        assertEquals("companion", line.get("via").getAsString());
    }

    @Test
    void aStepOrJobPartIsAdmittedLikeACallOfItsOwn() {
        // Through server_run_test or a job a companion caller's command once ran as the console.
        Principal commander = Principal.companion("id", "Builder",
            new java.util.HashSet<>(java.util.Arrays.asList("read", "command")));
        JsonObject command = new JsonObject();
        command.addProperty("command", "say hi");
        assertNull(CompanionPolicy.admit(commander, "server_run_command", command));
        assertEquals("Builder", command.get("asPlayer").getAsString());

        JsonObject other = new JsonObject();
        other.addProperty("command", "say hi");
        other.addProperty("asPlayer", "SomeoneElse");
        org.junit.jupiter.api.Assertions.assertNotNull(CompanionPolicy.admit(commander, "server_run_command", other));

        // 'load' needs its class however it is spelled.
        JsonObject loading = new JsonObject();
        loading.addProperty("load", "true");
        org.junit.jupiter.api.Assertions.assertNotNull(CompanionPolicy.admit(commander, "server_get_blocks", loading));
        JsonObject loadingBoolean = new JsonObject();
        loadingBoolean.addProperty("load", true);
        org.junit.jupiter.api.Assertions.assertNotNull(
            CompanionPolicy.admit(commander, "server_get_blocks", loadingBoolean));
    }

    @Test
    void aCommandThatRanAsTheCallerSaysWhyAndWhatWouldMakeItTheConsole() {
        Principal commander = Principal.companion("id", "Builder", Collections.singleton("command"));
        String note = CompanionPolicy.ranAsSelfNote(commander, "builder");
        org.junit.jupiter.api.Assertions.assertTrue(note.contains("mcmcp.companion.command.console"), note);
        assertNull(CompanionPolicy.ranAsSelfNote(commander, null));
        assertNull(CompanionPolicy.ranAsSelfNote(Principal.ENDPOINT, "Builder"));
    }

    @Test
    void aCallThatOnlyWaitsIsCountedApartFromTheOnesThatWork() {
        for (String waits : new String[] {"server_keep_loaded", "server_wait_tick"}) {
            assertTrue(CompanionPolicy.isIdleCall(waits, null), waits);
        }
        com.google.gson.JsonObject slot = new com.google.gson.JsonObject();
        slot.addProperty("waitForSlot", 60);
        slot.addProperty("wait", 60);
        assertTrue(CompanionPolicy.isIdleCall("server_job_submit", slot));
        assertTrue(CompanionPolicy.isIdleCall("server_job_status", slot));
        assertFalse(CompanionPolicy.isProbeCall("server_job_status", slot), "a long wait must not take a probe's thread");
        com.google.gson.JsonObject none = new com.google.gson.JsonObject();
        assertFalse(CompanionPolicy.isIdleCall("server_job_submit", none));
        assertFalse(CompanionPolicy.isIdleCall("server_job_status", none));
        assertFalse(CompanionPolicy.isIdleCall("server_set_blocks", slot));
        assertFalse(CompanionPolicy.isIdleCall(null, slot));
    }
}
