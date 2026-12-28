package com.micatechnologies.minecraft.mcmcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import org.junit.jupiter.api.Test;

/** When a caller is told that MCMCP's files have grown large (#273). */
class StorageWatchTest {

    private static final long GB = 1L << 30;

    private static StorageWatch with(long undo, long exports, long free) {
        JsonArray usage = Json.parse("[{\"kind\":\"exports\",\"bytes\":" + exports + ",\"items\":2},{\"kind\":\"undo\","
            + "\"bytes\":" + undo + ",\"items\":9},{\"kind\":\"marks\",\"bytes\":0,\"items\":0}]").getAsJsonArray();
        StorageWatch watch = new StorageWatch();
        watch.set(StorageWatch.measure(usage, free, 100L * GB, 1_000L));
        return watch;
    }

    @Test
    void nothingIsSaidUnderBothLimitsOrBeforeTheFirstMeasurement() {
        assertNull(new StorageWatch().warning("a", 0L, 1L, 5, false));
        assertNull(with(GB, GB / 2, 50L * GB).warning("a", 0L, 2L * GB, 5, false));
    }

    @Test
    void aLargeStoreIsSaidOnceToEachCallerUntilTheReminderIsDue() {
        StorageWatch watch = with(2L * GB, GB, 50L * GB);
        JsonObject warning = watch.warning("a", 0L, 2L * GB, 5, false);
        assertNotNull(warning);
        assertEquals("undo", warning.getAsJsonArray("largest").get(0).getAsJsonObject().get("kind").getAsString());
        assertEquals(2, warning.getAsJsonArray("largest").size(), "a kind that holds nothing is not worth naming");
        assertTrue(warning.get("message").getAsString().contains("3.0 GB"));
        assertNull(watch.warning("a", StorageWatch.REMIND_MILLIS - 1L, 2L * GB, 5, false));
        assertNotNull(watch.warning("b", 1L, 2L * GB, 5, false));
        assertNotNull(watch.warning("a", StorageWatch.REMIND_MILLIS, 2L * GB, 5, false));
    }

    @Test
    void aNearlyFullDiskIsWarnedOfHoweverLittleOfItIsMcmcps() {
        JsonObject warning = with(1L, 1L, 4L * GB).warning("a", 0L, 2L * GB, 5, false);
        assertNotNull(warning);
        assertTrue(warning.get("message").getAsString().contains("4.0 GB free"));
        assertNull(with(1L, 1L, 4L * GB).warning("a", 0L, 0L, 0, false), "0 turns a limit off");
    }

    @Test
    void aCompanionIsToldOnlyOfWhatItCanRunItself() {
        String companion = with(3L * GB, 0L, 50L * GB).warning("a", 0L, GB, 5, true).get("message").getAsString();
        assertTrue(companion.contains("server_remove_export"));
        assertTrue(companion.contains("for an operator"));
    }

    @Test
    void onlyCallsThatLeaveFilesBehindAreTold() {
        assertTrue(StorageWatch.addsFiles("server_export_regions", null));
        assertTrue(StorageWatch.addsFiles("server_set_blocks", Json.parse("{\"undoPoint\":\"u1\"}").getAsJsonObject()));
        assertFalse(StorageWatch.addsFiles("server_set_blocks", new JsonObject()));
        assertFalse(StorageWatch.addsFiles("server_get_block", null));
    }
}
