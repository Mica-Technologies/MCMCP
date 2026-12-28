package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.regions.NbtProjection;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagByteArray;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagIntArray;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagLongArray;
import net.minecraft.nbt.NBTTagString;

/**
 * A page of one NBT value that is too long to read whole (#268): part of a string by characters, or of a
 * list or numeric array by elements, with the total and where the next page starts. The value never holds
 * anything that is not in the tag.
 */
final class NbtPages {

    /** Most characters of a string one page holds. */
    static final int MAX_CHARS = 262_144;

    /** Most elements of a list or array one page holds. */
    static final int MAX_ELEMENTS = 32_768;

    static final int DEFAULT_CHARS = 32_000;
    static final int DEFAULT_ELEMENTS = 4_096;

    private NbtPages() {
    }

    /**
     * @param path  where the value is, as {@code keys} takes it: {@code apps}, {@code Items[0].tag.pages}
     * @param limit characters or elements wanted; 0 for the default of the value's type
     * @return {@code {key, type, total, offset, returned, nextOffset?, value}}, or {@code {key, error}}
     */
    static JsonObject page(NBTTagCompound tag, String path, int offset, int limit) {
        JsonObject json = new JsonObject();
        json.addProperty("key", path);
        NBTBase at = tag;
        for (String step : NbtProjection.steps(path)) {
            NBTBase next = null;
            if (at instanceof NBTTagCompound) {
                next = ((NBTTagCompound) at).getTag(step);
            }
            else if (at instanceof NBTTagList) {
                int index = index(step);
                if (index < 0) {
                    json.addProperty("error", "'" + step + "' is asked of a list: name one element, as [0].");
                    return json;
                }
                next = index < ((NBTTagList) at).tagCount() ? ((NBTTagList) at).get(index) : null;
            }
            if (next == null) {
                json.addProperty("error", "The tag has no '" + path + "' (nothing at '" + step + "').");
                return json;
            }
            at = next;
        }
        if (at instanceof NBTTagString) {
            String text = ((NBTTagString) at).getString();
            int from = Math.min(offset, text.length());
            // Never half of a surrogate pair: JSON cannot carry one, and it would come back as '?'.
            if (from > 0 && from < text.length() && Character.isLowSurrogate(text.charAt(from))
                && Character.isHighSurrogate(text.charAt(from - 1))) {
                from--;
            }
            int to = NbtJson.cutAt(text, from, limit(limit, DEFAULT_CHARS, MAX_CHARS));
            head(json, "string", text.length(), from, to);
            json.addProperty("value", text.substring(from, to));
            return json;
        }
        if (at instanceof NBTTagList) {
            NBTTagList list = (NBTTagList) at;
            int from = Math.min(offset, list.tagCount());
            int to = Math.min(list.tagCount(), from + limit(limit, DEFAULT_ELEMENTS, MAX_ELEMENTS));
            JsonArray values = new JsonArray();
            int chars = 0;
            int end = from;
            while (end < to) {
                NbtJson.Read element = NbtJson.read(list.get(end));
                int size = element.json.toString().length();
                // At least one, or an element of any size would be a page that never moves on.
                if (end > from && chars + size > NbtJson.MAX_CHARS) {
                    break;
                }
                chars += size;
                values.add(element.json);
                if (element.truncated != null) {
                    // Too long inside one element: named by its own path, to page through in turn.
                    JsonObject cuts = json.has(NbtJson.TRUNCATED_VALUES)
                        ? json.getAsJsonObject(NbtJson.TRUNCATED_VALUES) : new JsonObject();
                    cuts.add(path + "[" + end + "]", element.truncated);
                    json.add(NbtJson.TRUNCATED_VALUES, cuts);
                }
                end++;
            }
            head(json, "list", list.tagCount(), from, end);
            json.add("value", values);
            return json;
        }
        long[] numbers = null;
        String type = null;
        if (at instanceof NBTTagIntArray) {
            type = "int[]";
            int[] ints = ((NBTTagIntArray) at).getIntArray();
            numbers = new long[ints.length];
            for (int i = 0; i < ints.length; i++) {
                numbers[i] = ints[i];
            }
        }
        else if (at instanceof NBTTagByteArray) {
            type = "byte[]";
            byte[] bytes = ((NBTTagByteArray) at).getByteArray();
            numbers = new long[bytes.length];
            for (int i = 0; i < bytes.length; i++) {
                numbers[i] = bytes[i];
            }
        }
        else if (at instanceof NBTTagLongArray) {
            type = "long[]";
            numbers = NbtJson.longs((NBTTagLongArray) at);
        }
        if (numbers == null) {
            json.addProperty("error", "'" + path + "' is not a string, a list or an array: read it with 'keys'.");
            return json;
        }
        int from = Math.min(offset, numbers.length);
        int to = Math.min(numbers.length, from + limit(limit, DEFAULT_ELEMENTS, MAX_ELEMENTS));
        JsonArray values = new JsonArray();
        for (int i = from; i < to; i++) {
            values.add(numbers[i]);
        }
        head(json, type, numbers.length, from, to);
        json.add("value", values);
        return json;
    }

    private static int limit(int asked, int fallback, int most) {
        return asked <= 0 ? fallback : Math.min(asked, most);
    }

    private static int index(String step) {
        try {
            return Integer.parseInt(step);
        }
        catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void head(JsonObject json, String type, int total, int from, int to) {
        json.addProperty("type", type);
        json.addProperty("total", total);
        json.addProperty("offset", from);
        json.addProperty("returned", to - from);
        if (to < total) {
            json.addProperty("nextOffset", to);
        }
    }
}
