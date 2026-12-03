package com.micatechnologies.minecraft.mcmcp.client;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.lang.reflect.Field;
import javax.annotation.Nullable;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.fml.common.FMLCommonHandler;
import org.lwjgl.input.Keyboard;

/**
 * Posts Forge's {@code InputEvent.KeyInputEvent} for a binding MCMCP pressed, as a real key press does
 * (#223).
 *
 * <p>A real press goes through {@code Minecraft.runTickKeyboard}: the binding's state and press count,
 * then {@code FMLCommonHandler.fireKeyInput()}, once per keyboard event, screen open or not. Many mods
 * open their screens from that event ({@code if (OPEN.isPressed()) mc.displayGuiScreen(...)}), so a
 * press that raised the count but posted nothing left them untestable.
 *
 * <p>Handlers also read the event itself, {@code Keyboard.getEventKey()} and
 * {@code getEventKeyState()}. Those read LWJGL's current event, which is whatever the last real key
 * was; so for the post it is made to say this binding's key went down, and put back after. LWJGL is
 * not obfuscated, so its field names hold in a released jar. Client thread only.
 */
public final class KeyInputEvents {

    @Nullable
    private static final Field CURRENT = field(Keyboard.class, "current_event");
    @Nullable
    private static final Field KEY;
    @Nullable
    private static final Field STATE;
    @Nullable
    private static final Field CHARACTER;
    @Nullable
    private static final Field REPEAT;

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
        REPEAT = event == null ? null : field(event, "repeat");
    }

    private KeyInputEvents() {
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

    /**
     * Posts a KeyInputEvent with LWJGL's current event saying {@code binding}'s key went down.
     *
     * @return whether the event was posted
     */
    public static boolean fire(KeyBinding binding) {
        Object event = null;
        int key = 0;
        boolean state = false;
        int character = 0;
        boolean repeat = false;
        boolean swapped = false;
        try {
            if (CURRENT != null && KEY != null && STATE != null && CHARACTER != null && REPEAT != null) {
                event = CURRENT.get(null);
                if (event != null) {
                    key = KEY.getInt(event);
                    state = STATE.getBoolean(event);
                    character = CHARACTER.getInt(event);
                    repeat = REPEAT.getBoolean(event);
                    // A mouse button's code is negative: the event names no key then, as a mouse press would.
                    KEY.setInt(event, Math.max(0, binding.getKeyCode()));
                    STATE.setBoolean(event, true);
                    CHARACTER.setInt(event, 0);
                    REPEAT.setBoolean(event, false);
                    swapped = true;
                }
            }
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            swapped = false;
        }
        // MCMCP's own press, which must not read as a person at the keyboard.
        ClientHumanInput.beginSynthetic();
        try {
            FMLCommonHandler.instance().fireKeyInput();
            return true;
        }
        catch (RuntimeException e) {
            // A mod's handler that throws on a key it did not expect must not take the press down.
            Mcmcp.LOGGER.warn("MCMCP: a KeyInputEvent handler threw for " + binding.getKeyDescription(), e);
            return true;
        }
        finally {
            ClientHumanInput.endSynthetic();
            if (swapped) {
                try {
                    KEY.setInt(event, key);
                    STATE.setBoolean(event, state);
                    CHARACTER.setInt(event, character);
                    REPEAT.setBoolean(event, repeat);
                }
                catch (ReflectiveOperationException | RuntimeException e) {
                    // Left as this binding's press: the next real key event overwrites it.
                }
            }
        }
    }
}
