package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

/** The tally behind server_find_dark (#267). */
class LightSurveyTest {

    @Test
    void everyCellIsCountedByItsBlockLightAndOnlyTheDarkOnesAreListed() {
        LightSurvey survey = new LightSurvey(8, 0L, 10);
        assertFalse(survey.cell(1, 64, 1, 8, 0), "8 is lit when the limit is 8");
        assertTrue(survey.cell(2, 64, 1, 7, 15));
        assertTrue(survey.cell(3, 64, 1, 0, 0));
        JsonObject json = survey.toJson();
        assertEquals(3, json.get("cellsChecked").getAsInt());
        assertEquals(2, json.get("darkCells").getAsInt());
        assertEquals(1, json.get("darkButSkyLit").getAsInt(), "dark once the sun is down");
        assertEquals("{\"blockLight\":0,\"at\":[3,64,1]}", json.get("lowest").toString());
        assertEquals(1, json.getAsJsonArray("histogram").get(7).getAsInt());
        assertEquals("[[2,64,1,7,15],[3,64,1,0,0]]", json.getAsJsonObject("dark").get("rows").toString());
        assertFalse(json.has("next"));
    }

    @Test
    void pagesFollowOnWithNoCellTwiceAndNoneLeftOut() {
        StringBuilder seen = new StringBuilder();
        long cursor = 0L;
        int pages = 0;
        while (cursor >= 0L) {
            LightSurvey survey = new LightSurvey(8, cursor, 3);
            for (int x = 0; x < 8; x++) {
                survey.cell(x, 0, 0, 0, 0);
            }
            JsonObject json = survey.toJson();
            for (com.google.gson.JsonElement row : json.getAsJsonObject("dark").getAsJsonArray("rows")) {
                seen.append(row.getAsJsonArray().get(0).getAsInt());
            }
            assertEquals(8, json.get("darkCells").getAsInt(), "the count is of the whole box on every page");
            cursor = json.has("next") ? json.get("next").getAsLong() : -1L;
            pages++;
        }
        assertEquals("01234567", seen.toString());
        assertEquals(3, pages);
    }

    @Test
    void lightIsCutWhereANeighbourWouldHaveGivenMore() {
        assertTrue(LightSurvey.cut(0, 9, 0));
        assertFalse(LightSurvey.cut(8, 9, 0), "one less a block is how light falls off");
        assertFalse(LightSurvey.cut(0, 9, 255), "an opaque cell takes none");
        assertFalse(LightSurvey.cut(0, 1, 0));
    }

    @Test
    void aBoxWithNothingToStandOnSaysSoWithoutInventingADarkestCell() {
        JsonObject json = new LightSurvey(8, 0L, 10).toJson();
        assertEquals(0, json.get("cellsChecked").getAsInt());
        assertFalse(json.has("lowest"));
        assertFalse(json.has("dark"));
    }
}
