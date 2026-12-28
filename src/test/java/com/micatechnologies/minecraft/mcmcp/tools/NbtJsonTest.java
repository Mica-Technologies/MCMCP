package com.micatechnologies.minecraft.mcmcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLongArray;
import net.minecraft.nbt.NBTTagString;
import org.junit.jupiter.api.Test;

class NbtJsonTest {

    @Test
    void a_tile_entity_tag_reads_as_the_json_a_model_would_expect() {
        // The shape of the tag that prompted this: an Immersive Engineering junction box, which had
        // only ever been readable by sending /blockdata and grepping the log for the reply.
        NBTTagCompound tag = new NBTTagCompound();
        tag.setString("id", "immersiveengineering:junctionbox");
        tag.setInteger("x", 2067);
        tag.setByte("facing", (byte) 3);
        tag.setLong("lastTick", 9_000_000_000L);
        tag.setDouble("charge", 0.5D);
        tag.setIntArray("signal", new int[]{0, 15, 0});
        tag.setTag("wires", new NBTTagCompound());

        JsonObject json = NbtJson.toJson(tag).getAsJsonObject();

        assertEquals("immersiveengineering:junctionbox", json.get("id").getAsString());
        assertEquals(2067, json.get("x").getAsInt());
        assertEquals(3, json.get("facing").getAsInt());
        assertEquals(9_000_000_000L, json.get("lastTick").getAsLong());
        assertEquals(0.5D, json.get("charge").getAsDouble());
        assertEquals("[0,15,0]", Json.write(json.get("signal")));
        assertTrue(json.get("wires").isJsonObject());
    }

    @Test
    void an_oversized_array_says_it_was_cut_rather_than_stopping_silently() {
        // A result that simply ends is read as complete. A map-like block carries 16,384 bytes.
        NBTTagCompound tag = new NBTTagCompound();
        tag.setByteArray("colors", new byte[16384]);

        JsonObject colors = NbtJson.toJson(tag).getAsJsonObject().getAsJsonObject("colors");

        assertEquals("byte[]", colors.get("elided").getAsString());
        assertEquals(16384, colors.get("length").getAsInt());
    }

    @Test
    void an_oversized_list_keeps_its_head_and_the_cut_is_reported_beside_it() {
        NBTTagList list = new NBTTagList();
        for (int i = 0; i < NbtJson.MAX_ELEMENTS + 10; i++) {
            list.appendTag(new NBTTagString("entry" + i));
        }

        net.minecraft.nbt.NBTTagCompound tag = new net.minecraft.nbt.NBTTagCompound();
        tag.setTag("list", list);
        NbtJson.Read read = NbtJson.read(tag);

        JsonArray json = read.json.getAsJsonObject().getAsJsonArray("list");
        assertEquals(NbtJson.MAX_ELEMENTS, json.size(), "no made-up element among the real ones");
        assertEquals("entry0", json.get(0).getAsString());
        org.junit.jupiter.api.Assertions.assertTrue(read.truncated != null && read.truncated.has("list"));
    }

    @Test
    void a_float_json_cannot_carry_does_not_fail_the_whole_read() {
        // Gson refuses to write NaN, so one odd value in a modded tag would otherwise turn the call
        // into an error and hide every other key with it.
        NBTTagCompound tag = new NBTTagCompound();
        tag.setFloat("ratio", Float.NaN);

        String written = Json.write(NbtJson.toJson(tag));

        assertEquals("{\"ratio\":\"NaN\"}", written);
    }

    @Test
    void a_long_array_reads_as_a_list_of_numbers_in_full_like_an_int_array() {
        // A CSM controller's green-state list: it came back as SNBT text cut at 256 characters (#88).
        long[] greens = new long[60];
        for (int i = 0; i < greens.length; i++) {
            greens[i] = -140182632268417L - i;
        }
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("gS", new NBTTagLongArray(greens));

        JsonArray json = NbtJson.toJson(tag).getAsJsonObject().getAsJsonArray("gS");

        assertEquals(60, json.size());
        assertEquals(-140182632268417L, json.get(0).getAsLong());
        assertEquals(-140182632268476L, json.get(59).getAsLong());
    }

    @Test
    void aTagFarOverTheBudgetIsMarkedTruncatedAndStaysSmall() {
        NBTTagCompound tag = new NBTTagCompound();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            big.append('x');
        }
        for (int i = 0; i < 200; i++) {
            tag.setString("key" + i, big.toString());
        }
        JsonObject json = NbtJson.toJson(tag, 64 * 1024).getAsJsonObject();
        assertTrue(json.has(NbtJson.TRUNCATED_KEY));
        assertTrue(Json.write(json).length() < 200 * 1024, "wrote " + Json.write(json).length());
        // An ordinary tag is untouched.
        NBTTagCompound small = new NBTTagCompound();
        small.setString("id", "minecraft:chest");
        assertEquals("{\"id\":\"minecraft:chest\"}", Json.write(NbtJson.toJson(small)));
    }
}
