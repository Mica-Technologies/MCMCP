package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.client.event.MouseEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Mouse;

/**
 * Mouse buttons pressed in the world where LWJGL itself reports them (#263), the mouse twin of
 * {@link RawKeyboard}.
 *
 * <p>A real in-world click is one event in LWJGL's queue, and {@code Minecraft.runTickMouse} does
 * everything with it: {@code Mouse.next()}, Forge's cancellable {@code MouseEvent}, the keybinding's
 * state and press count, then {@code InputEvent.MouseInputEvent}. So the event is put in that queue
 * ({@code Mouse.readBuffer}, where {@code Mouse.poll()} puts a real one) and the game does the rest;
 * no step of it is imitated here. {@code Mouse.isButtonDown} is a separate buffer that the real mouse
 * refills every frame, so the button is written back over it at the start of each client and render
 * tick, as a raw key is.
 *
 * <p>Events are queued at client tick START, at the lowest priority: after {@link ClientInputLock} has
 * drained a person's input, and just before the same tick's {@code runTickMouse} reads them, so none is
 * left over for a screen opened later.
 *
 * <p>In-world only. When a screen opens or the world goes away, every button is let go at once.
 * Client thread only.
 */
@SideOnly(Side.CLIENT)
public final class RawMouse {

    /** What a mouse button's key code is in a {@link KeyBinding}: the button minus this. */
    private static final int BINDING_OFFSET = 100;

    private static final RawMouseState STATE = new RawMouseState();

    private static Field queueField;
    private static boolean lookedUp;

    /** Set while vanilla handles a press of ours in a window that has no input focus. */
    private static boolean borrowedFocus;

    private RawMouse() {
    }

    /** The button a keybinding's key code names, or -1 when it is a keyboard key or unbound. */
    public static int buttonOf(int keyCode) {
        return keyCode < 0 ? keyCode + BINDING_OFFSET : -1;
    }

    public static int keyCodeOf(int button) {
        return button - BINDING_OFFSET;
    }

    /** Why {@code button} cannot be pressed raw now, or null when it can. Presses nothing. */
    @Nullable
    public static String refusal(int button) {
        if (!SyntheticMouse.canHoldButtons() || queue() == null) {
            return "LWJGL's mouse state cannot be reached in this game, so raw mouse buttons are unavailable; "
                + "nothing was pressed. Leave out 'raw' to press the keybinding instead.";
        }
        if (button < 0 || button >= Mouse.getButtonCount()) {
            return "This mouse has no button " + button + " (LWJGL reports " + Mouse.getButtonCount()
                + "). Nothing was pressed.";
        }
        if (Minecraft.getMinecraft().currentScreen != null) {
            return "A screen is open, so a click would go to it and not into the world. Nothing was pressed. "
                + "Close it with client_gui_close, or click it with client_gui_click.";
        }
        return null;
    }

    /** Presses a button; the event goes in at the next tick. The result ends this hold in {@link #up}. */
    static RawMouseState.Press down(int button) {
        RawMouseState.Press press = STATE.down(button);
        if (!cutIfOutOfWorld()) {
            SyntheticMouse.writeButton(button, true);
        }
        return press;
    }

    static void up(RawMouseState.Press press) {
        if (STATE.up(press)) {
            // A person holding the same button gets it back at the next poll.
            SyntheticMouse.writeButton(press.button, false);
        }
    }

    /** Writes every held button back over the last poll. */
    static void reassert() {
        if (STATE.isIdle() || cutIfOutOfWorld()) {
            return;
        }
        for (int button : STATE.heldButtons()) {
            SyntheticMouse.writeButton(button, true);
            // Asked the way a polling mod asks.
            if (Mouse.isCreated() && Mouse.isButtonDown(button)) {
                STATE.noteSeen(button);
            }
        }
    }

    /** Whether the event LWJGL is reporting is one this class queued, not a person's. */
    static boolean isOwnEvent() {
        return current() != null;
    }

    /** What became of the latest raw press of a button, for a tool to report. */
    public static JsonObject report(int button) {
        JsonObject json = new JsonObject();
        json.addProperty("button", RawMouseState.nameOf(button));
        RawMouseState.Press press = STATE.latest(button);
        json.addProperty("pressDelivered", press != null && press.pressDelivered());
        json.addProperty("seenHeld", press != null && press.seen());
        if (press == null) {
            return json;
        }
        if (press.pressCancelled()) {
            json.addProperty("cancelledByMod", true);
        }
        if (press.cut() != null) {
            json.addProperty("cutShort", press.cut());
        }
        return json;
    }

