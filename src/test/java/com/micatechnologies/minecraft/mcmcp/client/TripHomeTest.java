package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

class TripHomeTest {

    /** The #235 call: the player stood here, then views at -1957/2209 and -1221/2703. */
    private static TripHome home() {
        return new TripHome(-2010.1D, 78.0D, 2395.9D, 90.0F, 10.0F, true);
    }

    @Test
    void aReturnedTripReportsTheHomeItStartedFromNotAnyCamera() {
        TripHome trip = home();
        trip.moved();
        trip.moved();
        trip.returned();
        JsonObject json = new JsonObject();
        trip.report(json);
        assertEquals(-2010.1D, json.getAsJsonObject("startedAt").get("x").getAsDouble(), 0.0D);
        assertEquals(2395.9D, json.getAsJsonObject("startedAt").get("z").getAsDouble(), 0.0D);
        assertEquals(-2010.1D, json.getAsJsonObject("playerReturnedTo").get("x").getAsDouble(), 0.0D);
        assertTrue(json.get("returnedHome").getAsBoolean());
    }

    @Test
    void hopsCountTheMoveToTheFirstCameraToo() {
        TripHome trip = home();
        trip.moved();
        trip.moved();
        trip.returned();
        JsonObject json = new JsonObject();
        trip.report(json);
        assertEquals(2, json.get("hops").getAsInt());
    }

    @Test
    void aTripAPersonTookOverSaysSoAndIsNotHome() {
        TripHome trip = home();
        trip.moved();
        trip.personTookOver("A person took over Dev during the trip.");
        JsonObject json = new JsonObject();
        trip.report(json);
        assertFalse(json.get("returnedHome").getAsBoolean());
        assertFalse(json.has("playerReturnedTo"));
        assertEquals("A person took over Dev during the trip.", json.get("playerNotReturned").getAsString());
        assertTrue(json.has("startedAt"));
    }

    @Test
    void aStrandedTripIsNotReportedAsHome() {
        TripHome trip = home();
        trip.moved();
        trip.stranded("The player was NOT returned.");
        JsonObject json = new JsonObject();
        trip.report(json);
        assertFalse(json.get("returnedHome").getAsBoolean());
        assertEquals("The player was NOT returned.", json.get("playerNotReturned").getAsString());
    }

    @Test
    void aTripNotYetEndedNeverSaysItIsHome() {
        TripHome trip = home();
        trip.moved();
        JsonObject json = new JsonObject();
        trip.report(json);
        assertFalse(json.get("returnedHome").getAsBoolean());
        assertTrue(json.has("playerNotReturned"));
    }

    @Test
    void theHomeIsFixedWhenTheTripIsMadeAndMovesDoNotChangeIt() {
        TripHome trip = home();
        for (int i = 0; i < 5; i++) {
            trip.moved();
        }
        assertEquals(-2010.1D, trip.x, 0.0D);
        assertEquals(78.0D, trip.y, 0.0D);
        assertEquals(2395.9D, trip.z, 0.0D);
        assertEquals(5, trip.moves());
    }

    @Test
    void sectionsRebuiltAtHomeAreReportedOnlyWhenThereWereSome() {
        TripHome trip = home();
        trip.returned();
        trip.sectionsRemeshed(0);
        JsonObject quiet = new JsonObject();
        trip.report(quiet);
        assertFalse(quiet.has("sectionsRemeshedAtHome"));
        trip.sectionsRemeshed(42);
        JsonObject healed = new JsonObject();
        trip.report(healed);
        assertEquals(42, healed.get("sectionsRemeshedAtHome").getAsInt());
    }
}
