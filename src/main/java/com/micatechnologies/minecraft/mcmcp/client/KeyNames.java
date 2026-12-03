package com.micatechnologies.minecraft.mcmcp.client;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.annotation.Nullable;

/**
 * LWJGL 2 key names, their key codes, and the character a press of each types (#239). No Minecraft or
 * LWJGL class, so it is unit-tested on its own, against LWJGL's own constants.
 *
 * <p>A screen that checks a key binding in {@code keyTyped(char, int)} compares the key code, so a
 * key sent as a character alone, with code 0, never matches it. This is what gives a named key its
 * real code. The names are LWJGL's ({@code Keyboard.getKeyName}): {@code J}, {@code RETURN},
 * {@code LSHIFT}, {@code F5}, {@code NUMPAD1}, and a few aliases a person would type instead.
 */
public final class KeyNames {

    private static final Map<String, Integer> CODES = new LinkedHashMap<>();
    private static final Map<String, String> ALIASES = new LinkedHashMap<>();

    static {
        put("ESCAPE", 1);
        String digits = "1234567890";
        for (int i = 0; i < digits.length(); i++) {
            put(String.valueOf(digits.charAt(i)), 2 + i);
        }
        put("MINUS", 12);
        put("EQUALS", 13);
        put("BACK", 14);
        put("TAB", 15);
        putRow("QWERTYUIOP", 16);
        put("LBRACKET", 26);
        put("RBRACKET", 27);
        put("RETURN", 28);
        put("LCONTROL", 29);
        putRow("ASDFGHJKL", 30);
        put("SEMICOLON", 39);
        put("APOSTROPHE", 40);
        put("GRAVE", 41);
        put("LSHIFT", 42);
        put("BACKSLASH", 43);
        putRow("ZXCVBNM", 44);
        put("COMMA", 51);
        put("PERIOD", 52);
        put("SLASH", 53);
        put("RSHIFT", 54);
        put("MULTIPLY", 55);
        put("LMENU", 56);
        put("SPACE", 57);
        put("CAPITAL", 58);
        for (int i = 1; i <= 10; i++) {
            put("F" + i, 58 + i);
        }
        put("NUMLOCK", 69);
        put("SCROLL", 70);
        put("NUMPAD7", 71);
        put("NUMPAD8", 72);
        put("NUMPAD9", 73);
        put("SUBTRACT", 74);
        put("NUMPAD4", 75);
        put("NUMPAD5", 76);
        put("NUMPAD6", 77);
        put("ADD", 78);
        put("NUMPAD1", 79);
        put("NUMPAD2", 80);
        put("NUMPAD3", 81);
        put("NUMPAD0", 82);
        put("DECIMAL", 83);
        put("F11", 87);
        put("F12", 88);
        put("NUMPADENTER", 156);
        put("RCONTROL", 157);
        put("DIVIDE", 181);
        put("RMENU", 184);
        put("PAUSE", 197);
        put("HOME", 199);
        put("UP", 200);
        put("PRIOR", 201);
        put("LEFT", 203);
        put("RIGHT", 205);
        put("END", 207);
        put("DOWN", 208);
        put("NEXT", 209);
        put("INSERT", 210);
        put("DELETE", 211);
        put("LMETA", 219);
        put("RMETA", 220);

        ALIASES.put("ENTER", "RETURN");
        ALIASES.put("ESC", "ESCAPE");
        ALIASES.put("BACKSPACE", "BACK");
        ALIASES.put("PAGEUP", "PRIOR");
        ALIASES.put("PAGEDOWN", "NEXT");
        ALIASES.put("LALT", "LMENU");
        ALIASES.put("RALT", "RMENU");
        ALIASES.put("LCTRL", "LCONTROL");
        ALIASES.put("RCTRL", "RCONTROL");
        ALIASES.put("CAPSLOCK", "CAPITAL");
    }

    /** The LWJGL key code of Left Control, Left Shift and Left Alt, held for a binding's modifier. */
    public static final int LCONTROL = 29;
    public static final int LSHIFT = 42;
    public static final int LMENU = 56;
    public static final int LMETA = 219;

    private KeyNames() {
    }

    private static void put(String name, int code) {
        CODES.put(name, code);
    }

    private static void putRow(String letters, int firstCode) {
        for (int i = 0; i < letters.length(); i++) {
            put(String.valueOf(letters.charAt(i)), firstCode + i);
        }
    }

    /** Every canonical name, in key-code order, for a schema's enumeration. */
    public static Map<String, Integer> all() {
        return Collections.unmodifiableMap(CODES);
    }

    /**
     * The canonical name for what a caller wrote: any case, an alias, or with LWJGL's {@code KEY_}
     * prefix. Null when it names no key.
     */
    @Nullable
    public static String canonical(@Nullable String name) {
        if (name == null) {
            return null;
        }
        String upper = name.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("KEY_")) {
            upper = upper.substring(4);
        }
        String aliased = ALIASES.get(upper);
        if (aliased != null) {
            upper = aliased;
        }
        return CODES.containsKey(upper) ? upper : null;
    }

    /** The LWJGL key code for a name, or -1 when it names no key. */
    public static int code(@Nullable String name) {
        String canonical = canonical(name);
        return canonical == null ? -1 : CODES.get(canonical);
    }

    /** The canonical name of a key code, or null. */
    @Nullable
    public static String nameOf(int code) {
        for (Map.Entry<String, Integer> entry : CODES.entrySet()) {
            if (entry.getValue() == code) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * The character a press of this key types with no modifier held, as LWJGL reports it on a US
     * layout: lower-case letters, digits and punctuation, and the control characters Enter, Tab,
     * Backspace and Escape send. 0 for a key that types nothing (arrows, F keys, modifiers).
     */
    public static char character(int code) {
        String name = nameOf(code);
        if (name == null) {
            return '\0';
        }
        if (name.length() == 1) {
            return Character.toLowerCase(name.charAt(0));
        }
        if (name.startsWith("NUMPAD") && name.length() == 7) {
            return name.charAt(6);
        }
        switch (name) {
            case "MINUS":
            case "SUBTRACT":
                return '-';
            case "EQUALS":
                return '=';
            case "LBRACKET":
                return '[';
            case "RBRACKET":
                return ']';
            case "SEMICOLON":
                return ';';
            case "APOSTROPHE":
                return '\'';
            case "GRAVE":
                return '`';
            case "BACKSLASH":
                return '\\';
            case "COMMA":
                return ',';
            case "PERIOD":
            case "DECIMAL":
                return '.';
            case "SLASH":
            case "DIVIDE":
                return '/';
            case "MULTIPLY":
                return '*';
            case "ADD":
                return '+';
            case "SPACE":
                return ' ';
            case "RETURN":
            case "NUMPADENTER":
                return '\r';
            case "TAB":
                return '\t';
            case "BACK":
                return '\b';
            case "ESCAPE":
                return (char) 27;
            default:
                return '\0';
        }
    }
}