    /** The mouse button a {@code rawKeys} name means: -1 for no such button, null for a keyboard key. */
    @Nullable
    public static Integer parseName(String name) {
        return RawMouseState.isMouseName(name) ? RawMouseState.parseButton(name) : null;
    }

    @Nullable
    private static RawMouseState.Event current() {
        return STATE.match(Mouse.getEventButton(), Mouse.getEventButtonState(), Mouse.getEventNanoseconds());
    }

    private static boolean cutIfOutOfWorld() {
        Minecraft mc = Minecraft.getMinecraft();
        boolean noWorld = mc.world == null || mc.player == null;
        if (!noWorld && mc.currentScreen == null) {
            return false;
        }
        letGo(STATE.cut(noWorld ? "the world was left" : "a screen opened"));
        return true;
    }

    /** Lets buttons go without an event, for when the game will not read one. */
    private static void letGo(Set<Integer> buttons) {
        for (int button : buttons) {
            SyntheticMouse.writeButton(button, false);
            KeyBinding.setKeyBindState(keyCodeOf(button), false);
        }
    }

    private static void queueEvents() {
        if (STATE.isIdle() || cutIfOutOfWorld()) {
            return;
        }
        ByteBuffer queue = queue();
        // No movement either way: a captured mouse's events carry a delta, a free one's a position.
        int x = Mouse.isGrabbed() ? 0 : Mouse.getEventX();
        int y = Mouse.isGrabbed() ? 0 : Mouse.getEventY();
        for (RawMouseState.Event event : STATE.take(System.nanoTime())) {
            if (queue == null
                || !RawMouseState.append(queue, event.press.button, event.down, x, y, event.stamp())) {
                // Reported as not delivered, and an unsent release is made good at the tick's end.
                Mcmcp.LOGGER.warn("MCMCP could not queue a raw mouse event");
            }
        }
    }

    private static void returnFocus() {
        if (borrowedFocus) {
            borrowedFocus = false;
            Minecraft.getMinecraft().inGameHasFocus = false;
        }
    }

    /**
     * LWJGL's event queue, or null when this is not the LWJGL 2 whose layout is known. Read each time:
     * recreating the display (a fullscreen switch) makes a new one.
     */
    @Nullable
    private static ByteBuffer queue() {
        if (!lookedUp) {
            lookedUp = true;
            try {
                // By reflection: as a constant it would be compiled in here, and prove nothing.
                int eventSize = Mouse.class.getField("EVENT_SIZE").getInt(null);
                Field field = Mouse.class.getDeclaredField("readBuffer");
                field.setAccessible(true);
                if (eventSize == RawMouseState.EVENT_BYTES && field.getType() == ByteBuffer.class) {
                    queueField = field;
                }
                else {
                    Mcmcp.LOGGER.warn("LWJGL's mouse events have an unknown layout; raw mouse buttons are "
                        + "unavailable");
                }
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP cannot reach LWJGL's mouse queue; raw mouse buttons are unavailable", e);
            }
        }
        if (queueField == null || !Mouse.isCreated()) {
            return null;
        }
        try {
            return (ByteBuffer) queueField.get(null);
        }
        catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    /** Registered by {@link ClientInputScheduler#register}. */
    public static class Events {

        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onTickStart(TickEvent.ClientTickEvent event) {
            if (event.phase == TickEvent.Phase.START) {
                queueEvents();
            }
        }

        /** Ahead of the scheduler's own end of tick, which ends a hold that was cut short here. */
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onTickEnd(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            returnFocus();
            letGo(STATE.endTick());
            if (!STATE.isIdle()) {
                cutIfOutOfWorld();
            }
        }

        /** Noted as cancelled until {@link #onMouseInput}, which a cancelled event never reaches. */
        @SubscribeEvent(priority = EventPriority.HIGHEST, receiveCanceled = true)
        public void onMouse(MouseEvent event) {
            RawMouseState.Event own = current();
            if (own != null) {
                STATE.delivered(own, true);
            }
        }

        /**
         * Vanilla answers a press in an unfocused game by capturing the cursor, which would take the
         * person's mouse out of the window they are working in. With the flag up for the few lines
         * between this event and the next, it does not.
         */
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void beforeVanilla(MouseEvent event) {
            Minecraft mc = Minecraft.getMinecraft();
            if (!mc.inGameHasFocus && event.isButtonstate() && isOwnEvent()) {
                mc.inGameHasFocus = true;
                borrowedFocus = true;
            }
        }

        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onMouseInput(InputEvent.MouseInputEvent event) {
            returnFocus();
            RawMouseState.Event own = current();
            if (own != null) {
                STATE.delivered(own, false);
            }
        }
    }
}
