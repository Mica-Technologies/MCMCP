package com.micatechnologies.minecraft.mcmcp.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.regions.CommandOps;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** A job's cuts never fall between the two halves of a door (#271). */
class PairOrderTest {

    /** 10 cells a write; 5 placements a list; 4 cells an op replay. */
    private static final JobParts.Limits LIMITS = new JobParts.Limits(10, 4, 5, 50, 64, 1000);

    /** "door:0" is a door's lower half and "door:8" its upper; nothing else is two cells. */
    private static final JobParts.Halves HALVES = new JobParts.Halves() {
        @Override
        public int[] ofBlock(JsonElement block) {
            if (block.isJsonObject()) {
                JsonObject item = block.getAsJsonObject();
                return of(Json.getString(item, "block", ""), Json.getInt(item, "metadata", 0) + "");
            }
            String[] parts = block.getAsString().split(":");
            return of(parts[0] + ":" + parts[1], parts.length > 2 ? parts[2] : "0");
        }

        @Override
        public int[] ofOp(CommandOps.Op op) {
            return of(op.block, op.data == null ? "0" : op.data);
        }

        private int[] of(String id, String meta) {
            return !"a:door".equals(id) ? null : "8".equals(meta) ? new int[] {0, -1, 0} : new int[] {0, 1, 0};
        }
    };

    private static JsonObject write(int[][] cells) {
        JsonObject write = Json.parse("{\"palette\":[\"a:stone\",\"a:door:0\",\"a:door:8\"]}").getAsJsonObject();
        JsonArray flat = new JsonArray();
        for (int[] cell : cells) {
            for (int value : cell) {
                flat.add(value);
            }
        }
        write.add("cells", flat);
        return write;
    }

    private static List<List<String>> parts(List<JobParts.Part> parts) {
        List<List<String>> out = new ArrayList<>();
        for (JobParts.Part part : parts) {
            JsonArray cells = part.args.getAsJsonArray("cells");
            List<String> each = new ArrayList<>();
            for (int i = 0; i < cells.size(); i += 4) {
                each.add(cells.get(i) + "," + cells.get(i + 1) + "," + cells.get(i + 2) + "=" + cells.get(i + 3));
            }
            out.add(each);
        }
        return out;
    }

    @Test
    void aDoorWhoseHalvesAreFarApartInTheListIsWrittenByOnePart() {
        int[][] cells = new int[24][];
        for (int i = 0; i < 24; i++) {
            cells[i] = new int[] {i, 64, 0, 0};
        }
        cells[9] = new int[] {100, 64, 0, 1};
        cells[20] = new int[] {100, 65, 0, 2};
        List<List<String>> parts = parts(JobParts.split("set_blocks", write(cells), LIMITS, HALVES));
        Set<String> all = new HashSet<>();
        for (List<String> part : parts) {
            assertTrue(part.size() <= 10, "no part is over the write's cap");
            assertEquals(part.contains("100,64,0=1"), part.contains("100,65,0=2"));
            all.addAll(part);
        }
        assertEquals(24, all.size(), "every cell once");
        assertEquals("0,64,0=0", parts.get(0).get(0), "the order is otherwise kept");
    }

    @Test
    void theUpperHalfFirstIsKeptWithItsLowerToo() {
        int[][] cells = new int[11][];
        for (int i = 0; i < 11; i++) {
            cells[i] = new int[] {i, 64, 0, 0};
        }
        cells[9] = new int[] {100, 65, 0, 2};
        cells[10] = new int[] {100, 64, 0, 1};
        List<List<String>> parts = parts(JobParts.split("set_blocks", write(cells), LIMITS, HALVES));
        assertEquals(2, parts.size());
        assertEquals(9, parts.get(0).size());
        assertEquals("100,65,0=2", parts.get(1).get(0));
        assertEquals("100,64,0=1", parts.get(1).get(1));
    }

    @Test
    void aPositionWrittenTwiceStaysInOrderSoTheLastWriteStillWins() {
        int[][] cells = new int[12][];
        for (int i = 0; i < 12; i++) {
            cells[i] = new int[] {i, 64, 0, 0};
        }
        cells[0] = new int[] {100, 64, 0, 1};
        cells[10] = new int[] {100, 65, 0, 0};
        cells[11] = new int[] {100, 65, 0, 2};
        List<List<String>> parts = parts(JobParts.split("set_blocks", write(cells), LIMITS, HALVES));
        List<String> last = parts.get(parts.size() - 1);
        assertEquals("100,65,0=2", last.get(last.size() - 1));
        assertEquals("100,65,0=0", last.get(last.size() - 2));
    }

    @Test
    void cellsTheCallerAskedForAsGivenAreCutPlainly() {
        int[][] cells = new int[12][];
        for (int i = 0; i < 12; i++) {
            cells[i] = new int[] {i, 64, 0, 0};
        }
        cells[9] = new int[] {100, 64, 0, 1};
        cells[10] = new int[] {100, 65, 0, 2};
        JsonObject write = write(cells);
        write.addProperty("pairTwoPart", false);
        assertEquals(10, parts(JobParts.split("set_blocks", write, LIMITS, HALVES)).get(0).size());
    }

    @Test
    void aListOfPlacementsKeepsItsDoorsWhole() {
        JsonArray blocks = new JsonArray();
        for (int i = 0; i < 4; i++) {
            blocks.add(Json.parse("{\"x\":" + i + ",\"y\":64,\"z\":0,\"block\":\"a:stone\"}"));
        }
        blocks.add(Json.parse("{\"x\":50,\"y\":64,\"z\":0,\"block\":\"a:door\",\"metadata\":0}"));
        blocks.add(Json.parse("{\"x\":50,\"y\":65,\"z\":0,\"block\":\"a:door\",\"metadata\":8}"));
        JsonObject write = new JsonObject();
        write.add("blocks", blocks);
        List<JobParts.Part> parts = JobParts.split("set_blocks", write, LIMITS, HALVES);
        assertEquals(2, parts.size());
        assertEquals(4, parts.get(0).args.getAsJsonArray("blocks").size());
        assertEquals(2, parts.get(1).args.getAsJsonArray("blocks").size());
    }

    @Test
    void anOpReplayIsCutBeforeADoorNotThroughItAndLosesNoLine() {
        JsonObject ops = Json.parse("{\"ops\":[\"setblock 0 64 0 a:stone\",\"setblock 1 64 0 a:stone\","
            + "\"setblock 2 64 0 a:stone\",\"setblock 9 64 0 a:door 0\",\"setblock 9 65 0 a:door 8\","
            + "\"setblock 3 64 0 a:stone\"]}").getAsJsonObject();
        List<JobParts.Part> parts = JobParts.split("apply_ops", ops, LIMITS, HALVES);
        assertEquals(2, parts.size());
        assertEquals(3, parts.get(0).args.getAsJsonArray("ops").size());
        assertEquals(3, parts.get(1).opOffset);
        assertEquals(3, parts.get(1).args.getAsJsonArray("ops").size());
        assertEquals(4, JobParts.split("apply_ops", ops, LIMITS).get(0).args.getAsJsonArray("ops").size(),
            "with nobody to say what a door is, the cut falls where the cap does");
    }
}
