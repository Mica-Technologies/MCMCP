package com.micatechnologies.minecraft.mcmcp.client;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.common.MinecraftForge;
import org.lwjgl.input.Keyboard;

/**
 * A key press delivered to the open screen the way a person's is (#239): the keyboard twin of
 * {@link SyntheticMouse}.
 *
 * <p>A real key reaches a screen through {@code GuiScreen.handleInput}: for each LWJGL keyboard event,
 * Forge's {@code GuiScreenEvent.KeyboardInputEvent.Pre}, then {@code handleKeyboardInput()}, which reads
 * the event ({@code Keyboard.getEventKey/getEventCharacter/getEventKeyState}) and calls
 * {@code keyTyped(char, keyCode)} on a press, then {@code Minecraft.dispatchKeypresses()}, then
 * {@code KeyboardInputEvent.Post}. Calling {@code keyTyped} with a character and code 0 skipped all of
 * that, and a screen that closes on its own binding ({@code MY_KEY.isActiveAndMatches(keyCode)})
 * could not be reached at all; nor could a screen that overrides {@code handleKeyboardInput} to read
 * LWJGL itself, or a mod that takes keys on the Forge events.
 *
 * <p>So LWJGL's current keyboard event is made to say this key went down (with the character it
 * types), and then up, and each is played through that path; {@code Keyboard.isKeyDown} reports the
 * key, and any modifier a binding needs, held between the two. All of it is put back afterwards. The
 * events are posted between {@link ClientHumanInput#beginSynthetic} and {@code endSynthetic}, so they
 * never count as a person at the keyboard. LWJGL is not obfuscated, so its field names hold in a
 * released jar; {@code keyHandled} is Forge's own field. Client thread only.
 */
public final class SyntheticKeyboard {

    @Nullable
    private static final Field CURRENT = field(Keyboard.class, "current_event");
    @Nullable
    private static final Field DOWN = field(Keyboard.class, "keyDownBuffer");
    @Nullable
    private static final Field KEY;
    @Nullable
    private static final Field STATE;
    @Nullable
    private static final Field CHARACTER;
    @Nullable
    private static final Field NANOS;
    @Nullable
    private static final Field REPEAT;
    @Nullable
    private static final Field KEY_HANDLED = field(GuiScreen.class, "keyHandled");

    static {
        Class<?> event = null;
        for (Class<?> inner : Keyboard.class.getDeclaredClasses()) {
            if ("KeyEvent".equals(inner.getSimpleName())) {
                event = inner;
            }
        }
        KEY = event == null ? null : field(event, "key");
        STATE = event == null ? null : field(event, "state");
        CHARACTER = event == null ? null : field(event, "character");
        NANOS = event == null ? null : field(event, "nanos");
        REPEAT = event == null ? null : field(event, "repeat");
    }

    private SyntheticKeyboard() {
    }

    /** What one press did. */
    public static final class Outcome {
        /** The Forge event a mod cancelled the press in, so the screen never saw it; null when none did. */
        @Nullable
        public String cancelledBy;
        /** Whether the release was delivered too: not when the press closed every screen. */
        public boolean released;
    }

    @Nullable
    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Whether this LWJGL build exposes what a press needs; without it nothing can be delivered. */
    public static boolean available() {
        return CURRENT != null && KEY != null && STATE != null && CHARACTER != null && REPEAT != null;
    }

