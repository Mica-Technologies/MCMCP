package com.micatechnologies.minecraft.mcmcp.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.ITickableSound;
import net.minecraft.client.audio.SoundHandler;
import net.minecraft.client.audio.SoundManager;
import net.minecraft.util.SoundCategory;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

/**
 * What sounds this client asked for, started and stopped (#221), for {@code client_sounds}.
 *
 * <p>A test client is muted, and a muted game plays nothing: {@code SoundManager.playSound} skips every
 * sound while the master volume is 0, after posting Forge's {@code PlaySoundEvent}. So three sources:
 * <ul>
 *   <li>{@code PlaySoundEvent}: every sound the game was asked to play, muted or not ("requested");</li>
 *   <li>the sound manager's own playing set, read each tick and compared with the last ("started",
 *       "stopped"): exact, and empty while muted;</li>
 *   <li>Immersive Vehicles' own set: it plays its vehicles' sounds on OpenAL itself, past the sound
 *       manager and its event, and keeps them playing muted or not. Read by reflection when IV is
 *       loaded, so MCMCP does not depend on it.</li>
 * </ul>
 * Another mod that drives OpenAL itself is not seen; the tool says so. Client thread only.
 */
public final class SoundWatch {

    /** One thing that happened to a sound. */
    public static final class Event {
        public final long millis;
        /** requested, started or stopped. */
        public final String what;
        public final JsonObject sound;
        /** What the sound is, to match a stop to its start: the ISound or IV's instance. */
        final Object key;

        Event(long millis, String what, JsonObject sound, Object key) {
            this.millis = millis;
            this.what = what;
            this.sound = sound;
            this.key = key;
        }
    }

    private static final int MAX_EVENTS = 512;
    private static final ArrayDeque<Event> EVENTS = new ArrayDeque<>();

    /** Last tick's playing sounds, by identity, with their description. */
    private static final Map<Object, JsonObject> PLAYING = new IdentityHashMap<>();

    @Nullable
    private static Field soundManagerField;
    @Nullable
    private static Field playingField;
    private static boolean managerLooked;

    @Nullable
    private static Field ivPlaying;
    private static boolean ivLooked;

    private static boolean registered;

