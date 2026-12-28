package com.micatechnologies.minecraft.mcmcp.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.regions.NbtProjection;
import java.util.Collections;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import org.junit.jupiter.api.Test;

/** Reading one long NBT value in pieces, and being told when a value was cut (#268). */
class NbtPagesTest {

    @Test
    void aLongStringComesBackWholeInPages() {
        StringBuilder text = new StringBuilder();
        while (text.length() < 100_000) {
            text.append(text.length()).append(',');
        }
        NBTTagCompound tag = new NBTTagCompound();
        tag.setString("program", text.toString());
        StringBuilder read = new StringBuilder();
        int offset = 0;
        while (offset >= 0) {
            JsonObject page = NbtPages.page(tag, "program", offset, 0);
            assertEquals(text.length(), page.get("total").getAsInt());
            read.append(page.get("value").getAsString());
            offset = page.has("nextOffset") ? page.get("nextOffset").getAsInt() : -1;
        }
        assertEquals(text.toString(), read.toString());
    }

    @Test
    void aPageNeverEndsInsideASurrogatePair() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setString("s", "ab\uD83D\uDE00cd");
        JsonObject first = NbtPages.page(tag, "s", 0, 3);
        String head = first.get("value").getAsString();
        assertFalse(Character.isHighSurrogate(head.charAt(head.length() - 1)));
        assertEquals("ab\uD83D\uDE00cd", head + NbtPages.page(tag, "s", first.get("nextOffset").getAsInt(), 9)
            .get("value").getAsString());
    }

    @Test
    void listsAndArraysArePagedByElementAndAnOffsetPastTheEndIsEmpty() {
        NBTTagList list = new NBTTagList();
        for (int i = 0; i < 5; i++) {
            list.appendTag(new NBTTagString("e" + i));
        }
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("list", list);
        tag.setTag("ints", new NBTTagIntArray(new int[] {4, 5, 6}));
        assertEquals("[\"e3\",\"e4\"]", NbtPages.page(tag, "list", 3, 10).get("value").toString());
        assertEquals("[5]", NbtPages.page(tag, "ints", 1, 1).get("value").toString());
        assertEquals("e2", NbtPages.page(tag, "list[2]", 0, 0).get("value").getAsString());
        assertEquals(0, NbtPages.page(tag, "ints", 99, 1).get("returned").getAsInt());
    }

    @Test
    void aPathThatNamesNothingOrACompoundIsAnErrorThatSaysSo() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("inner", new NBTTagCompound());
        assertTrue(NbtPages.page(tag, "missing.x", 0, 0).has("error"));
        assertTrue(NbtPages.page(tag, "inner", 0, 0).has("error"));
    }

    @Test
    void aCutValueIsReportedByItsPathAndOnlyToWhoAskedForItsField() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < NbtJson.MAX_CHARS + 100; i++) {
            text.append('x');
        }
        NBTTagCompound inner = new NBTTagCompound();
        inner.setString("program", text.toString());
        NBTTagList list = new NBTTagList();
        list.appendTag(inner);
        NBTTagCompound tag = new NBTTagCompound();
        tag.setTag("cards", list);
        JsonObject cuts = NbtJson.read(tag).truncated;
        assertNotNull(cuts, "a cut value is never returned as if it were whole");
        String path = cuts.entrySet().iterator().next().getKey();
        assertEquals("cards.0.program", path);
        assertNotNull(NbtProjection.pathsUnder(cuts, Collections.singletonList("cards.program")));
        assertNotNull(NbtProjection.pathsUnder(cuts, Collections.singletonList("cards")));
        assertNull(NbtProjection.pathsUnder(cuts, Collections.singletonList("other")));
    }
}
