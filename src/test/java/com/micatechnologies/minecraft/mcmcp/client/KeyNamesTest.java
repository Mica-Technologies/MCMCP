package com.micatechnologies.minecraft.mcmcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.lwjgl.input.Keyboard;

class KeyNamesTest {

    /**
     * LWJGL's own codes, as its KEY_ constants: compile-time constants, inlined here, since LWJGL is
     * not on the test runtime classpath.
     */
    private static final Object[][] LWJGL = {
        {"ESCAPE", Keyboard.KEY_ESCAPE}, {"1", Keyboard.KEY_1}, {"2", Keyboard.KEY_2}, {"3", Keyboard.KEY_3},
        {"4", Keyboard.KEY_4}, {"5", Keyboard.KEY_5}, {"6", Keyboard.KEY_6}, {"7", Keyboard.KEY_7},
        {"8", Keyboard.KEY_8}, {"9", Keyboard.KEY_9}, {"0", Keyboard.KEY_0}, {"MINUS", Keyboard.KEY_MINUS},
        {"EQUALS", Keyboard.KEY_EQUALS}, {"BACK", Keyboard.KEY_BACK}, {"TAB", Keyboard.KEY_TAB},
        {"Q", Keyboard.KEY_Q}, {"W", Keyboard.KEY_W}, {"E", Keyboard.KEY_E}, {"R", Keyboard.KEY_R},
        {"T", Keyboard.KEY_T}, {"Y", Keyboard.KEY_Y}, {"U", Keyboard.KEY_U}, {"I", Keyboard.KEY_I},
        {"O", Keyboard.KEY_O}, {"P", Keyboard.KEY_P}, {"LBRACKET", Keyboard.KEY_LBRACKET},
        {"RBRACKET", Keyboard.KEY_RBRACKET}, {"RETURN", Keyboard.KEY_RETURN}, {"LCONTROL", Keyboard.KEY_LCONTROL},
        {"A", Keyboard.KEY_A}, {"S", Keyboard.KEY_S}, {"D", Keyboard.KEY_D}, {"F", Keyboard.KEY_F},
        {"G", Keyboard.KEY_G}, {"H", Keyboard.KEY_H}, {"J", Keyboard.KEY_J}, {"K", Keyboard.KEY_K},
        {"L", Keyboard.KEY_L}, {"SEMICOLON", Keyboard.KEY_SEMICOLON}, {"APOSTROPHE", Keyboard.KEY_APOSTROPHE},
        {"GRAVE", Keyboard.KEY_GRAVE}, {"LSHIFT", Keyboard.KEY_LSHIFT}, {"BACKSLASH", Keyboard.KEY_BACKSLASH},
        {"Z", Keyboard.KEY_Z}, {"X", Keyboard.KEY_X}, {"C", Keyboard.KEY_C}, {"V", Keyboard.KEY_V},
        {"B", Keyboard.KEY_B}, {"N", Keyboard.KEY_N}, {"M", Keyboard.KEY_M}, {"COMMA", Keyboard.KEY_COMMA},
        {"PERIOD", Keyboard.KEY_PERIOD}, {"SLASH", Keyboard.KEY_SLASH}, {"RSHIFT", Keyboard.KEY_RSHIFT},
        {"MULTIPLY", Keyboard.KEY_MULTIPLY}, {"LMENU", Keyboard.KEY_LMENU}, {"SPACE", Keyboard.KEY_SPACE},
        {"CAPITAL", Keyboard.KEY_CAPITAL}, {"F1", Keyboard.KEY_F1}, {"F2", Keyboard.KEY_F2},
        {"F3", Keyboard.KEY_F3}, {"F4", Keyboard.KEY_F4}, {"F5", Keyboard.KEY_F5}, {"F6", Keyboard.KEY_F6},
        {"F7", Keyboard.KEY_F7}, {"F8", Keyboard.KEY_F8}, {"F9", Keyboard.KEY_F9}, {"F10", Keyboard.KEY_F10},
        {"NUMLOCK", Keyboard.KEY_NUMLOCK}, {"SCROLL", Keyboard.KEY_SCROLL}, {"NUMPAD7", Keyboard.KEY_NUMPAD7},
        {"NUMPAD8", Keyboard.KEY_NUMPAD8}, {"NUMPAD9", Keyboard.KEY_NUMPAD9}, {"SUBTRACT", Keyboard.KEY_SUBTRACT},
        {"NUMPAD4", Keyboard.KEY_NUMPAD4}, {"NUMPAD5", Keyboard.KEY_NUMPAD5}, {"NUMPAD6", Keyboard.KEY_NUMPAD6},
        {"ADD", Keyboard.KEY_ADD}, {"NUMPAD1", Keyboard.KEY_NUMPAD1}, {"NUMPAD2", Keyboard.KEY_NUMPAD2},
        {"NUMPAD3", Keyboard.KEY_NUMPAD3}, {"NUMPAD0", Keyboard.KEY_NUMPAD0}, {"DECIMAL", Keyboard.KEY_DECIMAL},
        {"F11", Keyboard.KEY_F11}, {"F12", Keyboard.KEY_F12}, {"NUMPADENTER", Keyboard.KEY_NUMPADENTER},
        {"RCONTROL", Keyboard.KEY_RCONTROL}, {"DIVIDE", Keyboard.KEY_DIVIDE}, {"RMENU", Keyboard.KEY_RMENU},
        {"PAUSE", Keyboard.KEY_PAUSE}, {"HOME", Keyboard.KEY_HOME}, {"UP", Keyboard.KEY_UP},
        {"PRIOR", Keyboard.KEY_PRIOR}, {"LEFT", Keyboard.KEY_LEFT}, {"RIGHT", Keyboard.KEY_RIGHT},
        {"END", Keyboard.KEY_END}, {"DOWN", Keyboard.KEY_DOWN}, {"NEXT", Keyboard.KEY_NEXT},
        {"INSERT", Keyboard.KEY_INSERT}, {"DELETE", Keyboard.KEY_DELETE}, {"LMETA", Keyboard.KEY_LMETA},
        {"RMETA", Keyboard.KEY_RMETA},
    };