    /**
     * Presses and releases {@code keyCode} on {@code screen}, typing {@code character}, with
     * {@code heldKeys} (a binding's modifiers) reported down throughout.
     *
     * @throws IllegalStateException when LWJGL's keyboard event cannot be set on this build
     */
    public static Outcome press(GuiScreen screen, int keyCode, char character, int... heldKeys) throws Exception {
        if (!available()) {
            throw new IllegalStateException("LWJGL's keyboard event cannot be set on this build, so a real key "
                + "press cannot be delivered.");
        }
        Object event = CURRENT.get(null);
        if (event == null) {
            throw new IllegalStateException("LWJGL has no keyboard event to set.");
        }
        int savedKey = KEY.getInt(event);
        boolean savedState = STATE.getBoolean(event);
        int savedCharacter = CHARACTER.getInt(event);
        boolean savedRepeat = REPEAT.getBoolean(event);
        long savedNanos = NANOS == null ? 0L : NANOS.getLong(event);
        ByteBuffer down = downBuffer();
        Map<Integer, Byte> savedDown = new LinkedHashMap<>();
        Outcome outcome = new Outcome();
        try {
            for (int held : heldKeys) {
                setDown(down, savedDown, held, true);
            }
            setDown(down, savedDown, keyCode, true);
            setEvent(event, keyCode, true, character);
            outcome.cancelledBy = dispatch(screen);

            setDown(down, savedDown, keyCode, false);
            setEvent(event, keyCode, false, '\0');
            GuiScreen now = Minecraft.getMinecraft().currentScreen;
            if (now != null) {
                // To whatever screen is open now, as a person's release would go: the press may have
                // swapped it. With none open the release would go to the game, which a binding's
                // press never reached here, so it is not sent.
                dispatch(now);
                outcome.released = true;
            }
        }
        finally {
            try {
                KEY.setInt(event, savedKey);
                STATE.setBoolean(event, savedState);
                CHARACTER.setInt(event, savedCharacter);
                REPEAT.setBoolean(event, savedRepeat);
                if (NANOS != null) {
                    NANOS.setLong(event, savedNanos);
                }
                if (down != null) {
                    for (Map.Entry<Integer, Byte> entry : savedDown.entrySet()) {
                        down.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                // Left as this press: the next real keyboard event and poll overwrite it.
                Mcmcp.LOGGER.debug("MCMCP could not put LWJGL's keyboard state back", e);
            }
        }
        return outcome;
    }

    private static void setEvent(Object event, int key, boolean state, char character) throws IllegalAccessException {
        KEY.setInt(event, key);
        STATE.setBoolean(event, state);
        CHARACTER.setInt(event, character);
        REPEAT.setBoolean(event, false);
        if (NANOS != null) {
            NANOS.setLong(event, System.nanoTime());
        }
    }

    @Nullable
    private static ByteBuffer downBuffer() {
        try {
            Object value = DOWN == null ? null : DOWN.get(null);
            return value instanceof ByteBuffer ? (ByteBuffer) value : null;
        }
        catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    private static void setDown(@Nullable ByteBuffer down, Map<Integer, Byte> saved, int key, boolean pressed) {
        if (down == null || key <= 0 || key >= down.capacity()) {
            return;
        }
        if (!saved.containsKey(key)) {
            saved.put(key, down.get(key));
        }
        down.put(key, (byte) (pressed ? 1 : 0));
    }

    /**
     * One keyboard event, the way Forge's {@code GuiScreen.handleInput} delivers it.
     *
     * @return "KeyboardInputEvent.Pre" if a handler cancelled it before the screen saw it, else null
     */
    @Nullable
    private static String dispatch(GuiScreen screen) throws Exception {
        if (KEY_HANDLED != null) {
            KEY_HANDLED.setBoolean(screen, false);
        }
        // MCMCP's own key, which must not read as a person at the keyboard.
        ClientHumanInput.beginSynthetic();
        try {
            if (MinecraftForge.EVENT_BUS.post(new GuiScreenEvent.KeyboardInputEvent.Pre(screen))) {
                return "KeyboardInputEvent.Pre";
            }
            screen.handleKeyboardInput();
            boolean handled = KEY_HANDLED != null && KEY_HANDLED.getBoolean(screen);
            if (screen == Minecraft.getMinecraft().currentScreen && !handled) {
                MinecraftForge.EVENT_BUS.post(new GuiScreenEvent.KeyboardInputEvent.Post(screen));
            }
        }
        finally {
            ClientHumanInput.endSynthetic();
        }
        return null;
    }
}
