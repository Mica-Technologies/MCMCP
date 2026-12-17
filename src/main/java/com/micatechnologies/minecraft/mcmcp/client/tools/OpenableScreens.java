package com.micatechnologies.minecraft.mcmcp.client.tools;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;

/**
 * Which screens {@code client_gui_open} takes, and when each may open.
 *
 * <p>Apart from {@link ClientGuiTools} so it names no Minecraft class: a test that loaded the tools
 * class to ask these rules loaded LWJGL with it.
 */
final class OpenableScreens {

    private OpenableScreens() {
    }

    /** Every screen client_gui_open takes: its schema enum, its check and its refusal, in one place. */
    static final List<String> ALL = Arrays.asList(
        "pause", "options", "sound", "controls", "video", "chat", "mods", "mod_config",
        "main", "singleplayer", "multiplayer", "language", "resource_packs", "skin", "chat_options",
        "advancements", "statistics", "lan");

    /** Screens a person reaches only from the pause menu, so only with a world loaded. */
    private static final Set<String> IN_WORLD_SCREENS = new HashSet<>(Arrays.asList(
        "pause", "chat", "advancements", "statistics", "lan"));

    /**
     * Screens a person reaches only from the main menu. Opened over a world, their own buttons start
     * another world or connection without leaving this one (#255), so they are refused there.
     */
    private static final Set<String> MENU_SCREENS = new HashSet<>(Arrays.asList(
        "main", "singleplayer", "multiplayer"));

    /** The refusal for a screen client_gui_open does not know, naming every one it does. */
    static String unknownScreen(String screen) {
        return "Unknown screen '" + screen + "'; use " + orList(ALL) + ".";
    }

    /** Whether client_gui_open takes {@code screen}. */
    static boolean isOpenable(String screen) {
        return ALL.contains(screen);
    }

    /** "a, b, c or d". */
    private static String orList(List<String> names) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            text.append(i == 0 ? "" : i == names.size() - 1 ? " or " : ", ").append(names.get(i));
        }
        return text.toString();
    }

    /**
     * Why {@code screen} cannot open in the client's state, or null when it can. Pure, so the rules
     * are unit-tested.
     *
     * @param inWorld      a world is loaded with a player in it
     * @param connecting   a connection is open or being made with no world yet (a login, a stray)
     * @param singleplayer the world is this client's own
     * @param lanOpen      that world is already open to LAN
     */
    @Nullable
    static String openRefusal(String screen, boolean inWorld, boolean connecting, boolean singleplayer,
                              boolean lanOpen) {
        if (IN_WORLD_SCREENS.contains(screen) && !inWorld) {
            return "'" + screen + "' needs a world, and none is loaded.";
        }
        if (MENU_SCREENS.contains(screen) && (inWorld || connecting)) {
            return "'" + screen + "' is a main-menu screen, and " + (inWorld ? "a world is loaded" : "a connection "
                + "is open") + ": opening it would leave " + (inWorld ? "the world" : "that connection")
                + " running behind it. Leave first with client_world_leave, which ends on the main menu.";
        }
        if ("lan".equals(screen) && !singleplayer) {
            return "'lan' opens a singleplayer world to LAN, and this world is a server's.";
        }
        if ("lan".equals(screen) && lanOpen) {
            return "This world is already open to LAN, so its Open to LAN button is disabled.";
        }
        return null;
    }
}
