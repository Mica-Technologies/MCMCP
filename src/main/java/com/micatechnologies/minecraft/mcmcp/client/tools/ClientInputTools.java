package com.micatechnologies.minecraft.mcmcp.client.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.client.ClientFrameClock;
import com.micatechnologies.minecraft.mcmcp.client.ClientInputLock;
import com.micatechnologies.minecraft.mcmcp.client.ClientInputScheduler;
import com.micatechnologies.minecraft.mcmcp.client.ClientHumanInput;
import com.micatechnologies.minecraft.mcmcp.client.ClientKeepAwake;
import com.micatechnologies.minecraft.mcmcp.client.KeyBindingPress;
import com.micatechnologies.minecraft.mcmcp.client.RawKeyboard;
import com.micatechnologies.minecraft.mcmcp.client.RawMouse;
import com.micatechnologies.minecraft.mcmcp.client.WindowFocus;
import com.micatechnologies.minecraft.mcmcp.json.ArgumentNames;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.json.JsonSchema;
import com.micatechnologies.minecraft.mcmcp.mcp.CallerId;
import com.micatechnologies.minecraft.mcmcp.mcp.InputClaim;
import com.micatechnologies.minecraft.mcmcp.mcp.McpRegistry;
import com.micatechnologies.minecraft.mcmcp.mcp.McpTool;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;
import com.micatechnologies.minecraft.mcmcp.tools.GameJson;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.math.MathHelper;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.event.ForgeEventFactory;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Keyboard;

/**
 * Driving the player: chat and commands, camera, movement, interaction and hotbar.
 *
 * <h2>Everything goes through the real input path</h2>
 *
 * These tools do not teleport the player, do not call {@code clickMouse} directly, and do not send
 * fabricated packets. They set keybinding state through {@link KeyBinding#setKeyBindState} and
 * {@link KeyBinding#onTick} — the same two methods the keyboard handler calls — and let the game's
 * own tick loop do the rest.
 *
 * <p>This is a design decision worth stating plainly, because the shortcut is tempting and wrong.
 * Going through the input path means synthetic actions are subject to every rule a human's are:
 * reach distance, block-break progress, item cooldowns, the movement checks on whatever server the
 * player is connected to. A model driving this cannot do anything the player could not do by hand,
 * which is the property that makes it safe to run the client endpoint on a server you do not own.
 *
 * <h2>Actions take time</h2>
 *
 * Every movement and interaction tool takes a duration in ticks and returns once that input has been
 * <em>applied</em> — not once the world has finished reacting to it. Walking forward for 20 ticks
 * returns after one second of held input; whether the player actually got anywhere depends on what
 * was in the way. Re-read state afterwards rather than assuming.
 */
@SideOnly(Side.CLIENT)
public final class ClientInputTools {

    private ClientInputTools() {
    }

    public static void register() {
        ClientInputScheduler.register();
        ClientInputLock.register();
        ClientFrameClock.register();
        ClientKeepAwake.register();
        ClientHumanInput.register();
        registerSendChat();
        registerLook();
        registerMove();
        registerKeyPress();
        registerInteract();
        registerSelectHotbarSlot();
        registerFly();
        registerInputLock();
    }

    /** The lock's state, in the shape every path here reports it. */
    static JsonObject lockStatus() {
        JsonObject json = new JsonObject();
        json.addProperty("locked", ClientInputLock.isLocked());
        json.addProperty("secondsRemaining", ClientInputLock.secondsRemaining());
        String why = ClientInputLock.reason();
        if (!why.isEmpty()) {
            json.addProperty("reason", why);
        }
        return json;
    }

    /**
     * Named keybindings a model may drive, mapped to the game's settings.
     *
     * <p>An allow-list, not a passthrough to arbitrary LWJGL key codes. Two reasons: raw key codes
     * are meaningless to a model and it would guess wrong, and an arbitrary keypress can hit
     * anything another mod has bound — including keys with irreversible effects that have nothing to
     * do with playing the game.
     */
    private static Map<String, KeyBinding> bindings() {
        Minecraft mc = Minecraft.getMinecraft();
        Map<String, KeyBinding> map = new LinkedHashMap<>();
        map.put("forward", mc.gameSettings.keyBindForward);
        map.put("back", mc.gameSettings.keyBindBack);
        map.put("left", mc.gameSettings.keyBindLeft);
        map.put("right", mc.gameSettings.keyBindRight);
        map.put("jump", mc.gameSettings.keyBindJump);
        map.put("sneak", mc.gameSettings.keyBindSneak);
        map.put("sprint", mc.gameSettings.keyBindSprint);
        map.put("attack", mc.gameSettings.keyBindAttack);
        map.put("use", mc.gameSettings.keyBindUseItem);
        map.put("drop", mc.gameSettings.keyBindDrop);
        // "inventory" was wired to keyBindPickBlock, which is middle-click, not E. A model asking to
        // open the inventory got a pick-block on whatever it happened to be looking at instead —
        // silently wrong rather than an error, and in creative that also rewrites the hotbar slot.
        map.put("inventory", mc.gameSettings.keyBindInventory);
        map.put("pickBlock", mc.gameSettings.keyBindPickBlock);
        map.put("swapHands", mc.gameSettings.keyBindSwapHands);
        return map;
    }

    /** The names {@link #bindings()} answers to, in the order the schemas list them. */
    private static final String[] KEY_NAMES = {
        "forward", "back", "left", "right", "jump", "sneak", "sprint",
        "attack", "use", "drop", "inventory", "pickBlock", "swapHands"};

    @Nullable
    private static KeyBinding binding(String name) {
        return bindings().get(name);
    }

    /**
     * Bindings the game reads as held state when it updates the player: movement, jump, sneak,
     * sprint. Every other binding is an action handled as a click.
     */
    private static final Set<String> STATE_KEYS = new HashSet<>(Arrays.asList(
        "forward", "back", "left", "right", "jump", "sneak", "sprint"));

    /**
     * How many ticks a combination's state keys go down ahead of its actions.
     *
     * <p>{@code Minecraft.runTick} handles clicks before it updates the player, and the player update
     * is where sneak and sprint are read and sent to the server. Pressed in the same tick, sneak and
     * use right-click as a player who is not sneaking yet. One tick of lead is enough for both the
     * client and the server's packet order to see the modifier first.
     */
    static int comboLeadTicks(List<String> keys) {
        boolean hasState = false;
        boolean hasAction = false;
        for (String key : keys) {
            if (STATE_KEYS.contains(key)) {
                hasState = true;
            }
            else {
                hasAction = true;
            }
        }
        return hasState && hasAction ? 1 : 0;
    }

    /**
     * Holds several named bindings as one combination. State keys lead by {@link #comboLeadTicks}
     * and are held until the actions release, so each action spends its whole hold modified.
     *
     * <p>Must run on the client thread. The future completes when the last key is released.
     */
    private static CompletableFuture<Void> holdTogether(List<String> keys, int ticks) {
        int lead = comboLeadTicks(keys);
        List<CompletableFuture<Void>> holds = new ArrayList<>(keys.size());
        for (String key : keys) {
            KeyBinding target = binding(key);
            if (target == null) {
                throw new IllegalArgumentException("Unknown key '" + key + "'");
            }
            holds.add(STATE_KEYS.contains(key)
                ? ClientInputScheduler.hold(target, 0, ticks + lead)
                : ClientInputScheduler.hold(target, lead, ticks));
        }
        return CompletableFuture.allOf(holds.toArray(new CompletableFuture[0]));
    }

    private static final int MAX_RAW_KEYS = 8;

