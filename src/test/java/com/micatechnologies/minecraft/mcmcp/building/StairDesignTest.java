package com.micatechnologies.minecraft.mcmcp.building;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The stair planner against the reference planner's own output: each fixture is design.py's input and
 * the exact cells, flights and refusals it produced (tests/mcmcp_fixtures/gen_fixtures.py, stairs()).
 */
class StairDesignTest {

    static JsonObject fixture(String name) throws IOException {
        String path = "/fixtures/uia/stairs_" + name + ".json";
        try (InputStream in = StairDesignTest.class.getResourceAsStream(path)) {
            assertNotNull(in, path);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                bytes.write(buf, 0, n);
            }
            return Json.parse(new String(bytes.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    static StairDesign.Plan planOf(JsonObject fixture) throws StairDesign.DesignException {
        return StairDesign.plan(StairDesign.Input.fromJson(fixture.getAsJsonObject("input")));
    }

    /** Plans the fixture's input and checks every cell, the flights, the axis and the run. */
    static StairDesign.Plan assertMatches(String name) throws Exception {
        JsonObject fx = fixture(name);
        JsonObject exp = fx.getAsJsonObject("expected");
        StairDesign.Plan plan = planOf(fx);

        Map<Pos, String> want = new TreeMap<>();
        for (JsonElement e : exp.getAsJsonArray("cells")) {
            JsonArray c = e.getAsJsonArray();
            want.put(new Pos(c.get(0).getAsInt(), c.get(1).getAsInt(), c.get(2).getAsInt()), c.get(3).getAsString());
        }
        List<String> diffs = new ArrayList<>();
        for (Map.Entry<Pos, String> e : want.entrySet()) {
            String got = plan.cells.get(e.getKey());
            if (!e.getValue().equals(got)) {
                diffs.add(e.getKey() + " want " + e.getValue() + " got " + got);
            }
        }
        for (Map.Entry<Pos, String> e : plan.cells.entrySet()) {
            if (!want.containsKey(e.getKey())) {
                diffs.add(e.getKey() + " want nothing got " + e.getValue());
            }
        }
        assertTrue(diffs.isEmpty(), diffs.size() + " cells differ, first: " + diffs.subList(0, Math.min(20, diffs.size())));
        assertEquals(exp.get("count").getAsInt(), plan.cells.size());
        assertEquals(exp.get("axis").getAsString(), plan.axis);
        assertEquals(exp.get("run").getAsInt(), plan.run);
        assertEquals(Json.write(exp.getAsJsonArray("flights")), plan.flights.toString().replace(" ", ""));
        return plan;
    }

    static void assertRefused(String name) throws Exception {
        JsonObject fx = fixture(name);
        String want = fx.getAsJsonObject("expected").get("refused").getAsString();
        StairDesign.DesignException e = assertThrows(StairDesign.DesignException.class, () -> planOf(fx));
        assertEquals(want, e.getMessage());
    }

    @Test
    void aFourFloorCoreWithEvenStoreysTakesTwoFourTreadFlightsPerStorey() throws Exception {
        assertMatches("small_4_floors");
    }

    @Test
    void aTwentyTwoLevelTowerCoreMatchesTheReferencePlanCellForCell() throws Exception {
        StairDesign.Plan plan = assertMatches("alto1873_N");
        assertEquals(42, plan.flights.size());
        assertEquals(252, plan.top);
    }

    @Test
    void anUnevenFirstStoreyTakesAnExtraFlightToLandAtItsDoorAndSplitsShorterFirst() throws Exception {
        StairDesign.Plan plan = assertMatches("marquee_W");
        assertEquals(2, plan.flights.get(0).n);
        assertEquals(3, plan.flights.get(3).n);
    }

    @Test
    void aSingleTallStoreyUnderAnExistingRoofPutsTheLongestFlightLast() throws Exception {
        StairDesign.Plan plan = assertMatches("marquee_P");
        assertEquals(4, plan.flights.get(plan.flights.size() - 1).n);
        assertEquals(102, plan.top);
    }

    @Test
    void aCoreTooNarrowForTwoFlightsAndADividerIsRefusedWithTheCellsMissing() throws Exception {
        assertRefused("refuse_too_narrow");
    }

    @Test
    void aDoorOpeningOntoTheRunRatherThanALandingIsRefused() throws Exception {
        assertRefused("refuse_door_on_run");
    }

    @Test
    void thePaletteReplacesEveryBlockItNames() throws Exception {
        JsonObject input = fixture("small_4_floors").getAsJsonObject("input");
        StairDesign.Input in = StairDesign.Input.fromJson(input);
        in.palette = new StairDesign.Palette("a:floor", "a:wall", "a:steps", "a:rail", "a:sconce");
        StairDesign.Plan swapped = StairDesign.plan(in);
        StairDesign.Plan plain = StairDesign.plan(StairDesign.Input.fromJson(input));
        assertEquals(plain.cells.size(), swapped.cells.size());
        for (Map.Entry<Pos, String> e : plain.cells.entrySet()) {
            String b = e.getValue()
                .replace("minecraft:concrete:8", "a:floor")
                .replace("minecraft:concrete:7", "a:wall")
                .replace("minecraft:stone_brick_stairs", "a:steps")
                .replace("minecraft:glass_pane", "a:rail")
                .replace("csm:sconcehalfshellnickel", "a:sconce");
            assertEquals(b, swapped.cells.get(e.getKey()), e.getKey().toString());
        }
    }

    @Test
    void aWidthUnderTheMinimumIsRefused() throws Exception {
        StairDesign.Input in = StairDesign.Input.fromJson(fixture("small_4_floors").getAsJsonObject("input"));
        in.width = 2;
        StairDesign.DesignException e = assertThrows(StairDesign.DesignException.class, () -> StairDesign.plan(in));
        assertEquals("width 2 < rules.MIN_WIDTH 3", e.getMessage());
    }

    @Test
    void floorsBelowVanillasBottomAreRefusedInVanillaAndPlannedInATallerWorld() throws Exception {
        StairDesign.Input in = StairDesign.Input.fromJson(fixture("small_4_floors").getAsJsonObject("input"));
        // The same core, 200 blocks lower: below y 0.
        java.util.List<Integer> floors = new java.util.ArrayList<>();
        for (int floor : in.floors) {
            floors.add(floor - 200);
        }
        java.util.Map<Integer, java.util.List<int[]>> doors = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<Integer, java.util.List<int[]>> door : in.doors.entrySet()) {
            doors.put(door.getKey() - 200, door.getValue());
        }
        java.util.Map<Integer, Integer> inset = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<Integer, Integer> cut : in.inset.entrySet()) {
            inset.put(cut.getKey() - 200, cut.getValue());
        }
        in.floors = floors;
        in.doors = doors;
        in.inset = inset;
        if (in.top != null) {
            in.top -= 200;
        }
        StairDesign.DesignException e = assertThrows(StairDesign.DesignException.class, () -> StairDesign.plan(in));
        assertTrue(e.getMessage().contains("floors are between y1 and y255"), e.getMessage());

        // A Cubic Chunks world's whole default range, every y of it writable (#253).
        in.height = new com.micatechnologies.minecraft.mcmcp.regions.YRange(-(1 << 30), (1 << 30) - 1);
        StairDesign.Plan plan = StairDesign.plan(in);
        StairDesign.Plan vanilla = StairDesign.plan(
            StairDesign.Input.fromJson(fixture("small_4_floors").getAsJsonObject("input")));
        assertEquals(vanilla.flights.size(), plan.flights.size());
        assertEquals(vanilla.top - 200, plan.top);
    }

    @Test
    void aFloorWithNoDoorIsRefused() throws Exception {
        StairDesign.Input in = StairDesign.Input.fromJson(fixture("small_4_floors").getAsJsonObject("input"));
        in.doors.remove(80);
        StairDesign.DesignException e = assertThrows(StairDesign.DesignException.class, () -> StairDesign.plan(in));
        assertEquals("no door given for floor y80 (rules.DOOR_EVERY_FLOOR)", e.getMessage());
    }

    @Test
    void aCsmRailStandsOnTheRoofDeckWithItsBarOverTheStairWellAndNoCurbUnderIt() throws Exception {
        // The UIA builder's review fixture names each rail cell and the edge that faces the well. The
        // fixture has them on a parapet, one cell up; since #218 an edge railing stands on the deck.
        JsonObject fixture = fixture("alto1873_N_csmrail");
        StairDesign.Input input = StairDesign.Input.fromJson(fixture.getAsJsonObject("input"));
        StairDesign.Plan plan = StairDesign.plan(input);
        String rail = input.palette.rail;
        int roof = input.floors.get(input.floors.size() - 1);

        List<String> got = new ArrayList<>();
        for (Map.Entry<Pos, String> cell : plan.cells.entrySet()) {
            if (cell.getValue().startsWith(rail + ":")) {
                Pos p = cell.getKey();
                assertEquals(roof, p.y, "a rail stands at walking level");
                assertEquals(input.palette.floor, plan.cells.get(new Pos(p.x, p.y - 1, p.z)), "on the deck");
                got.add(p.x + " " + (p.y + 1) + " " + p.z + " " + cell.getValue());
            }
            assertTrue(!cell.getValue().equals(rail), "no rail is left without its edge");
        }
        List<String> expected = new ArrayList<>();
        for (JsonElement item : fixture.getAsJsonObject("expected").getAsJsonArray("railCells")) {
            JsonArray c = item.getAsJsonArray();
            expected.add(c.get(0).getAsInt() + " " + c.get(1).getAsInt() + " " + c.get(2).getAsInt() + " "
                + c.get(3).getAsString());
        }
        java.util.Collections.sort(got);
        java.util.Collections.sort(expected);
        assertEquals(expected, got);
        assertEquals(java.util.Collections.emptyList(), StairAudit.selfAudit(input, plan).failures);
    }

    /** The core of #218: built, called clean by this tool, and failed by the audit of record. */
    private static JsonObject furnitureGallery(String rail) {
        return Json.parse("{\"box\":[2976,-5452,2984,-5441],\"floors\":[67,73,80],\"width\":3,\"start\":\"hi\","
            + "\"doors\":{\"67\":[[2980,-5441]],\"73\":[[2984,-5443]],\"80\":[[2984,-5443]]},"
            + "\"palette\":{\"rail\":\"" + rail + "\"}}").getAsJsonObject();
    }

    @Test
    void aRoofLandingGuardedByACsmRailingPassesTheNoGapsAudit() throws Exception {
        // With or without a metadata spelled out in the palette, which once lost the rail its edges.
        for (String rail : new String[] {"csm:railing_pipe_galvanized", "csm:railing_pipe_galvanized:1"}) {
            StairDesign.Input input = StairDesign.Input.fromJson(furnitureGallery(rail));
            StairDesign.Plan plan = StairDesign.plan(input);
            assertEquals(java.util.Collections.emptyList(), StairAudit.selfAudit(input, plan).failures, rail);
            for (int x = 2981; x <= 2983; x++) {
                // On the landing's last row, bar to the south, over the well; nothing on a curb above.
                assertEquals("csm:railing_pipe_galvanized:4", plan.cells.get(new Pos(x, 80, -5449)), rail);
                assertEquals("minecraft:air", plan.cells.get(new Pos(x, 81, -5449)), rail);
            }
        }
    }

    @Test
    void aCsmRailingLeftOnACurbIsWhatTheAuditFails() throws Exception {
        // The guard as it was built before #218, put back by hand: the self-audit now says what the
        // audit of record said, where it used to say nothing.
        StairDesign.Input input = StairDesign.Input.fromJson(furnitureGallery("csm:railing_pipe_galvanized"));
        StairDesign.Plan plan = StairDesign.plan(input);
        Map<Pos, String> grid = StairAudit.selfAuditGrid(input, plan);
        for (int x = 2981; x <= 2983; x++) {
            grid.put(new Pos(x, 80, -5449), "minecraft:concrete:8");
            grid.put(new Pos(x, 81, -5449), "csm:railing_pipe_galvanized:1");
        }
        StairAudit.Core core = new StairAudit.Core("plan", 2976, -5452, 2984, -5441, 67, 82, grid);
        List<String> gaps = new ArrayList<>();
        for (StairAudit.Failure failure : StairAudit.audit(core, 3, input.floors, false).failures) {
            assertEquals("GAP", failure.rule);
            gaps.add(failure.detail.substring(0, failure.detail.indexOf(" (no floor")));
        }
        assertEquals(java.util.Arrays.asList("open drop/gap beside at (2980, 81, -5449)",
            "open drop/gap beside at (2981, 81, -5448)", "open drop/gap beside at (2982, 81, -5448)",
            "open drop/gap beside at (2983, 81, -5448)"), gaps);
    }

    @Test
    void aPaneRailKeepsItsCurb() throws Exception {
        StairDesign.Input input = StairDesign.Input.fromJson(furnitureGallery("minecraft:glass_pane"));
        StairDesign.Plan plan = StairDesign.plan(input);
        assertEquals("minecraft:concrete:8", plan.cells.get(new Pos(2982, 80, -5449)));
        assertEquals("minecraft:glass_pane", plan.cells.get(new Pos(2982, 81, -5449)));
        assertEquals(java.util.Collections.emptyList(), StairAudit.selfAudit(input, plan).failures);
    }
}
