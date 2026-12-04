package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonPrimitive;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TargetNbtTest {

    // ------------------------------------------------------------------
    // A small binary NBT writer, so the tests need no Minecraft class
    // ------------------------------------------------------------------

    /** A typed value to write: the NBT type id and the value. */
    private static final class Tag {
        final int type;
        final Object value;

        Tag(int type, Object value) {
            this.type = type;
            this.value = value;
        }
    }

    private static Tag b(int value) {
        return new Tag(1, (byte) value);
    }

    private static Tag i(int value) {
        return new Tag(3, value);
    }

    private static Tag s(String value) {
        return new Tag(8, value);
    }

    private static Tag bytes(int... values) {
        byte[] array = new byte[values.length];
        for (int k = 0; k < values.length; k++) {
            array[k] = (byte) values[k];
        }
        return new Tag(7, array);
    }

    private static Tag list(Tag... elements) {
        return new Tag(9, Arrays.asList(elements));
    }

    private static Tag compound(Object... keysAndTags) {
        Map<String, Tag> map = new LinkedHashMap<>();
        for (int k = 0; k < keysAndTags.length; k += 2) {
            map.put((String) keysAndTags[k], (Tag) keysAndTags[k + 1]);
        }
        return new Tag(10, map);
    }

    private static byte[] nbt(Object... keysAndTags) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(10);
        out.writeUTF("");
        writePayload(out, compound(keysAndTags));
        out.flush();
        return bytes.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static void writePayload(DataOutputStream out, Tag tag) throws IOException {
        switch (tag.type) {
            case 1:
                out.writeByte((Byte) tag.value);
                break;
            case 3:
                out.writeInt((Integer) tag.value);
                break;
            case 7: {
                byte[] array = (byte[]) tag.value;
                out.writeInt(array.length);
                out.write(array);
                break;
            }
            case 8:
                out.writeUTF((String) tag.value);
                break;
            case 9: {
                List<Tag> elements = (List<Tag>) tag.value;
                out.writeByte(elements.isEmpty() ? 0 : elements.get(0).type);
                out.writeInt(elements.size());
                for (Tag element : elements) {
                    writePayload(out, element);
                }
                break;
            }
            case 10: {
                for (Map.Entry<String, Tag> entry : ((Map<String, Tag>) tag.value).entrySet()) {
                    out.writeByte(entry.getValue().type);
                    out.writeUTF(entry.getKey());
                    writePayload(out, entry.getValue());
                }
                out.writeByte(0);
                break;
            }
            default:
                throw new IllegalArgumentException("type " + tag.type);
        }
    }

    private static List<String> differences(byte[] stored, byte[] live) throws IOException {
        return TargetNbt.differences(TargetNbt.read(stored), TargetNbt.read(live), 10);
    }

    // ------------------------------------------------------------------
    // Comparing
    // ------------------------------------------------------------------

    @Test
    void theSameDataMatches() throws IOException {
        byte[] tag = nbt("X", bytes(1, 2, 3), "lvl", i(4));
        assertTrue(differences(tag, nbt("lvl", i(4), "X", bytes(1, 2, 3))).isEmpty(),
            "key order does not matter, and arrays compare by content");
    }

    @Test
    void reLetteredChiselsAndBitsVoxelsAreADifferenceNamedByTheirKey() throws IOException {
        byte[] stored = nbt("X", bytes(1, 2, 3), "b", i(7));
        byte[] live = nbt("X", bytes(1, 2, 4), "b", i(7));
        assertEquals(Collections.singletonList("X"), differences(stored, live));
    }

    @Test
    void keysTheTileEntityHasAndTheTargetDoesNotAreNotCompared() throws IOException {
        // An op's {nbt} names only the fields it sets; the block's other fields are its own business.
        byte[] stored = nbt("Text1", s("\"A\""));
        byte[] live = nbt("Text1", s("\"A\""), "Text2", s("\"\""), "CommandStats", compound());
        assertTrue(differences(stored, live).isEmpty());
    }

    @Test
    void aKeyTheTileEntityLacksIsADifference() throws IOException {
        assertEquals(Collections.singletonList("note"), differences(nbt("note", b(3)), nbt("other", b(1))));
    }

    @Test
    void positionAndIdAtTheRootAreNeverCompared() throws IOException {
        byte[] stored = nbt("x", i(1), "y", i(2), "z", i(3), "id", s("minecraft:sign"), "a", i(1));
        byte[] live = nbt("x", i(100), "y", i(64), "z", i(-5), "id", s("minecraft:other"), "a", i(1));
        assertTrue(differences(stored, live).isEmpty());
    }

    @Test
    void anIdInsideTheDataIsDataAndIsCompared() throws IOException {
        byte[] stored = nbt("Item", compound("id", s("minecraft:stone"), "Count", b(1)));
        byte[] live = nbt("Item", compound("id", s("minecraft:dirt"), "Count", b(1)));
        assertEquals(Collections.singletonList("Item.id"), differences(stored, live));
    }

    @Test
    void compoundsAreComparedKeyByKeyAsAMergeWouldWriteThem() throws IOException {
        byte[] stored = nbt("display", compound("Name", s("shop")));
        byte[] live = nbt("display", compound("Name", s("shop"), "Lore", s("extra")));
        assertTrue(differences(stored, live).isEmpty(), "a merge into a compound keeps the live compound's other keys");
    }

    @Test
    void aListIsComparedWhole() throws IOException {
        // A merge replaces a list outright, so a shorter list is a difference.
        byte[] stored = nbt("Items", list(i(1)));
        byte[] live = nbt("Items", list(i(1), i(2)));
        assertEquals(Collections.singletonList("Items"), differences(stored, live));
    }

    @Test
    void aByteIsNotAnIntOfTheSameValue() throws IOException {
        assertEquals(Collections.singletonList("n"), differences(nbt("n", b(3)), nbt("n", i(3))));
    }

    @Test
    void aCellWithNoTileEntityIsADifferenceSaidSo() throws IOException {
        assertEquals(Collections.singletonList(TargetNbt.NO_TILE_ENTITY),
            TargetNbt.differences(TargetNbt.read(nbt("a", i(1))), null, 4));
        assertFalse(TargetNbt.matches(TargetNbt.read(nbt("a", i(1))), null));
    }

    @Test
    void aSampleNamesAtMostTheKeysAskedForInKeyOrder() throws IOException {
        byte[] stored = nbt("d", i(1), "a", i(1), "c", i(1), "b", i(1));
        byte[] live = nbt("a", i(2), "b", i(2), "c", i(2), "d", i(2));
        assertEquals(Arrays.asList("a", "b"), TargetNbt.differences(TargetNbt.read(stored), TargetNbt.read(live), 2));
    }

    @Test
    void dataThatIsNotACompoundIsRefused() {
        assertThrows(IOException.class, () -> TargetNbt.read(new byte[] {8, 0, 0, 0, 1, 'a'}));
        assertThrows(IOException.class, () -> TargetNbt.read(new byte[] {10, 0}));
    }

    // ------------------------------------------------------------------
    // Which cells
    // ------------------------------------------------------------------

    @Test
    void anAbsentOrFalseOptionIsOff() {
        assertNull(TargetNbt.parseSelector(null, "compareNbt", true));
        assertNull(TargetNbt.parseSelector(new JsonPrimitive(false), "compareNbt", true));
    }

    @Test
    void trueMeansEveryCellWhereAllIsAllowed() {
        TargetNbt.Selector all = TargetNbt.parseSelector(new JsonPrimitive(true), "compareNbt", true);
        assertTrue(all.accepts("minecraft:standing_sign[rotation=0]"));
        assertNull(all.patterns());
        assertThrows(IllegalArgumentException.class,
            () -> TargetNbt.parseSelector(new JsonPrimitive(true), "nbt", false),
            "a capture keeps data by pattern only, so a target stays small");
    }

    @Test
    void patternsMatchTheBlockIdOfAState() {
        JsonArray patterns = new JsonArray();
        patterns.add("chiselsandbits:*");
        TargetNbt.Selector chisel = TargetNbt.parseSelector(patterns, "compareNbt", true);
        assertTrue(chisel.accepts("chiselsandbits:chiseled_rock"));
        assertTrue(chisel.accepts("ChiselsAndBits:chiseled_wood[facing=north]"), "case does not matter");
        assertFalse(chisel.accepts("minecraft:stone"));
        assertFalse(chisel.accepts(null));
    }

    @Test
    void aBarePatternIsAListOfOne() {
        TargetNbt.Selector one = TargetNbt.parseSelector(new JsonPrimitive("minecraft:*sign"), "compareNbt", true);
        assertTrue(one.accepts("minecraft:wall_sign[facing=north]"));
        assertEquals(Collections.singletonList("minecraft:*sign"), one.patterns());
    }

    @Test
    void anEmptyOrOverlongListIsRefusedWithItsBound() {
        assertThrows(IllegalArgumentException.class,
            () -> TargetNbt.parseSelector(new JsonArray(), "compareNbt", true));
        JsonArray many = new JsonArray();
        for (int k = 0; k <= TargetNbt.MAX_PATTERNS; k++) {
            many.add("mod" + k + ":*");
        }
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
            () -> TargetNbt.parseSelector(many, "compareNbt", true));
        assertTrue(refused.getMessage().contains(String.valueOf(TargetNbt.MAX_PATTERNS)), refused.getMessage());
        JsonArray wrong = new JsonArray();
        wrong.add(3);
        assertThrows(IllegalArgumentException.class, () -> TargetNbt.parseSelector(wrong, "compareNbt", true));
    }
}
