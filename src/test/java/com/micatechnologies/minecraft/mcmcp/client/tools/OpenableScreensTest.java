package com.micatechnologies.minecraft.mcmcp.client.tools;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class OpenableScreensTest {

    private static final List<String> ADDED_IN_259 = Arrays.asList("main", "singleplayer", "multiplayer",
        "language", "resource_packs", "skin", "chat_options", "advancements", "statistics", "lan");

    @Test
    void everyScreenTheMenusReachCanBeOpenedAndTheRefusalNamesThemAll() {
        String refusal = OpenableScreens.unknownScreen("nope");
        for (String screen : ADDED_IN_259) {
            assertTrue(OpenableScreens.isOpenable(screen), screen);
            assertTrue(refusal.contains(screen), screen);
        }
        assertTrue(refusal.contains("mod_config"));
    }

    @Test
    void pauseMenuScreensNeedAWorld() {
        for (String screen : Arrays.asList("pause", "chat", "advancements", "statistics", "lan")) {
            assertNotNull(OpenableScreens.openRefusal(screen, false, false, false, false), screen);
        }
        assertNull(OpenableScreens.openRefusal("statistics", true, false, false, false));
        assertNull(OpenableScreens.openRefusal("advancements", true, false, false, false));
    }

    @Test
    void mainMenuScreensAreRefusedOverAWorldOrAnOpenConnectionAndPointAtClientWorldLeave() {
        for (String screen : Arrays.asList("main", "singleplayer", "multiplayer")) {
            String inWorld = OpenableScreens.openRefusal(screen, true, false, true, false);
            assertNotNull(inWorld, screen);
            assertTrue(inWorld.contains("client_world_leave"), inWorld);
            assertNotNull(OpenableScreens.openRefusal(screen, false, true, false, false), screen);
            assertNull(OpenableScreens.openRefusal(screen, false, false, false, false), screen);
        }
    }

    @Test
    void lanOpensOnlyAnOwnWorldNotYetOpenToLan() {
        assertNotNull(OpenableScreens.openRefusal("lan", true, false, false, false));
        assertNotNull(OpenableScreens.openRefusal("lan", true, false, true, true));
        assertNull(OpenableScreens.openRefusal("lan", true, false, true, false));
    }

    @Test
    void optionsScreensOpenAnywhere() {
        for (String screen : Arrays.asList("options", "video", "language", "resource_packs", "skin",
            "chat_options", "mods")) {
            assertNull(OpenableScreens.openRefusal(screen, false, false, false, false), screen);
            assertNull(OpenableScreens.openRefusal(screen, true, false, false, false), screen);
        }
    }
}
