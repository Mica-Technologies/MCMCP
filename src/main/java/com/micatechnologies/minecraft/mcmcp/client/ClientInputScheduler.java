package com.micatechnologies.minecraft.mcmcp.client;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Holds synthetic key presses down for a requested number of ticks, then releases them.
 *
 * <h2>Why not just press and release</h2>
 *
 * Minecraft's input is sampled once per tick, not event-driven. A key set down and released inside
 * one scheduled task is never observed by the game at all — the movement input is read on the next
 * tick boundary and by then the key is already up. Anything that needs to last (walking forward,
 * holding to break a block, sprinting) has to stay down across real ticks, which means something has
 * to own the release. That is this class.
 *
 * <p>Presses are injected through {@link KeyBinding#setKeyBindState} and {@link KeyBinding#onTick},
 * the same two entry points the real keyboard handler uses. That matters: it means synthetic input
 * goes through the identical path as a human's keystroke — the same movement handling, the same
 * click cooldowns, the same anti-cheat surface on whatever server the player is on. There is no
 * separate "bot mode" that behaves differently from a person playing.
 *
 * <h2>Safety on disconnect</h2>
 *
 * {@link #releaseAll} runs whenever the player leaves a world. Without it, a hold in flight when the
 * connection drops leaves the key latched down: the player rejoins already walking forward, with no
 * physical key to let go of.
 */
@SideOnly(Side.CLIENT)
public final class ClientInputScheduler {

    private static final List<PendingRelease> PENDING = new ArrayList<>();

    private static boolean registered;

    private ClientInputScheduler() {
    }

    /** Subscribes to the client tick. Called once from the client proxy. */
    public static synchronized void register() {
        if (registered) {
            return;
        }
        MinecraftForge.EVENT_BUS.register(new ClientInputScheduler.Events());
        MinecraftForge.EVENT_BUS.register(new RawMouse.Events());
        registered = true;
    }

    /**
     * Presses {@code binding} and releases it {@code ticks} later.
     *
     * <p>Must be called on the client thread. The returned future completes on the client thread at
     * release time, so a tool can wait for the input to have actually finished before reporting
     * success — which is the difference between "I pressed forward" and "I walked forward for a
     * second".
     *
     * @param ticks how long to hold, in game ticks (20 per second); values below 1 are treated as 1
     */
    public static CompletableFuture<Void> hold(KeyBinding binding, int ticks) {
        return hold(binding, 0, ticks);
    }

    /**
     * Presses {@code binding} after {@code delayTicks} ticks and releases it {@code ticks} later.
     *
     * <p>The delay exists for key combinations. {@code Minecraft.runTick} handles clicks before it
     * updates the player, and the player update is where sneak is read and sent to the server. Sneak
     * and use pressed together therefore right-click as a player who is not sneaking yet — which
     * opens the chest the combination was meant to place against. Pressing the action a tick later
     * lets the modifier land first, on the client and in the server's packet order alike.
     *
     * @param delayTicks ticks to wait before pressing; 0 presses immediately
     */
    public static CompletableFuture<Void> hold(KeyBinding binding, int delayTicks, int ticks) {
        return schedule(new PendingRelease(binding, -1, Math.max(0, delayTicks), Math.max(1, ticks),
            new CompletableFuture<Void>()));
    }

    /**
     * Holds a keyboard key down where LWJGL reports it ({@link RawKeyboard}), for mods that poll
     * {@code Keyboard.isKeyDown} and never see a keybinding. No keybinding is pressed.
     *
     * <p>A negative code is a mouse button, as in a {@link KeyBinding}, and is a real click to the
     * game ({@link RawMouse}), keybinding included. Its hold ends early when a screen opens.
     *
     * @param keyCode an LWJGL key code, 1 to 255, or a mouse button's keybinding code, -100 and up
     */
    public static CompletableFuture<Void> holdRaw(int keyCode, int delayTicks, int ticks) {
        return schedule(new PendingRelease(null, keyCode, Math.max(0, delayTicks), Math.max(1, ticks),
            new CompletableFuture<Void>()));
    }

    /**
     * Presses one binding itself rather than the key it is bound to (#165): its own pressed flag and
     * press counter, so {@code isKeyDown()} and {@code isPressed()} both see it.
     *
     * <p>For a mod's binding addressed by id. Going through the key code instead would miss a binding
     * that is unbound, needs a modifier, or shares its key with another binding in a different
     * conflict context, which is common for mod keys; and it would press whatever else shares the
     * key. Nothing else is pressed here.
     */
    public static CompletableFuture<Void> holdDirect(KeyBinding binding, int delayTicks, int ticks) {
        PendingRelease pending = new PendingRelease(binding, -1, Math.max(0, delayTicks),
            Math.max(1, ticks), new CompletableFuture<Void>());
        pending.direct = true;
        return schedule(pending);
    }

    private static CompletableFuture<Void> schedule(PendingRelease pending) {
        pending.tag = scheduleTag;
        if (pending.delayTicks == 0) {
            pending.press();
        }
        synchronized (PENDING) {
            PENDING.add(pending);
        }
        return pending.future;
    }

    /** Tag given to holds scheduled inside {@link #tagged}. Client thread only. */
    private static Object scheduleTag;

    /**
     * Runs {@code body} with every hold it schedules tagged {@code tag}, so {@link #releaseTagged}
     * can let go of exactly those. Client thread only.
     */
    public static <T> T tagged(Object tag, java.util.function.Supplier<T> body) {
        Object previous = scheduleTag;
        scheduleTag = tag;
        try {
            return body.get();
        }
        finally {
            scheduleTag = previous;
        }
    }

    /**
     * Releases every hold tagged {@code tag} at once, and completes its future. Client thread only.
     *
     * @return how many holds were let go
     */
    public static int releaseTagged(Object tag) {
        List<PendingRelease> releasing = new ArrayList<>();
        synchronized (PENDING) {
            for (Iterator<PendingRelease> it = PENDING.iterator(); it.hasNext(); ) {
                PendingRelease pending = it.next();
                if (pending.tag == tag) {
                    releasing.add(pending);
                    it.remove();
                }
            }
        }
        for (PendingRelease pending : releasing) {
            try {
                if (pending.pressed) {
                    pending.release();
                }
            }
            catch (Exception e) {
                Mcmcp.LOGGER.error("MCMCP failed to release a synthetic key press", e);
            }
            pending.future.complete(null);
        }
        return releasing.size();
    }

    /** How many holds tagged {@code tag} are still waiting to be released. */
    public static int countTagged(Object tag) {
        int count = 0;
        synchronized (PENDING) {
            for (PendingRelease pending : PENDING) {
                if (pending.tag == tag) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Releases every held key immediately and completes the waiting futures.
     *
     * <p>Completes rather than cancels: the caller asked for input to be applied and it was, just
     * cut short. Failing those futures would surface as a tool error on an action that did happen.
     */
    public static void releaseAll() {
        List<PendingRelease> releasing;
        synchronized (PENDING) {
            releasing = new ArrayList<>(PENDING);
            PENDING.clear();
        }
        for (PendingRelease pending : releasing) {
            try {
                // A press still waiting on its delay never went down, and releasing it here would
                // let go of a key the human may be holding.
                if (pending.pressed) {
                    pending.release();
                }
            }
            catch (Exception e) {
                Mcmcp.LOGGER.error("MCMCP failed to release a synthetic key press", e);
            }
            pending.future.complete(null);
        }
    }

    public static int pendingCount() {
        synchronized (PENDING) {
            return PENDING.size();
        }
    }

    /**
     * Event subscriber, kept as a nested class so the static scheduler itself is never registered on
     * the event bus twice by an accidental second {@code register()}.
     */
    public static class Events {

        /**
         * Raw holds go back into LWJGL's buffer after each poll, before any other handler reads it;
         * the client tick for code that polls per tick, the render tick for code that polls per frame.
         */
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onClientTickStart(TickEvent.ClientTickEvent event) {
            if (event.phase == TickEvent.Phase.START) {
                RawKeyboard.reassert();
                RawMouse.reassert();
                SyntheticMouse.reassert();
            }
        }

        /** Also where a synthetic click moves on by one frame ({@link SyntheticMouse}). */
        @SubscribeEvent(priority = EventPriority.HIGHEST)
        public void onRenderTickStart(TickEvent.RenderTickEvent event) {
            if (event.phase == TickEvent.Phase.START) {
                RawKeyboard.reassert();
                RawMouse.reassert();
                SyntheticMouse.onFrame();
            }
        }

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }

            Minecraft mc = Minecraft.getMinecraft();
            if (mc.world == null || mc.player == null) {
                // Left the world with input still held. Latched keys would carry into the next world.
                if (pendingCount() > 0) {
                    releaseAll();
                }
                return;
            }

            List<PendingRelease> completed = null;
            synchronized (PENDING) {
                Iterator<PendingRelease> iterator = PENDING.iterator();
                while (iterator.hasNext()) {
                    PendingRelease pending = iterator.next();
                    if (!pending.pressed) {
                        // Pressed at the end of this tick, so the next tick is the first to see it.
                        // Its hold starts counting from there, not here.
                        if (--pending.delayTicks <= 0) {
                            pending.press();
                        }
                        continue;
                    }
                    if (--pending.remainingTicks > 0 && !pending.cutShort()) {
                        continue;
                    }
                    pending.release();
                    iterator.remove();
                    if (completed == null) {
                        completed = new ArrayList<>(2);
                    }
                    completed.add(pending);
                }
            }

            // Completing outside the lock: a future's completion runs the waiting tool's continuation
            // inline, and holding the scheduler lock through arbitrary tool code invites a deadlock
            // against another thread trying to start a hold.
            if (completed != null) {
                for (PendingRelease pending : completed) {
                    pending.future.complete(null);
                }
            }
        }
    }

    private static final class PendingRelease {

        /** The binding to press, or null for a raw hold of {@link #rawKeyCode}. */
        final KeyBinding binding;
        final int rawKeyCode;
        final CompletableFuture<Void> future;

        int delayTicks;
        int remainingTicks;
        boolean pressed;
        /** Press the binding's own state ({@link KeyBindingPress}) rather than its key code. */
        boolean direct;
        /** What scheduled it, for {@link #releaseTagged}; null for an ordinary hold. */
        Object tag;
        /** The press of a raw mouse button, once it is down. */
        RawMouseState.Press mousePress;

        PendingRelease(KeyBinding binding, int rawKeyCode, int delayTicks, int remainingTicks,
                       CompletableFuture<Void> future) {
            this.binding = binding;
            this.rawKeyCode = rawKeyCode;
            this.delayTicks = delayTicks;
            this.remainingTicks = remainingTicks;
            this.future = future;
        }

        /** Whether this is a raw mouse button the game let go of already. */
        boolean cutShort() {
            return mousePress != null && mousePress.cut() != null;
        }

        void press() {
            pressed = true;
            if (binding == null && rawKeyCode < 0) {
                mousePress = RawMouse.down(RawMouse.buttonOf(rawKeyCode));
                return;
            }
            if (binding == null) {
                RawKeyboard.down(rawKeyCode);
                return;
            }
            if (direct) {
                KeyBindingPress.press(binding);
            }
            else {
                int keyCode = binding.getKeyCode();
                KeyBinding.setKeyBindState(keyCode, true);
                // onTick increments the binding's press counter, which is what isPressed() consumes.
                // Without it, click-style bindings (attack, use) register as "held" but never as
                // "clicked", so Minecraft.runTick never calls clickMouse and nothing happens.
                KeyBinding.onTick(keyCode);
            }
            // Then Forge's KeyInputEvent, once a press, as runTickKeyboard posts it after a real key
            // (#223): mods that open their screens from it saw the press count and never ran.
            KeyInputEvents.fire(binding);
        }

        void release() {
            if (mousePress != null) {
                RawMouse.up(mousePress);
            }
            else if (binding == null) {
                RawKeyboard.up(rawKeyCode);
            }
            else if (direct) {
                KeyBindingPress.release(binding);
            }
            else {
                KeyBinding.setKeyBindState(binding.getKeyCode(), false);
            }
        }
    }
}