    /**
     * client_key with 'raw': holds keyboard keys in LWJGL's own state (#83). Named bindings resolve to
     * the key or mouse button they are bound to now; 'rawKeys' are LWJGL key names, or MOUSE0 to MOUSE2.
     * Every key goes down together. A mouse button's code is negative, as in a keybinding.
     */
    private static ToolResult holdRaw(ToolContext context, Set<String> bindingNames, List<String> rawNames)
        throws Exception {
        if (bindingNames.isEmpty() && rawNames.isEmpty()) {
            return ToolResult.error("Name the keys to hold raw with 'rawKeys' (LWJGL names such as W or SPACE), "
                + "or with 'key'/'keys'.");
        }
        if (bindingNames.size() + rawNames.size() > MAX_RAW_KEYS) {
            return ToolResult.error("At most " + MAX_RAW_KEYS + " keys can be held raw at once.");
        }
        for (String name : bindingNames) {
            if (!Arrays.asList(KEY_NAMES).contains(name)) {
                return ToolResult.error("Unknown key '" + name + "'. Use one of: " + String.join(", ", KEY_NAMES)
                    + ", or name an LWJGL key in 'rawKeys'.");
            }
        }
        final Map<String, Integer> codes = new LinkedHashMap<>();
        for (String name : rawNames) {
            String upper = name.trim().toUpperCase(java.util.Locale.ROOT);
            Integer button = RawMouse.parseName(name);
            if (button != null) {
                if (button < 0) {
                    return ToolResult.error("'" + name + "' is not a mouse button. Use MOUSE0 (left), MOUSE1 "
                        + "(right) or MOUSE2 (middle).");
                }
                codes.put(upper, RawMouse.keyCodeOf(button));
                continue;
            }
            if (upper.startsWith("KEY_")) {
                upper = upper.substring(4);
            }
            int code = Keyboard.getKeyIndex(upper);
            if (code == Keyboard.KEY_NONE) {
                return ToolResult.error("'" + name + "' is not an LWJGL key name. Examples: W, A, S, D, SPACE, "
                    + "LSHIFT, LCONTROL, RETURN, UP, NUMPAD8, F, 1; or MOUSE0, MOUSE1, MOUSE2.");
            }
            codes.put(upper, code);
        }
        final int ticks = holdTicks(context);
        final Object tag = holdTag(context);
        final List<String> bindingList = new ArrayList<>(bindingNames);
        // Resolved first and refused as a plain tool error, so nothing goes down for half a combination.
        String refusal = context.onGameThread(new Callable<String>() {
            @Override
            public String call() {
                ClientStateTools.requireInWorld();
                for (String name : bindingList) {
                    int code = binding(name).getKeyCode();
                    if (code == 0 || code >= 256) {
                        return "'" + name + "' is bound to no key, so it cannot be held raw. Name the key in "
                            + "'rawKeys' instead.";
                    }
                    codes.put(name + "=" + (code < 0 ? "MOUSE" + RawMouse.buttonOf(code)
                        : Keyboard.getKeyName(code)), code);
                }
                for (int code : codes.values()) {
                    if (code < 0) {
                        String why = RawMouse.refusal(RawMouse.buttonOf(code));
                        if (why != null) {
                            return why;
                        }
                    }
                    else if (!RawKeyboard.available()) {
                        return "LWJGL's key state cannot be reached in this game, so raw holds are unavailable; "
                            + "the game log says why.";
                    }
                }
                return null;
            }
        });
        if (refusal != null) {
            return ToolResult.error(refusal);
        }
        CompletableFuture<Void> hold = context.onGameThread(new Callable<CompletableFuture<Void>>() {
            @Override
            public CompletableFuture<Void> call() {
                return ClientInputScheduler.tagged(tag, () -> {
                    List<CompletableFuture<Void>> holds = new ArrayList<>(codes.size());
                    for (int code : new LinkedHashSet<>(codes.values())) {
                        holds.add(ClientInputScheduler.holdRaw(code, 0, ticks));
                    }
                    return CompletableFuture.allOf(holds.toArray(new CompletableFuture[0]));
                });
            }
        });
        final Set<Integer> buttons = new LinkedHashSet<>();
        final Map<String, Integer> keyCodes = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : codes.entrySet()) {
            if (entry.getValue() < 0) {
                buttons.add(RawMouse.buttonOf(entry.getValue()));
            }
            else {
                keyCodes.put(entry.getKey(), entry.getValue());
            }
        }
        if (tag != null) {
            ToolResult open = openHold(context, "raw " + String.join(" + ", codes.keySet()), ticks);
            if (!buttons.isEmpty()) {
                open.getStructuredContent().add("mouse", rawMouseReports(context, buttons));
            }
            return open;
        }
        awaitHold(hold, ticks);
        if (!buttons.isEmpty()) {
            return rawMouseResult(context, codes.keySet(), keyCodes, buttons, ticks);
        }
        List<String> unseen = context.onGameThread(new Callable<List<String>>() {
            @Override
            public List<String> call() {
                List<String> missing = new ArrayList<>();
                for (Map.Entry<String, Integer> entry : codes.entrySet()) {
                    if (!RawKeyboard.seen(entry.getValue())) {
                        missing.add(entry.getKey());
                    }
                }
                return missing;
            }
        });
        String held = "Held raw " + String.join(" + ", codes.keySet()) + " for " + ticks + " tick(s), at the "
            + "LWJGL level; no keybinding was pressed. ";
        if (unseen.isEmpty()) {
            return ToolResult.text(held + "Keyboard.isKeyDown reported every key down, as a mod polling it sees.");
        }
        return ToolResult.text(held + "Keyboard.isKeyDown never reported " + String.join(", ", unseen)
            + " down; a one-tick hold can end before the first check, so hold it longer.");
    }

    /** The reply to a finished raw hold that had a mouse button in it. */
    private static ToolResult rawMouseResult(ToolContext context, Set<String> names,
                                             final Map<String, Integer> keyCodes, Set<Integer> buttons, int ticks)
        throws Exception {
        awaitRawRelease();
        JsonObject json = new JsonObject();
        json.addProperty("ticks", ticks);
        JsonArray reports = rawMouseReports(context, buttons);
        json.add("mouse", reports);
        if (!keyCodes.isEmpty()) {
            json.add("keysSeenHeld", context.onGameThread(new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    JsonObject seen = new JsonObject();
                    for (Map.Entry<String, Integer> entry : keyCodes.entrySet()) {
                        seen.addProperty(entry.getKey(), RawKeyboard.seen(entry.getValue()));
                    }
                    return seen;
                }
            }));
        }
        StringBuilder text = new StringBuilder("Held raw " + String.join(" + ", names) + " for up to " + ticks
            + " tick(s). A raw mouse button is a real click to the game, so a keybinding on it was pressed too.");
        for (int i = 0; i < reports.size(); i++) {
            text.append(' ').append(describeRawMouse(reports.get(i).getAsJsonObject()));
        }
        return ToolResult.text(text.toString()).withStructured(json);
    }

    private static JsonArray rawMouseReports(ToolContext context, final Set<Integer> buttons) throws Exception {
        return context.onGameThread(new Callable<JsonArray>() {
            @Override
            public JsonArray call() {
                JsonArray reports = new JsonArray();
                for (int button : buttons) {
                    reports.add(RawMouse.report(button));
                }
                return reports;
            }
        });
    }

    /** One raw button's report as a sentence. */
    private static String describeRawMouse(JsonObject report) {
        return report.get("button").getAsString()
            + (!report.get("pressDelivered").getAsBoolean() ? ": the game never read the press."
                : report.has("cancelledByMod") ? ": press delivered; a mod took it (cancelled MouseEvent)."
                : ": press delivered as a mouse event.")
            + (report.get("seenHeld").getAsBoolean() ? "" : " Mouse.isButtonDown never reported it held.")
            + (report.has("cutShort") ? " Let go early: " + report.get("cutShort").getAsString() + "." : "");
    }

    /**
     * Lets the tick after a raw button's hold finish, which is the one that delivers its release. Two,
     * because the first counted can be the one the hold ended in.
     */
    private static void awaitRawRelease() throws InterruptedException {
        ClientFrameClock.await(0, 2, 1000L);
    }

    /** client_key with listBindings: every registered binding id, its category and current key. */
    private static ToolResult listBindings(ToolContext context, @Nullable String filter) throws Exception {
        final String needle = filter == null ? null : filter.trim().toLowerCase(java.util.Locale.ROOT);
        JsonObject result = context.onGameThread(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonArray rows = new JsonArray();
                for (KeyBinding binding : Minecraft.getMinecraft().gameSettings.keyBindings) {
                    String id = binding.getKeyDescription();
                    String category = binding.getKeyCategory();
                    if (needle != null && !id.toLowerCase(java.util.Locale.ROOT).contains(needle)
                        && !category.toLowerCase(java.util.Locale.ROOT).contains(needle)) {
                        continue;
                    }
                    // [id, category, key]: rows, not objects, because a modded client has hundreds.
                    JsonArray row = new JsonArray();
                    row.add(id);
                    row.add(category);
                    row.add(binding.getDisplayName());
                    rows.add(row);
                }
                JsonObject json = new JsonObject();
                json.addProperty("columns", "id, category, key");
                json.addProperty("count", rows.size());
                json.add("bindings", rows);
                return json;
            }
        });
        return ToolResult.structured(result);
    }

    /**
     * client_key with 'bindings': presses registered bindings by id (#165), together with any named
     * 'keys'. The bindings count as actions, so state keys among 'keys' lead them by a tick.
     */
    private static ToolResult holdBindings(ToolContext context, final List<String> keys,
                                           final List<String> ids) throws Exception {
        if (keys.size() + ids.size() > MAX_RAW_KEYS) {
            return ToolResult.error("At most " + MAX_RAW_KEYS + " keys and bindings can be held at once.");
        }
        for (String name : keys) {
            if (!Arrays.asList(KEY_NAMES).contains(name)) {
                return ToolResult.error("Unknown key '" + name + "'. Use one of: "
                    + String.join(", ", KEY_NAMES) + ".");
            }
        }
        final int ticks = holdTicks(context);
        final Object tag = holdTag(context);
        final int lead = keys.isEmpty() ? 0 : comboLeadTicks(withAction(keys));
        final Map<String, KeyBinding> resolved = new LinkedHashMap<>();
        String refusal = context.onGameThread(new Callable<String>() {
            @Override
            public String call() {
                if (!KeyBindingPress.available()) {
                    return "This game's KeyBinding cannot be pressed directly; the game log says why.";
                }
                if (!keys.isEmpty()) {
                    ClientStateTools.requireInWorld();
                }
                List<String> known = new ArrayList<>();
                for (KeyBinding binding : Minecraft.getMinecraft().gameSettings.keyBindings) {
                    known.add(binding.getKeyDescription());
                }
                for (String id : ids) {
                    KeyBinding binding = KeyBindingPress.find(id);
                    if (binding == null) {
                        String closest = ArgumentNames.closest(id, known);
                        return "No keybinding '" + id + "' is registered"
                            + (closest == null ? "" : "; did you mean '" + closest + "'?")
                            + ". client_key with listBindings lists them.";
                    }
                    resolved.put(id, binding);
                }
                return null;
            }
        });
        if (refusal != null) {
            return ToolResult.error(refusal);
        }
        CompletableFuture<Void> hold = context.onGameThread(new Callable<CompletableFuture<Void>>() {
            @Override
            public CompletableFuture<Void> call() {
                return ClientInputScheduler.tagged(tag, () -> {
                    List<CompletableFuture<Void>> holds = new ArrayList<>();
                    if (!keys.isEmpty()) {
                        // Held one tick longer than asked when bindings lead in, so they spend their
                        // whole hold with the state keys down.
                        holds.add(holdTogether(keys, ticks + (lead > 0 && comboLeadTicks(keys) == 0 ? lead : 0)));
                    }
                    for (KeyBinding binding : resolved.values()) {
                        holds.add(ClientInputScheduler.holdDirect(binding, lead, ticks));
                    }
                    return CompletableFuture.allOf(holds.toArray(new CompletableFuture[0]));
                });
            }
        });
        if (tag != null) {
            return openHold(context, String.join(" + ", ids) + (keys.isEmpty() ? ""
                : " with '" + String.join("' + '", keys) + "'"), ticks);
        }
        awaitHold(hold, ticks + lead + 1);
        JsonObject result = context.onGameThread(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject json = new JsonObject();
                JsonArray consumed = new JsonArray();
                JsonArray unread = new JsonArray();
                for (Map.Entry<String, KeyBinding> entry : resolved.entrySet()) {
                    int left = KeyBindingPress.unconsumed(entry.getValue());
                    (left == 0 ? consumed : unread).add(entry.getKey());
                    if (left > 0) {
                        // A press nobody read would fire whenever something next asks isPressed(),
                        // long after this call. Cleared, as a released real key's would be by then.
                        while (entry.getValue().isPressed()) {
                            // Drains the counter.
                        }
                    }
                }
                json.add("pressedRead", consumed);
                json.add("pressedUnread", unread);
                json.addProperty("ticks", ticks);
                return json;
            }
        });
        String text = "Held " + String.join(" + ", ids) + (keys.isEmpty() ? "" : " with '"
            + String.join("' + '", keys) + "'") + " for " + ticks + " tick(s), posting Forge's KeyInputEvent "
            + "for each press as a real key does.";
        result.addProperty("keyInputEvent", true);
        if (result.getAsJsonArray("pressedUnread").size() > 0) {
            text += " Nothing called isPressed() on " + result.getAsJsonArray("pressedUnread")
                + " during the hold; a binding read only with isKeyDown(), or only in another "
                + "context (a GUI binding with no screen open, say), does not show here.";
        }
        return ToolResult.text(text).withStructured(result);
    }

    /** {@code keys} plus a placeholder action, to ask whether its state keys must lead. */
    private static List<String> withAction(List<String> keys) {
        List<String> combined = new ArrayList<>(keys);
        combined.add("use");
        return combined;
    }

    /**
     * Blocks until a scheduled hold releases.
     *
     * <p>The wait budget is the requested duration plus two seconds of slack: the client thread runs
     * at 20 ticks per second when healthy, but a chunk load or a GC pause makes ticks arbitrarily
     * long, and failing a tool because the game hitched would be wrong. The slack is bounded so a
     * genuinely stalled client still returns an error rather than holding an HTTP worker forever.
     */
    /**
     * The tag on holds a {@code hold: true} call leaves down (#171), so {@code release: true} lets go
     * of those and never of a hold another call is still waiting on.
     */
    private static final Object OPEN_HOLD = new Object();

    /** {@link #OPEN_HOLD} for a {@code hold: true} call, else null. */
    @Nullable
    private static Object holdTag(ToolContext context) {
        return context.getBoolean("hold", false) ? OPEN_HOLD : null;
    }

    /**
     * Ticks to hold for. An open hold defaults to the longest allowed, since its point is to stay
     * down until released; the cap is what stops a crashed agent leaving a key stuck.
     */
    private static int holdTicks(ToolContext context) {
        int max = McmcpConfig.getMaxInputTicks();
        return context.getBoundedInt("ticks", context.getBoolean("hold", false) ? max : 1, 1, max);
    }

    /**
     * The reply to a {@code hold: true} call, which returns as soon as the keys are down. Calls made
     * to this instance run one after another, so a hold that waited for its own release could never
     * be observed: the barrier a held shield projects was gone by the time a screenshot ran.
     */
    private static ToolResult openHold(ToolContext context, String what, int ticks) throws Exception {
        // One tick, so the first observation sees the keys already acted on.
        ClientFrameClock.await(0, 1, 1000L);
        int held = context.onGameThread(() -> ClientInputScheduler.countTagged(OPEN_HOLD));
        JsonObject json = new JsonObject();
        json.addProperty("holding", true);
        json.addProperty("ticks", ticks);
        json.addProperty("heldKeys", held);
        return ToolResult.text("Holding " + what + " for up to " + ticks + " tick(s), "
            + String.format(Locale.ROOT, "%.1f", ticks / 20.0D) + " s. Observe now; client_key "
            + "{release: true} lets go sooner.").withStructured(json);
    }

    private static void awaitHold(CompletableFuture<Void> future, int ticks) throws Exception {
        future.get(ticks * 50L + 2000L, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // Chat and commands
    // ------------------------------------------------------------------

    /**
     * Sends chat or a command as the player.
     *
     * <p>The client-side counterpart to {@code server_run_command}, and the one that works without
     * any server-side install. It reproduces {@code GuiScreen.sendChatMessage} step for step — the
     * Forge {@code ClientChatEvent}, the sent-message history, the client command handler, and only
     * then the packet — so a command runs at the player's own permission level on whatever server
     * they are on, and nothing here can elevate that.
     *
     * <p>{@code EntityPlayerSP.sendChatMessage} on its own is <em>not</em> that path, and using it was
     * a bug: it does nothing but send the packet. Client-side commands — anything registered with
     * Forge's {@code ClientCommandHandler}, such as MalisisCore's {@code /malisis} — never ran. They
     * went to the server instead and came back as "Unknown command", which reads exactly like the mod
     * having failed to register its command. Mods that rewrite or cancel chat through
     * {@code ClientChatEvent} were bypassed for the same reason.
     *
     * <p>Output does not come back in the tool result: the server replies asynchronously into the
     * chat window, and there is no request/response pairing to hook. Read it with
     * {@code client_read_chat} afterwards. A command handled on the client produces no server reply at
     * all, which is why the result reports which of the two happened.
     */
    private static void registerSendChat() {
        McpRegistry.registerTool(McpTool.named("client_send_chat")
            .title("Send chat or command")
            .description("Send a chat message or run a command as the player, exactly as if typed into "
                + "the chat box. Prefix with '/' to run a command; it executes at the player's own "
                + "permission level on whatever server they are connected to.\n\n"
                + "The reply is not returned here — the server answers asynchronously into the chat "
                + "window. Call client_read_chat afterwards to read it.")
            .schema(JsonSchema.object()
                .string("message", "The message or command to send. Maximum 256 characters, which is "
                    + "the vanilla chat limit.")
                .required("message")
                .build())
            .clientOnly()
            .handler(context -> {
                final String message = context.requireString("message");
                final boolean isCommand = message.startsWith("/");
                String refusal = chatRefusal(message);
                if (refusal != null) {
                    return ToolResult.error(refusal);
                }

                Boolean handledOnClient = context.onGameThread(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return sendAsPlayer(message);
                    }
                });

                boolean clientSide = Boolean.TRUE.equals(handledOnClient);
                JsonObject json = new JsonObject();
                json.addProperty("message", message);
                json.addProperty("isCommand", isCommand);
                json.addProperty("handledOnClient", clientSide);
                return ToolResult.text((isCommand ? "Command sent: " : "Message sent: ") + message
                    + (clientSide
                        ? "\nHandled on the client, so no server reply will arrive. Any output went "
                            + "straight to the chat window; read it with client_read_chat."
                        : "\nUse client_read_chat to see the response."))
                    .withStructured(json);
            })
            .build());
    }

    /**
     * Why MCMCP's own config refuses to send {@code message}, or null when it may be sent. Checked
     * per call, so a config reload applies at once.
     */
    static String chatRefusal(String message) {
        boolean isCommand = message.startsWith("/");
        if (!McmcpConfig.isAllowChat()) {
            return "Chat is disabled by permissions.allowChat in the MCMCP config.";
        }
        if (isCommand && !McmcpConfig.isAllowCommands()) {
            return "Command execution is disabled by permissions.allowCommands in the MCMCP config.";
        }
        if (isCommand && McmcpConfig.isCommandBlocked(message)) {
            return "That command is on the blocked list in permissions.blockedCommands.";
        }
        if (message.length() > 256) {
            return "Chat messages are limited to 256 characters; that one is " + message.length()
                + ". Longer messages are rejected by the server, not truncated."
                + (isCommand ? " Run a longer command with client_command_block_run." : "");
        }
        if (chatHidden() && !(isCommand && isClientCommand(message))) {
            return CHAT_HIDDEN;
        }
        return null;
    }

    /**
     * Why nothing is sent while chat visibility is hidden (#181). The server, not the client, does the
     * refusing: {@code NetHandlerPlayServer.processChatMessage} drops every chat packet, commands
     * included, from a player who reported HIDDEN, and answers with a "cannot send" line that its own
     * {@code sendPacket} then drops for the same reason. So the command vanished without a trace and
     * the tools reported 'no_reply' or 'ok' for something that never ran.
     */
    static final String CHAT_HIDDEN = "Chat visibility is hidden, so the server drops every chat "
        + "message and command this player sends, and its replies too. Nothing was sent. Set "
        + "client_options {set: {chat_visibility: \"shown\"}} (or \"commands\"); to keep chat out of "
        + "screenshots, set chat_opacity to 0 instead, or take the shot with 'from', which hides it.";

    /**
     * Whether the player's chat visibility is hidden. One enum field the client thread writes when an
     * option changes; read here from a worker, where a stale read costs one call at most.
     */
    static boolean chatHidden() {
        GameSettings settings = Minecraft.getMinecraft().gameSettings;
        return settings != null && settings.chatVisibility == EntityPlayer.EnumChatVisibility.HIDDEN;
    }

    /**
     * Whether {@code command} names a command registered with Forge's client command handler. Those run
     * on the client and never reach the server, so hidden chat does not stop them.
     */
    private static boolean isClientCommand(String command) {
        String body = command.substring(1).trim();
        int space = body.indexOf(' ');
        String name = (space < 0 ? body : body.substring(0, space)).toLowerCase(Locale.ROOT);
        return !name.isEmpty() && ClientCommandHandler.instance.getCommands().containsKey(name);
    }

    /**
     * Sends {@code message} as if typed into the chat box. Client thread only.
     *
     * @return true when nothing went to the server: a mod cancelled it, or a client-side command
     *         handled it
     */
    static boolean sendAsPlayer(String message) {
        Minecraft mc = ClientStateTools.requireInWorld();
        // Mirrors GuiScreen.sendChatMessage(msg, true), which is what pressing Enter in the chat box
        // runs. Each step matters: the event lets mods rewrite or cancel the message, the history
        // makes it reachable with the up arrow, and the client command handler is the only place a
        // client-side command ever runs.
        String outgoing = ForgeEventFactory.onClientSendMessage(message);
        if (outgoing.isEmpty()) {
            return true;
        }
        mc.ingameGUI.getChatGUI().addToSentMessages(outgoing);
        if (ClientCommandHandler.instance.executeCommand(mc.player, outgoing) != 0) {
            return true;
        }
        mc.player.sendChatMessage(outgoing);
        return false;
    }

    // ------------------------------------------------------------------
    // Camera
    // ------------------------------------------------------------------

    /**
     * What {@code client_look} lets the game do before reading the rotation back: two frames, because
     * the mouse turns the camera per frame, and one tick, because a mount clamps its rider and a
     * server corrects a player per tick. Measured against a live client at 120 frames a second this
     * is about 40ms; the fixed 100ms sleep it replaced waited longer than that and, on a client
     * drawing eight frames a second, could still have returned before one of them.
     */
    private static final int LOOK_SETTLE_FRAMES = 2;
    private static final int LOOK_SETTLE_TICKS = 1;

    /** Longest the settle is waited for. Past it the game is hitching, and the read goes ahead. */
    private static final long LOOK_SETTLE_TIMEOUT_MILLIS = 500L;

    /**
     * How far the camera may be from where it was put and still count as having stayed there. Wide
     * enough to ignore float noise, and far narrower than anything that changes what is on screen.
     */
    private static final float LOOK_HELD_TOLERANCE_DEGREES = 1.0F;

    private static void registerLook() {
        McpRegistry.registerTool(McpTool.named("client_look")
            .title("Look")
            .description("Turn the player's camera. Set yaw and pitch directly, turn by a relative "
                + "amount, or aim at a world position — which is usually what you want, since it "
                + "computes the angles for you.\n\n"
                + "Yaw is degrees clockwise from south: 0 faces south (+Z), 90 faces west (-X), 180 "
                + "faces north (-Z), 270 faces east (+X). Pitch is degrees down from horizontal, from "
                + "-90 (straight up) to 90 (straight down).\n\n"
                + "The reply is the rotation read back a moment after the turn, with yaw as "
                + "-180 to 180, and is an error if something turned the camera away again.")
            .schema(JsonSchema.object()
                .number("yaw", "Absolute yaw in degrees.")
                .number("pitch", "Absolute pitch in degrees, -90 to 90.", -90.0D, 90.0D)
                .number("deltaYaw", "Turn right by this many degrees, relative to the current facing.")
                .number("deltaPitch", "Tilt down by this many degrees, relative to the current facing.")
                .number("lookAtX", "Aim at this world X coordinate.")
                .number("lookAtY", "Aim at this world Y coordinate.")
                .number("lookAtZ", "Aim at this world Z coordinate.")
                .build())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                final float[] applied = context.onGameThread(new Callable<float[]>() {
                    @Override
                    public float[] call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        float yaw = mc.player.rotationYaw;
                        float pitch = mc.player.rotationPitch;

                        if (context.has("lookAtX") && context.has("lookAtY") && context.has("lookAtZ")) {
                            // Eye position, not feet: aiming from the player's origin points the
                            // camera roughly 1.6 blocks too low, which for a nearby target is the
                            // difference between hitting it and hitting the ground.
                            double dx = context.requireDouble("lookAtX") - mc.player.posX;
                            double dy = context.requireDouble("lookAtY")
                                - (mc.player.posY + mc.player.getEyeHeight());
                            double dz = context.requireDouble("lookAtZ") - mc.player.posZ;
                            double horizontal = Math.sqrt(dx * dx + dz * dz);
                            yaw = (float) (Math.toDegrees(Math.atan2(-dx, dz)));
                            pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
                        }
                        else {
                            if (context.has("yaw")) {
                                yaw = (float) context.requireDouble("yaw");
                            }
                            if (context.has("pitch")) {
                                pitch = (float) context.requireDouble("pitch");
                            }
                            if (context.has("deltaYaw")) {
                                yaw += (float) context.requireDouble("deltaYaw");
                            }
                            if (context.has("deltaPitch")) {
                                pitch += (float) context.requireDouble("deltaPitch");
                            }
                        }

                        // The server rejects a pitch outside [-90, 90] outright, and an unwrapped yaw
                        // accumulates without bound across repeated relative turns.
                        pitch = Math.max(-90.0F, Math.min(90.0F, pitch));
                        yaw = MathHelper.wrapDegrees(yaw);

                        mc.player.rotationYaw = yaw;
                        mc.player.rotationPitch = pitch;
                        // Setting the previous rotation too suppresses the interpolated camera swing
                        // that would otherwise be rendered between the old and new angles.
                        mc.player.prevRotationYaw = yaw;
                        mc.player.prevRotationPitch = pitch;
                        mc.player.rotationYawHead = yaw;
                        return new float[]{yaw, pitch};
                    }
                });

                // Read it back after the game has had a few frames with it, and report that —
                // not what was written. Writing the rotation always succeeds; what goes wrong is
                // that something else turns the camera on the very next frame, and the reply used
                // to echo the requested angles regardless. Seen against a live client: mouse
                // movement reaching the window drove the pitch into its 90 degree clamp and spun the
                // yaw every frame, client_look answered "pitch 6.39" each time it was asked, and five
                // screenshots of the ground were taken before anybody thought to doubt it.
                //
                // On the worker, not the client thread, for the reason client_wait gives: a
                // scheduled task that waits stops the frames being waited for.
                final long settleStart = System.currentTimeMillis();
                ClientFrameClock.await(LOOK_SETTLE_FRAMES, LOOK_SETTLE_TICKS,
                    LOOK_SETTLE_TIMEOUT_MILLIS);
                final long settledAfter = System.currentTimeMillis() - settleStart;

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        float yaw = MathHelper.wrapDegrees(mc.player.rotationYaw);
                        float pitch = mc.player.rotationPitch;

                        JsonObject json = new JsonObject();
                        json.addProperty("yaw", Math.round(yaw * 100.0D) / 100.0D);
                        json.addProperty("pitch", Math.round(pitch * 100.0D) / 100.0D);
                        json.add("lookingAt", ClientStateTools.freshLookTarget(mc));

                        float yawDrift = Math.abs(MathHelper
                            .wrapDegrees(yaw - applied[0]));
                        float pitchDrift = Math.abs(pitch - applied[1]);
                        if (yawDrift > LOOK_HELD_TOLERANCE_DEGREES
                            || pitchDrift > LOOK_HELD_TOLERANCE_DEGREES) {
                            json.addProperty("held", false);
                            json.addProperty("riding", mc.player.isRiding());
                            json.addProperty("windowFocused",
                                WindowFocus.isFocused());
                            json.addProperty("inputLocked", ClientInputLock.isLocked());
                        }
                        return json;
                    }
                });

                if (result.has("held")) {
                    return ToolResult.error("The camera did not stay where it was put. client_look "
                        + "set yaw " + Math.round(applied[0] * 100.0D) / 100.0D + ", pitch "
                        + Math.round(applied[1] * 100.0D) / 100.0D + "; " + settledAfter
                        + "ms later the player is at yaw " + result.get("yaw").getAsDouble()
                        + ", pitch " + result.get("pitch").getAsDouble() + " (windowFocused="
                        + result.get("windowFocused").getAsBoolean() + ", inputLocked="
                        + result.get("inputLocked").getAsBoolean() + "). A screenshot taken now "
                        + "shows that view, not the one asked for. "
                        + (result.get("riding").getAsBoolean()
                            ? "The player is riding something, and a vehicle or mount limits how far "
                                + "its rider can turn — a boat allows 105 degrees either side of its "
                                + "own heading. Turn the vehicle, or dismount with client_key sneak."
                            : result.get("inputLocked").getAsBoolean()
                            ? "The input lock is held, so this is not the mouse: something in the "
                                + "game is setting the rotation, most likely the server correcting "
                                + "the player."
                            : !result.get("windowFocused").getAsBoolean()
                            ? "The game window is not focused. Call client_view with "
                                + "pauseOnLostFocus=false and grabInputFocus=true, then client_look "
                                + "again. If a teleport was just issued, it may also have landed "
                                + "after this turn and reset the camera: server_teleport_player "
                                + "waits for the client to accept it, /tp does not."
                            : "Something is turning the camera between frames: usually mouse "
                                + "movement reaching this window, or a teleport issued just before "
                                + "that landed after this turn (server_teleport_player waits for it; "
                                + "/tp does not). For the mouse, take client_input_lock, which keeps "
                                + "it out, then call client_look again."));
                }
                return ToolResult.structured(result);
            })
            .build());
    }

    // ------------------------------------------------------------------
    // Movement
    // ------------------------------------------------------------------

    private static void registerMove() {
        McpRegistry.registerTool(McpTool.named("client_move")
            .title("Move")
            .description("Walk the player by holding a movement key for a number of ticks (20 ticks = "
                + "1 second). Direction is relative to where the camera is facing — use client_look "
                + "first to aim, then move forward.\n\n"
                + "Returns once the input has been applied, with the distance actually travelled. That "
                + "distance can be zero if something was in the way; check it rather than assuming the "
                + "player moved.")
            .schema(JsonSchema.object()
                .enumeration("direction", "Which way to walk, relative to the camera.",
                    "forward", "back", "left", "right")
                .integer("ticks", "How long to hold the key, in ticks. 20 ticks is one second, which "
                    + "is roughly 4.3 blocks of sprinting or 2.2 blocks of walking.", 1, 1200)
                .bool("sprint", "Hold sprint at the same time. Consumes hunger.")
                .bool("jump", "Jump once at the start of the movement, for climbing a single block.")
                .bool("sneak", "Hold sneak, which prevents walking off edges.")
                .required("direction", "ticks")
                .build())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                final String direction = context.requireString("direction");
                final int ticks = context.getBoundedInt("ticks", 20, 1, McmcpConfig.getMaxInputTicks());
                final boolean sprint = context.getBoolean("sprint", false);
                final boolean jump = context.getBoolean("jump", false);
                final boolean sneak = context.getBoolean("sneak", false);

                final JsonObject before = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        return GameJson.vec(mc.player.posX, mc.player.posY, mc.player.posZ);
                    }
                });

                CompletableFuture<Void> hold = context.onGameThread(new Callable<CompletableFuture<Void>>() {
                    @Override
                    public CompletableFuture<Void> call() {
                        KeyBinding movement = binding(direction);
                        if (movement == null) {
                            throw new IllegalArgumentException("Unknown direction '" + direction + "'");
                        }
                        if (sprint) {
                            ClientInputScheduler.hold(binding("sprint"), ticks);
                        }
                        if (sneak) {
                            ClientInputScheduler.hold(binding("sneak"), ticks);
                        }
                        if (jump) {
                            // One tick is enough: the jump binding is edge-triggered, and holding it
                            // longer just means jumping again on landing.
                            ClientInputScheduler.hold(binding("jump"), 1);
                        }
                        return ClientInputScheduler.hold(movement, ticks);
                    }
                });

                awaitHold(hold, ticks);

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        JsonObject after = GameJson.vec(mc.player.posX, mc.player.posY, mc.player.posZ);
                        double dx = after.get("x").getAsDouble() - before.get("x").getAsDouble();
                        double dy = after.get("y").getAsDouble() - before.get("y").getAsDouble();
                        double dz = after.get("z").getAsDouble() - before.get("z").getAsDouble();

                        JsonObject json = new JsonObject();
                        json.addProperty("direction", direction);
                        json.addProperty("ticks", ticks);
                        json.add("from", before);
                        json.add("to", after);
                        json.addProperty("distanceMoved",
                            Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz) * 100.0D) / 100.0D);
                        json.addProperty("onGround", mc.player.onGround);
                        json.add("lookingAt", ClientStateTools.freshLookTarget(mc));
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    private static void registerKeyPress() {
        McpRegistry.registerTool(McpTool.named("client_key")
            .title("Press a key")
            .description("Hold the game's named keybindings down for a number of ticks. This is "
                + "the general-purpose input tool; client_move and client_interact are more convenient "
                + "wrappers over the common cases.\n\n"
                + "Pass 'keys' to press a combination, such as sneak + use or sprint + jump + forward. "
                + "Movement, jump, sneak and sprint go down one tick before any action key, so the "
                + "action happens with them already in effect.\n\n"
                + "Only the named bindings listed in the schema can be driven, unless 'raw' is set.\n\n"
                + "'raw' holds keyboard keys where LWJGL reports them (Keyboard.isKeyDown) and presses no "
                + "keybinding: for mods that read the keyboard themselves, such as Immersive Vehicles' "
                + "driving controls, which never see a keybinding hold. Named keys map to the key they are "
                + "bound to; 'rawKeys' names any other key, or a mouse button (MOUSE0 left, MOUSE1 right, "
                + "MOUSE2 middle), which clicks in the world as client_interact raw does.\n\n"
                + "'bindings' presses any registered keybinding by its id, a mod's included (such as "
                + "key.jei.showRecipe): the binding itself goes down, whatever key it is bound to or "
                + "whether it is bound at all, so both isKeyDown and isPressed see it, and nothing "
                + "sharing its key is pressed. Each press of a binding or a named key also posts Forge's "
                + "KeyInputEvent, with Keyboard.getEventKey() its key, as a real press does, so a mod that "
                + "opens its screen from that event opens it. 'listBindings' lists the ids with their "
                + "category and current key.")
            .schema(JsonSchema.object()
                .enumeration("key", "Which keybinding to press.", KEY_NAMES)
                .array("keys", "Several keybindings to hold together, instead of 'key'.",
                    JsonSchema.enumItems(KEY_NAMES))
                .array("bindings", "Registered keybinding ids to press, such as "
                    + "key.ldic.hotbar_toggle; held with any 'keys'. At most " + MAX_RAW_KEYS + ".",
                    Json.obj("type", "string"))
                .bool("listBindings", "List every registered keybinding id instead of pressing.")
                .string("filter", "With listBindings: only ids or categories containing this text.")
                .integer("ticks", "How long to hold them, in ticks (20 per second).", 1, 1200)
                .bool("raw", "Hold the keys at the LWJGL level instead of pressing keybindings.")
                .array("rawKeys", "LWJGL key names to hold raw, such as W, SPACE, LSHIFT, NUMPAD8 or F, or "
                    + "MOUSE0-MOUSE2; implies raw. At most " + MAX_RAW_KEYS + ".", Json.obj("type", "string"))
                .bool("hold", "Press and return at once, leaving the keys down so other calls can observe "
                    + "the game while they are held. They let go after 'ticks' (default and most: the "
                    + "config's maxInputTicks), at client_key release, or on leaving the world.")
                .bool("release", "Let go of every key an earlier 'hold' call left down. Takes no other "
                    + "argument.")
                .build())
            .clientOnly()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }
                if (context.getBoolean("release", false)) {
                    int released = context.onGameThread(() -> ClientInputScheduler.releaseTagged(OPEN_HOLD));
                    JsonObject json = new JsonObject();
                    json.addProperty("released", released);
                    return ToolResult.text(released == 0 ? "No key was left held by a 'hold' call."
                        : "Released " + released + " held key(s).").withStructured(json);
                }

                // Both spellings are merged rather than one rejected: a model that sends key and keys
                // together means all of them.
                Set<String> requested = new LinkedHashSet<>();
                String single = context.getString("key", null);
                if (single != null) {
                    requested.add(single);
                }
                requested.addAll(Json.getStringList(context.getArguments(), "keys"));
                if (context.getBoolean("listBindings", false)) {
                    return listBindings(context, context.getString("filter", null));
                }
                List<String> rawNames = Json.getStringList(context.getArguments(), "rawKeys");
                if (context.getBoolean("raw", false) || !rawNames.isEmpty()) {
                    return holdRaw(context, requested, rawNames);
                }
                final List<String> bindingIds = new ArrayList<>(
                    new LinkedHashSet<>(Json.getStringList(context.getArguments(), "bindings")));
                if (!bindingIds.isEmpty()) {
                    return holdBindings(context, new ArrayList<>(requested), bindingIds);
                }
                if (requested.isEmpty()) {
                    return ToolResult.error("Name a keybinding with 'key', or several with 'keys', or "
                        + "a registered binding id with 'bindings' (listBindings lists them).");
                }
                // Checked before anything is pressed, so a bad name in a combination cannot leave
                // the valid half of it held with nobody waiting on the release.
                for (String name : requested) {
                    if (!Arrays.asList(KEY_NAMES).contains(name)) {
                        return ToolResult.error("Unknown key '" + name + "'. Use one of: "
                            + String.join(", ", KEY_NAMES) + ".");
                    }
                }
                final List<String> keys = new ArrayList<>(requested);
                final int ticks = holdTicks(context);
                final Object tag = holdTag(context);

                CompletableFuture<Void> hold = context.onGameThread(new Callable<CompletableFuture<Void>>() {
                    @Override
                    public CompletableFuture<Void> call() {
                        ClientStateTools.requireInWorld();
                        return ClientInputScheduler.tagged(tag, () -> holdTogether(keys, ticks));
                    }
                });

                if (tag != null) {
                    return openHold(context, "'" + String.join("' + '", keys) + "'", ticks);
                }
                awaitHold(hold, ticks + comboLeadTicks(keys));
                // Same focus gate client_interact explains: only continuous attack is affected, so
                // only attack is worth warning about. Everything else applies regardless.
                boolean unfocusedAttack = keys.contains("attack")
                    && !context.onGameThread(new Callable<Boolean>() {
                        @Override
                        public Boolean call() {
                            return Minecraft.getMinecraft().inGameHasFocus;
                        }
                    });
                return ToolResult.text("Held '" + String.join("' + '", keys) + "' for " + ticks + " tick(s)."
                    + (unfocusedAttack
                        ? " The game does not have input focus, so this did nothing beyond the first"
                            + " click — call client_view with grabInputFocus true first."
                        : ""));
            })
            .build());
    }

    private static void registerInteract() {
        McpRegistry.registerTool(McpTool.named("client_interact")
            .title("Attack or use")
            .description("Attack (left click) or use (right click) whatever the crosshair is pointing "
                + "at. Check client_looking_at first — this acts on the current target, and the "
                + "player's reach is about 4.5 blocks in survival.\n\n"
                + "Breaking a block takes many ticks of held attack and depends on the tool held; hold "
                + "for longer and re-check rather than expecting one call to finish the job.\n\n"
                + "Held attack additionally needs the game to have input focus, which an unattended "
                + "client does not have. Without it the input is applied and nothing happens; the "
                + "reply flags that rather than leaving you to conclude the block is unbreakable. "
                + "Fix it with client_view grabInputFocus, or client_gui_close.\n\n"
                + "'raw' presses the mouse button itself, for mods that read the mouse and ignore the "
                + "keybinding; the reply's 'raw' says whether the game read the press and it was seen held.")
            .schema(JsonSchema.object()
                .enumeration("action", "'attack' is left click: hit an entity, or mine a block. "
                    + "'use' is right click: place a block, open a container, use an item.",
                    "attack", "use")
                .integer("ticks", "How long to hold the button. One tick is a single click; longer "
                    + "holds mine continuously.", 1, 1200)
                .bool("sneak", "Sneak while clicking. With 'use', this places a block or uses the "
                    + "held item against a block that would otherwise open or activate.")
                .bool("raw", "Press the real mouse button, not just the keybinding. Default false.")
                .required("action")
                .build())
            .clientOnly()
            .destructive()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                final String action = context.requireString("action");
                final int ticks = context.getBoundedInt("ticks", 1, 1, McmcpConfig.getMaxInputTicks());
                final boolean sneak = context.getBoolean("sneak", false);
                final String keyName = "attack".equals(action) ? "attack" : "use";
                final boolean raw = context.getBoolean("raw", false);
                final int[] rawCode = new int[1];
                if (raw) {
                    String refusal = context.onGameThread(new Callable<String>() {
                        @Override
                        public String call() {
                            ClientStateTools.requireInWorld();
                            rawCode[0] = binding(keyName).getKeyCode();
                            if (rawCode[0] >= 0) {
                                return "'" + keyName + "' is not bound to a mouse button, so there is no button to "
                                    + "press raw. Nothing was pressed. client_key rawKeys MOUSE0 or MOUSE1 presses "
                                    + "one anyway.";
                            }
                            return RawMouse.refusal(RawMouse.buttonOf(rawCode[0]));
                        }
                    });
                    if (refusal != null) {
                        return ToolResult.error(refusal);
                    }
                }

                final JsonObject targetBefore = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        // Brief, and this is the call where it counts most: client_interact reports
                        // a target on both sides of the action, so the full form was paid for twice
                        // in one reply. "Did what I was aiming at change" is answered by the id and
                        // the position, which is all either half of the comparison needs.
                        return GameJson.rayTraceBrief(mc.world, mc.objectMouseOver);
                    }
                });

                final List<String> keys = sneak ? Arrays.asList("sneak", keyName) : Arrays.asList(keyName);
                CompletableFuture<Void> hold = context.onGameThread(new Callable<CompletableFuture<Void>>() {
                    @Override
                    public CompletableFuture<Void> call() {
                        if (!raw) {
                            return holdTogether(keys, ticks);
                        }
                        int lead = comboLeadTicks(keys);
                        // Down until the tick that delivers the button's release, one after its hold.
                        CompletableFuture<Void> modifier = sneak
                            ? ClientInputScheduler.hold(binding("sneak"), 0, ticks + lead + 1)
                            : CompletableFuture.<Void>completedFuture(null);
                        return CompletableFuture.allOf(modifier,
                            ClientInputScheduler.holdRaw(rawCode[0], lead, ticks));
                    }
                });

                awaitHold(hold, ticks + comboLeadTicks(keys) + 1);
                if (raw) {
                    awaitRawRelease();
                }

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        JsonObject json = new JsonObject();
                        json.addProperty("action", action);
                        json.addProperty("ticks", ticks);
                        if (sneak) {
                            json.addProperty("sneak", true);
                        }
                        if (raw) {
                            json.add("raw", RawMouse.report(RawMouse.buttonOf(rawCode[0])));
                        }
                        json.add("targetBefore", targetBefore);
                        json.add("targetAfter", ClientStateTools.freshLookTarget(mc));
                        json.add("mainHand", GameJson.itemStack(mc.player.getHeldItemMainhand()));
                        // Minecraft routes continuous left-click through a path gated on
                        // inGameHasFocus, so a held attack without focus is a no-op that reports
                        // success. Say so, or the only symptom is a block that never breaks.
                        if ("attack".equals(action) && !mc.inGameHasFocus) {
                            json.addProperty("inGameFocus", false);
                            json.addProperty("warning", "The game does not have input focus, so held "
                                + "attack did nothing beyond the first click. Call client_view with "
                                + "grabInputFocus true, then attack again.");
                        }
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * Takes the human's keyboard and mouse out of the game while a model drives it.
     *
     * <p>Registered here rather than in a file of its own because it is the same subject as the rest
     * of this class from the model's side — one of these tools drives input, and this one decides
     * whether anything else is driving it at the same time.
     *
     * <p>Gated on {@code allowPlayerControl}. Somebody who turned off a model's ability to move
     * their player has certainly not agreed to it taking their mouse, and a second permission for
     * that would be a second thing to get wrong.
     *
     * <p>Not marked destructive: it changes nothing in the world and undoes itself. It is also not
     * idempotent — calling it again while locked extends the lock, which is the point.
     */
    private static void registerInputLock() {
        McpRegistry.registerTool(McpTool.named("client_input_lock")
            .title("Lock or unlock the player's own input")
            .description("Hold the human's keyboard and mouse out of the game so they cannot disturb "
                + "what you are doing. Use this before a sequence where a stray mouse movement would "
                + "break the plan — aiming at a block and then mining it, lining up a jump, reading "
                + "the crosshair target and acting on it — and unlock as soon as it is done.\n\n"
                + "While locked, nothing the person at the keyboard does reaches the game: no camera "
                + "movement, no clicks, no keys, no pause menu. Your own input tools are unaffected.\n\n"
                + "They can always take it back by pressing Escape twice, and it expires on its own, "
                + "so it is not a promise that you keep control — check 'locked' in the result of a "
                + "later call rather than assuming. Nothing tells you when a human releases it.\n\n"
                + "Lock for as little as the task needs. Somebody is sitting there unable to use their "
                + "computer, and a lock left on after you finish reads as a crash.\n\n"
                + "Other agents may be driving this client too. op 'status' says whether it is locked, by "
                + "whom ('yours' when by you) and for how long; op 'wait' waits until it is free. "
                + "exclusive: true makes the client's other input tools refuse other agents with a "
                + "'busy' error until your lock ends; another agent's lock or release is refused too, "
                + "unless it passes force: true. An exclusive lock returns a 'token': a script of yours on "
                + "another connection calls op 'join' with it once and is then let through like you.")
            .schema(JsonSchema.object()
                .enumeration("op", "'set' (default) takes or gives back the lock as 'locked' says; "
                    + "'status' only reports; 'wait' waits for it to be free; 'join' enters another "
                    + "connection's exclusive lock with its token.", "set", "status", "wait", "join")
                .string("token", "join: the token the exclusive lock's holder was given.")
                .bool("locked", "set: true to take the keyboard and mouse, false to give them back.")
                .bool("exclusive", "set: other agents' input calls are refused while you hold it. "
                    + "Default false.")
                .bool("force", "set: take or release a lock another agent holds exclusively. Only for a "
                    + "lock you know is abandoned.")
                .integer("waitSeconds", "wait: the longest to wait. Default 60.", 1, 600)
                .integer("seconds", "How long to hold them for, in seconds. Locking again before this "
                    + "runs out extends it. Ignored when releasing.", 1, 7200)
                .string("reason", "A short phrase shown on screen, so the person watching can tell a "
                    + "task in progress from a stuck agent. For example 'mining the iron vein'.")
                .string("agent", CallerId.AGENT_ARGUMENT)
                .build())
            .clientOnly()
            .handler(context -> {
                final String op = context.getString("op", "set");
                final CallerId caller = context.getCaller();
                if ("status".equals(op)) {
                    return ToolResult.structured(InputClaim.get().status(caller, System.currentTimeMillis()));
                }
                if ("join".equals(op)) {
                    long now = System.currentTimeMillis();
                    String refused = InputClaim.get().join(caller, context.getString("token", null), now);
                    if (refused != null) {
                        return ToolResult.error(refused);
                    }
                    return ToolResult.structured(InputClaim.get().status(caller, now));
                }
                if ("wait".equals(op)) {
                    long deadline = System.currentTimeMillis() + context.getBoundedInt("waitSeconds", 60, 1, 600) * 1000L;
                    long started = System.currentTimeMillis();
                    while (true) {
                        long now = System.currentTimeMillis();
                        JsonObject status = InputClaim.get().status(caller, now);
                        boolean free = !status.get("locked").getAsBoolean()
                            || status.get("yours").getAsBoolean() || status.has("joined");
                        if (free || now >= deadline) {
                            status.addProperty("free", free);
                            status.addProperty("waitedMillis", now - started);
                            return ToolResult.structured(status);
                        }
                        context.getCancellation().throwIfCancelled();
                        Thread.sleep(250L);
                    }
                }
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }

                if (!context.has("locked")) {
                    // Never defaulted. Guessing 'true' would take somebody's mouse on a malformed
                    // call, and guessing 'false' would report success for a lock that never happened.
                    return ToolResult.error("client_input_lock needs 'locked': true to take the "
                        + "keyboard and mouse, false to give them back.");
                }
                final boolean wanted = context.getBoolean("locked", false);
                final int seconds = context.getBoundedInt("seconds", 300, 1,
                    McmcpConfig.getMaxInputLockSeconds());
                final String why = context.getString("reason", "");
                final boolean exclusive = context.getBoolean("exclusive", false);
                long now = System.currentTimeMillis();
                if (InputClaim.get().heldExclusivelyByAnother(caller, now) && !context.getBoolean("force", false)) {
                    JsonObject structured = new JsonObject();
                    structured.add("busy", InputClaim.get().busy(now));
                    return ToolResult.error(InputClaim.get().refusalFor(caller, now)).withStructured(structured);
                }

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        // requireInWorld rather than a null check: locking at the main menu would
                        // hold the keyboard away from the only screen that can open a world, and
                        // there is nothing there worth protecting from a stray click anyway.
                        ClientStateTools.requireInWorld();

                        boolean was = ClientInputLock.isLocked();
                        if (wanted) {
                            ClientInputLock.lock(seconds, why, caller, exclusive);
                        }
                        else {
                            ClientInputLock.release("released by the model");
                        }

                        JsonObject json = lockStatus();
                        json.addProperty("wasLocked", was);
                        if (wanted) {
                            json.addProperty("exclusive", exclusive);
                            String token = InputClaim.get().tokenFor(caller, System.currentTimeMillis());
                            if (token != null) {
                                json.addProperty("token", token);
                            }
                        }
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    private static void registerSelectHotbarSlot() {
        McpRegistry.registerTool(McpTool.named("client_select_slot")
            .title("Select hotbar slot")
            .description("Select a hotbar slot, 0 to 8 left to right. Do this before using an item or "
                + "placing a block — client_interact acts with whatever is in the selected slot.")
            .schema(JsonSchema.object()
                .integer("slot", "Hotbar slot index, 0-8.", 0, 8)
                .required("slot")
                .build())
            .clientOnly()
            .idempotent()
            .handler(context -> {
                if (!McmcpConfig.isAllowInventoryChanges()) {
                    return ToolResult.error("Inventory changes are disabled by "
                        + "permissions.allowInventoryChanges in the MCMCP config.");
                }
                final int slot = context.getBoundedInt("slot", 0, 0, 8);

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        // PlayerControllerMP.syncCurrentPlayItem notices the change on the next tick
                        // and sends the held-item packet, so no packet is needed here.
                        mc.player.inventory.currentItem = slot;

                        JsonObject json = new JsonObject();
                        json.addProperty("selectedSlot", slot);
                        json.add("holding", GameJson.itemStack(mc.player.inventory.getStackInSlot(slot)));
                        return json;
                    }
                });
                return ToolResult.structured(result);
            })
            .build());
    }

    /**
     * Creative flight, switched the way a double-tap of jump switches it.
     *
     * <p>Only ever for a player the server already lets fly: the abilities packet this sends is
     * honoured by the server only while {@code allowFlying} is set, and it is set by game mode, not
     * by a plugin's {@code /fly} — which is why this works on a server that blocks {@code /fly} and
     * refuses a survival player without asking the server anything.
     */
    private static void registerFly() {
        McpRegistry.registerTool(McpTool.named("client_fly")
            .title("Fly or stop flying")
            .description("Start or stop creative flight, as double-tapping jump does, and stop in "
                + "place. Use it to hover at a ceiling, a facade or a sign that is out of reach from "
                + "the ground: teleport there, then fly, and the player stays at that height instead "
                + "of falling.\n\n"
                + "Works only where the player may already fly: creative or spectator. Flight ends "
                + "by itself when the player lands.")
            .schema(JsonSchema.object()
                .bool("enabled", "true to fly, false to drop. Defaults to true.")
                .build())
            .clientOnly()
            .idempotent()
            .handler(context -> {
                if (!McmcpConfig.isAllowPlayerControl()) {
                    return ToolResult.error("Player control is disabled by "
                        + "permissions.allowPlayerControl in the MCMCP config.");
                }
                final boolean enabled = context.getBoolean("enabled", true);

                JsonObject result = context.onGameThread(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        Minecraft mc = ClientStateTools.requireInWorld();
                        EntityPlayerSP player = mc.player;
                        JsonObject json = new JsonObject();
                        if (enabled && !player.capabilities.allowFlying) {
                            json.addProperty("refused", "This player may not fly in game mode "
                                + mc.playerController.getCurrentGameType().getName()
                                + "; only creative and spectator can. Change game mode first.");
                            return json;
                        }
                        if (player.capabilities.isFlying != enabled) {
                            player.capabilities.isFlying = enabled;
                            player.sendPlayerAbilities();
                        }
                        if (enabled) {
                            // Hold still. Momentum from a fall or a jump carries on into flight,
                            // and the point is to stay where the caller put the player.
                            player.motionX = 0.0D;
                            player.motionY = 0.0D;
                            player.motionZ = 0.0D;
                        }
                        json.addProperty("flying", player.capabilities.isFlying);
                        json.add("position", GameJson.vec(player.posX, player.posY, player.posZ));
                        json.addProperty("onGround", player.onGround);
                        return json;
                    }
                });
                if (result.has("refused")) {
                    return ToolResult.error(result.get("refused").getAsString());
                }
                return ToolResult.structured(result);
            })
            .build());
    }
}