    private SoundWatch() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        registered = true;
        MinecraftForge.EVENT_BUS.register(new SoundWatch.Handlers());
    }

    /** Events newer than {@code sinceMillis}, oldest first. */
    public static List<Event> since(long sinceMillis) {
        List<Event> out = new ArrayList<>();
        synchronized (EVENTS) {
            for (Event event : EVENTS) {
                if (event.millis > sinceMillis) {
                    out.add(event);
                }
            }
        }
        return out;
    }

    /** What is playing now: the sound manager's, then Immersive Vehicles'. */
    public static List<JsonObject> playing() {
        return new ArrayList<>(snapshot().values());
    }

    /** Whether Immersive Vehicles' sounds can be read. */
    public static boolean ivReadable() {
        ivField();
        return ivPlaying != null;
    }

    /** The master volume, 0 when muted. */
    public static float masterVolume() {
        return Minecraft.getMinecraft().gameSettings.getSoundLevel(SoundCategory.MASTER);
    }

    /** Any thread: a mod may play a sound off the client thread. */
    private static void record(String what, JsonObject sound, Object key) {
        synchronized (EVENTS) {
            EVENTS.addLast(new Event(System.currentTimeMillis(), what, sound, key));
            while (EVENTS.size() > MAX_EVENTS) {
                EVENTS.removeFirst();
            }
        }
    }

    /** The sounds playing now, by identity, described: the sound manager's and Immersive Vehicles'. */
    private static Map<Object, JsonObject> snapshot() {
        Map<Object, JsonObject> now = new IdentityHashMap<>();
        for (Object key : playingKeys()) {
            JsonObject described = describeAny(key);
            if (described != null) {
                now.put(key, described);
            }
        }
        return now;
    }

    /** The sounds playing now, by identity, not yet described: cheap enough for every tick. */
    private static List<Object> playingKeys() {
        List<Object> keys = new ArrayList<>(managerPlaying());
        Field iv = ivField();
        if (iv != null) {
            try {
                Object set = iv.get(null);
                if (set instanceof Collection) {
                    keys.addAll((Collection<?>) set);
                }
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                // IV changed shape; its sounds are not listed, and the tool says it could not read them.
                ivPlaying = null;
            }
        }
        return keys;
    }

    @Nullable
    private static JsonObject describeAny(Object key) {
        if (key instanceof ISound) {
            return describe((ISound) key, "minecraft");
        }
        try {
            return describeIv(key);
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Collection<ISound> managerPlaying() {
        if (!managerLooked) {
            managerLooked = true;
            try {
                soundManagerField = ReflectionHelper.findField(SoundHandler.class, "sndManager", "field_147694_f");
                playingField = ReflectionHelper.findField(SoundManager.class, "playingSounds", "field_148629_h");
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP cannot read the sound manager's playing sounds: " + e);
            }
        }
        if (soundManagerField == null || playingField == null) {
            return Collections.emptyList();
        }
        try {
            Object manager = soundManagerField.get(Minecraft.getMinecraft().getSoundHandler());
            Object playing = manager == null ? null : playingField.get(manager);
            return playing instanceof Map ? new ArrayList<>(((Map<String, ISound>) playing).values())
                : Collections.<ISound>emptyList();
        }
        catch (ReflectiveOperationException | RuntimeException e) {
            return Collections.emptyList();
        }
    }

    @Nullable
    private static Field ivField() {
        if (!ivLooked) {
            ivLooked = true;
            try {
                Field field = Class.forName("mcinterface1122.InterfaceSound").getDeclaredField("playingSounds");
                field.setAccessible(true);
                ivPlaying = field;
            }
            catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                ivPlaying = null;
            }
        }
        return ivPlaying;
    }

    /** A vanilla or Forge sound, as far as it can be read: some values need the sound loaded first. */
    static JsonObject describe(ISound sound, String source) {
        JsonObject json = new JsonObject();
        json.addProperty("source", source);
        try {
            json.addProperty("sound", String.valueOf(sound.getSoundLocation()));
            json.addProperty("category", sound.getCategory().getName());
            json.addProperty("repeat", sound.canRepeat());
            JsonArray pos = new JsonArray();
            pos.add(round(sound.getXPosF()));
            pos.add(round(sound.getYPosF()));
            pos.add(round(sound.getZPosF()));
            json.add("pos", pos);
            json.addProperty("attenuation", String.valueOf(sound.getAttenuationType()).toLowerCase(java.util.Locale.ROOT));
            if (sound instanceof ITickableSound) {
                json.addProperty("tickable", true);
            }
        }
        catch (RuntimeException e) {
            // A mod's sound that throws on a getter: what was read stands.
        }
        try {
            // Volume and pitch read the loaded sound, which a requested one does not have yet.
            json.addProperty("volume", round(sound.getVolume()));
            json.addProperty("pitch", round(sound.getPitch()));
        }
        catch (RuntimeException e) {
            // Not loaded yet.
        }
        json.addProperty("class", sound.getClass().getName());
        return json;
    }

    private static JsonObject describeIv(Object instance) throws ReflectiveOperationException {
        JsonObject json = new JsonObject();
        json.addProperty("source", "immersive_vehicles");
        Class<?> type = instance.getClass();
        json.addProperty("sound", String.valueOf(type.getField("soundName").get(instance)));
        json.addProperty("volume", round(((Number) type.getField("volume").get(instance)).floatValue()));
        json.addProperty("pitch", round(((Number) type.getField("pitch").get(instance)).floatValue()));
        Object position = type.getField("position").get(instance);
        if (position != null) {
            JsonArray pos = new JsonArray();
            for (String axis : new String[] {"x", "y", "z"}) {
                pos.add(round(((Number) position.getClass().getField(axis).get(position)).floatValue()));
            }
            json.add("pos", pos);
        }
        Object definition = type.getField("soundDef").get(instance);
        if (definition != null) {
            try {
                json.addProperty("repeat", (Boolean) definition.getClass().getField("looping").get(definition));
            }
            catch (ReflectiveOperationException | RuntimeException e) {
                // An IV without the field.
            }
        }
        json.addProperty("class", type.getName());
        return json;
    }

    private static double round(float value) {
        return Math.round(value * 100.0D) / 100.0D;
    }

    /** On Forge's bus. */
    public static final class Handlers {

        @SubscribeEvent
        public void onPlay(PlaySoundEvent event) {
            try {
                ISound sound = event.getSound();
                if (sound == null) {
                    return;
                }
                JsonObject described = describe(sound, "minecraft");
                if (event.getResultSound() == null) {
                    described.addProperty("cancelledByMod", true);
                }
                else if (masterVolume() <= 0.0F) {
                    described.addProperty("skipped", "master volume 0: the game asked for it and played nothing");
                }
                record("requested", described, sound);
            }
            catch (RuntimeException e) {
                // Noting a sound must never stop it playing.
            }
        }

        @SubscribeEvent
        public void onTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            try {
                Set<Object> now = Collections.newSetFromMap(new IdentityHashMap<>());
                now.addAll(playingKeys());
                for (Object key : now) {
                    if (!PLAYING.containsKey(key)) {
                        JsonObject described = describeAny(key);
                        if (described != null) {
                            PLAYING.put(key, described);
                            record("started", described, key);
                        }
                    }
                }
                List<Object> gone = new ArrayList<>();
                for (Object key : PLAYING.keySet()) {
                    if (!now.contains(key)) {
                        gone.add(key);
                    }
                }
                for (Object key : gone) {
                    record("stopped", PLAYING.remove(key), key);
                }
            }
            catch (RuntimeException e) {
                // A tick of sounds missed is better than a tick handler that throws.
            }
        }
    }
}