    @Test
    void everyNameHasLwjglsOwnKeyCode() {
        Map<String, Integer> all = KeyNames.all();
        assertEquals(LWJGL.length, all.size(), "the table and LWJGL's list name the same keys");
        for (Object[] pair : LWJGL) {
            assertEquals(pair[1], all.get((String) pair[0]), (String) pair[0]);
        }
    }

    @Test
    void theIssuesKeysResolveToTheirRealCodes() {
        assertEquals(Keyboard.KEY_J, KeyNames.code("J"));
        assertEquals(Keyboard.KEY_O, KeyNames.code("o"));
        assertEquals(Keyboard.KEY_F5, KeyNames.code("F5"));
    }

    @Test
    void aliasesCaseAndTheKeyPrefixAreAccepted() {
        assertEquals(Keyboard.KEY_RETURN, KeyNames.code("enter"));
        assertEquals(Keyboard.KEY_ESCAPE, KeyNames.code("Esc"));
        assertEquals(Keyboard.KEY_BACK, KeyNames.code("backspace"));
        assertEquals(Keyboard.KEY_PRIOR, KeyNames.code("PageUp"));
        assertEquals(Keyboard.KEY_LMENU, KeyNames.code("lalt"));
        assertEquals(Keyboard.KEY_J, KeyNames.code("KEY_J"));
        assertEquals(Keyboard.KEY_NUMPAD1, KeyNames.code(" numpad1 "));
    }

    @Test
    void aNameThatIsNoKeyResolvesToNothing() {
        assertEquals(-1, KeyNames.code("HYPER"));
        assertEquals(-1, KeyNames.code(""));
        assertEquals(-1, KeyNames.code(null));
        assertNull(KeyNames.canonical("F13"));
    }

    @Test
    void aKeyTypesTheCharacterAnUnshiftedPressTypes() {
        assertEquals('j', KeyNames.character(Keyboard.KEY_J));
        assertEquals('7', KeyNames.character(Keyboard.KEY_7));
        assertEquals('7', KeyNames.character(Keyboard.KEY_NUMPAD7));
        assertEquals(' ', KeyNames.character(Keyboard.KEY_SPACE));
        assertEquals('\r', KeyNames.character(Keyboard.KEY_RETURN));
        assertEquals('/', KeyNames.character(Keyboard.KEY_SLASH));
        assertEquals('\\', KeyNames.character(Keyboard.KEY_BACKSLASH));
    }

    @Test
    void aKeyThatTypesNothingHasNoCharacter() {
        assertEquals('\0', KeyNames.character(Keyboard.KEY_F5));
        assertEquals('\0', KeyNames.character(Keyboard.KEY_UP));
        assertEquals('\0', KeyNames.character(Keyboard.KEY_LSHIFT));
        assertEquals('\0', KeyNames.character(999));
    }

    @Test
    void theModifierCodesAreLwjgls() {
        assertEquals(Keyboard.KEY_LCONTROL, KeyNames.LCONTROL);
        assertEquals(Keyboard.KEY_LSHIFT, KeyNames.LSHIFT);
        assertEquals(Keyboard.KEY_LMENU, KeyNames.LMENU);
        assertEquals(Keyboard.KEY_LMETA, KeyNames.LMETA);
    }
}
