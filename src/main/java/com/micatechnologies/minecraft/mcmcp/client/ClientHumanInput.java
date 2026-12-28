package com.micatechnologies.minecraft.mcmcp.client;

import com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion;
import com.micatechnologies.minecraft.mcmcp.mcp.HumanPresence;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;

/**
 * Notices a person's keyboard and mouse, and tells {@link HumanPresence}: here for singleplayer, and
 * the server over the companion, so a teleport of this player waits until they have stopped playing.
 *
 * <p>Real input reaches the game as LWJGL events, and Forge posts one of these events for each: in a
 * world from {@code runTickKeyboard}/{@code runTickMouse}, on a screen from {@code handleInput}. MCMCP's
 * own key and mouse input posts the same events (#169, #223), between {@link #beginSynthetic} and
 * {@link #endSynthetic}, and is not counted. While {@link ClientInputLock} holds input, the queues are
 * drained before anything posts, so a person's input thrown away is not counted either.
 */
public final class ClientHumanInput {

    /** The most often the server is told: it needs to know within a second or two, not per event. */
    private static final long REPORT_EVERY_MILLIS = 2_000L;

    private static boolean registered;
    /** Client thread only. */
    private static int synthetic;
    private static volatile long lastReportedMillis;

    private ClientHumanInput() {
    }

    /** Subscribes to the input events. Called once from the client proxy. */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        MinecraftForge.EVENT_BUS.register(new Events());
        registered = true;
    }

    /** MCMCP is posting input events of its own until {@link #endSynthetic}. Client thread. */
    public static void beginSynthetic() {
        synthetic++;
    }

    public static void endSynthetic() {
        synthetic = Math.max(0, synthetic - 1);
    }

    /** When a person last gave this game input, or 0. */
    public static long lastInputMillis() {
        return HumanPresence.get().lastInputMillis(playerName());
    }

    static String playerName() {
        return Minecraft.getMinecraft().getSession().getUsername();
    }

    private static void seen() {
        if (synthetic > 0 || Minecraft.getMinecraft().player == null) {
            return;
        }
        long now = System.currentTimeMillis();
        HumanPresence.get().note(playerName(), now);
        if (now - lastReportedMillis >= REPORT_EVERY_MILLIS) {
            lastReportedMillis = now;
            ClientCompanion.reportHumanInput();
        }
    }

    public static final class Events {
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onKey(InputEvent.KeyInputEvent event) {
            seen();
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onMouse(InputEvent.MouseInputEvent event) {
            // A raw click comes through the game's own queue, so nothing brackets it as synthetic.
            if (!RawMouse.isOwnEvent()) {
                seen();
            }
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onScreenKey(GuiScreenEvent.KeyboardInputEvent.Pre event) {
            seen();
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onScreenMouse(GuiScreenEvent.MouseInputEvent.Pre event) {
            seen();
        }
    }
}
