package com.micatechnologies.minecraft.mcmcp.client;

import java.lang.reflect.Field;
import java.util.Collections;
import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.init.MobEffects;
import net.minecraft.potion.PotionEffect;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumHandSide;
import net.minecraft.world.World;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Renders the game from somewhere other than the player's eyes, or brighter than the world is,
 * for one capture, then puts everything back.
 *
 * <h2>Why</h2>
 *
 * Every survey view used to mean teleporting the player, which other players on a shared server
 * see, then waiting for chunks and aiming. At night every frame was near-black, and changing the
 * world's time on a shared server is not an option (#40). Both are client-side here: the camera is
 * a stand-in entity set as the render view, and full-bright is the gamma the lightmap reads. Nothing
 * reaches the server.
 *
 * <h2>Putting it back</h2>
 *
 * Everything changed is saved first and restored in the same client-thread task that reads the
 * frame, so no frame is rendered between. If the worker driving the capture dies first, the tick
 * handler restores it anyway after {@link #MAX_HOLD_MILLIS}: a camera left detached would leave the
 * player looking at a fixed point with no idea why, and a gamma left at full bright would be saved
 * into their options the next time anything writes them.
 *
 * <p>The render view is written to the field directly. {@code Minecraft.setRenderViewEntity} also
 * reloads the entity renderer's shader, which tears down any shader another mod has active.
 */
@SideOnly(Side.CLIENT)
public final class ClientCamera {

    /** Longest an override may stand before the tick handler restores it on its own. */
    private static final long MAX_HOLD_MILLIS = 60_000L;

    /** Gamma the lightmap clamps to full brightness at every light level. */
    private static final float FULLBRIGHT_GAMMA = 16.0F;

    @Nullable
    private static final Field RENDER_VIEW_ENTITY = findRenderViewField();

    private static boolean registered;

    /** The settings in force before the override, or null when none is active. Client thread only. */
    @Nullable
    private static Saved saved;

    private ClientCamera() {
    }

    public static synchronized void register() {
        if (registered) {
            return;
        }
        MinecraftForge.EVENT_BUS.register(new ClientCamera.Events());
        registered = true;
    }

    /** Whether a detached camera can be used at all in this game. */
    public static boolean canDetach() {
        return RENDER_VIEW_ENTITY != null;
    }

    /**
     * Applies an override. Client thread only. Restores any earlier one first.
     *
     * @param position   eye position for a detached camera, or null to keep the player's view
     * @param fov        field of view in degrees, or NaN to keep the player's
     * @param fullbright whether to light everything fully
     * @param hideHud    whether to keep the HUD, chat, overlays and any open screen out of the
     *                   frame; always so for a detached camera
     */
    public static void apply(@Nullable double[] position, float yaw, float pitch, float fov,
                             boolean fullbright, boolean hideHud) {
        restore();
        Minecraft mc = Minecraft.getMinecraft();
        Saved previous = new Saved();
        previous.viewEntity = mc.getRenderViewEntity();
        previous.gamma = mc.gameSettings.gammaSetting;
        previous.fov = mc.gameSettings.fovSetting;
        previous.thirdPersonView = mc.gameSettings.thirdPersonView;
        previous.hideGui = mc.gameSettings.hideGUI;
        previous.renderChunksMany = mc.renderChunksMany;
        previous.appliedAt = System.currentTimeMillis();
        saved = previous;

        if (position != null) {
            Camera camera = new Camera(mc.world);
            camera.setLocationAndAngles(position[0], position[1], position[2], yaw, pitch);
            camera.prevPosX = camera.lastTickPosX = position[0];
            camera.prevPosY = camera.lastTickPosY = position[1];
            camera.prevPosZ = camera.lastTickPosZ = position[2];
            camera.prevRotationYaw = camera.rotationYawHead = camera.prevRotationYawHead = yaw;
            camera.prevRotationPitch = pitch;
            setRenderView(camera);
            previous.detached = true;
            // A view from somewhere else is a picture of the world, not of the player's screen:
            // their hand and HUD do not belong in it, and third person would put the camera
            // behind the stand-in rather than at the point asked for.
            mc.gameSettings.thirdPersonView = 0;
        }
        if (position != null || hideHud) {
            mc.gameSettings.hideGUI = true;
            previous.hidingHud = true;
        }
        if (!Float.isNaN(fov)) {
            mc.gameSettings.fovSetting = fov;
        }
        if (fullbright) {
            mc.gameSettings.gammaSetting = FULLBRIGHT_GAMMA;
            // Gamma alone did nothing on AltoTEST (#99): OptiFine's custom lightmaps and shaders work
            // the light out without vanilla's gamma term. Night vision every one of them honours. Given
            // on the client only, without particles (so no HUD icon either), and taken back on restore
            // only if it was not already there.
            if (mc.player != null && !mc.player.isPotionActive(MobEffects.NIGHT_VISION)) {
                mc.player.addPotionEffect(new PotionEffect(MobEffects.NIGHT_VISION, NIGHT_VISION_TICKS, 0, false, false));
                previous.addedNightVision = true;
            }
        }
    }

    /** Long enough that night vision does not flicker as it runs out: it does in its last 200 ticks. */
    private static final int NIGHT_VISION_TICKS = 1_000_000;

    @Nullable
    private static final Field LIGHTMAP_COLORS = findLightmapField();

    @Nullable
    private static Field findLightmapField() {
        try {
            return ObfuscationReflectionHelper.findField(EntityRenderer.class, "field_78504_Q");
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * How bright the lightmap draws a cell with no sky or block light, 0 to 255, or -1 when it cannot
     * be read. What says whether fullbright took. Client thread only.
     */
    public static int darkestLight() {
        if (LIGHTMAP_COLORS == null) {
            return -1;
        }
        try {
            int[] colors = (int[]) LIGHTMAP_COLORS.get(Minecraft.getMinecraft().entityRenderer);
            if (colors == null || colors.length == 0) {
                return -1;
            }
            int argb = colors[0];
            return Math.max((argb >> 16) & 0xFF, Math.max((argb >> 8) & 0xFF, argb & 0xFF));
        }
        catch (IllegalAccessException | RuntimeException e) {
            return -1;
        }
    }

    /** Puts back whatever {@link #apply} changed. Client thread only; harmless when nothing is applied. */
    public static void restore() {
        Saved previous = saved;
        if (previous == null) {
            return;
        }
        saved = null;
        Minecraft mc = Minecraft.getMinecraft();
        mc.gameSettings.gammaSetting = previous.gamma;
        if (previous.addedNightVision && mc.player != null) {
            mc.player.removeActivePotionEffect(MobEffects.NIGHT_VISION);
        }
        mc.gameSettings.fovSetting = previous.fov;
        mc.gameSettings.thirdPersonView = previous.thirdPersonView;
        mc.gameSettings.hideGUI = previous.hideGui;
        mc.renderChunksMany = previous.renderChunksMany;
        Entity view = previous.viewEntity;
        // The player may have died, respawned or changed dimension since: a stale player entity as
        // the render view would freeze the camera on a corpse.
        if (view == null || view.isDead || view.world != mc.world) {
            view = mc.player;
        }
        setRenderView(view);
    }

    /**
     * Draws every section in front of the camera until {@link #restore}, rather than only those the
     * renderer's search reaches through open air (#275): for a view that drew nothing. Client thread
     * only; nothing when no override stands.
     */
    public static void showHiddenSections() {
        if (saved == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        mc.renderChunksMany = false;
        // The search is redone only when something says so, and the camera stands still.
        mc.renderGlobal.setDisplayListEntitiesDirty();
    }

    public static boolean isApplied() {
        return saved != null;
    }

    /**
     * {@code hideGUI} as it stands apart from any override here: what {@link #restore} will put back
     * while one is applied, the setting itself otherwise. Client thread only.
     *
     * <p>For the one other thing that saves, forces and restores {@code hideGUI}: the section profiler.
     * Each saving the live setting, whichever restored second put back what the first had forced: a
     * profile started under a detached view ended with the HUD hidden for good, and a view taken
     * during a profile restored the profiler's forced value over the player's own. Read and written
     * through here, the two save the same thing and their restores can come in either order.
     *
     * <p>{@code client_view}'s {@code hideHud} goes through here as well (#220): it sets the player's
     * own setting, so under a view it must change what the view restores to, and report that.
     */
    public static boolean underlyingHideGui() {
        Saved current = saved;
        return current != null ? current.hideGui : Minecraft.getMinecraft().gameSettings.hideGUI;
    }

    /** How many times {@link #chooseHideGui} has been called: a choice made since a number was noted. */
    private static volatile int hudChoices;

    /**
     * {@link #setUnderlyingHideGui} for a choice somebody made (client_view's hideHud), as against a
     * tool forcing the HUD for its own run. Whoever saved the setting to put back later looks at
     * {@link #hudChoices()} and leaves a newer choice alone.
     */
    public static void chooseHideGui(boolean hidden) {
        hudChoices++;
        setUnderlyingHideGui(hidden);
    }

    public static int hudChoices() {
        return hudChoices;
    }

    /** Sets what {@link #underlyingHideGui} reads, leaving a HUD this is hiding hidden. Client thread only. */
    public static void setUnderlyingHideGui(boolean hidden) {
        Saved current = saved;
        if (current != null) {
            current.hideGui = hidden;
            if (current.hidingHud) {
                return;
            }
        }
        Minecraft.getMinecraft().gameSettings.hideGUI = hidden;
    }

    /**
     * The override standing now, as an identity to compare: the same object from {@link #apply} until
     * it is restored or replaced, null when none stands. Client thread only.
     */
    @Nullable
    public static Object current() {
        return saved;
    }

    private static void setRenderView(@Nullable Entity entity) {
        if (RENDER_VIEW_ENTITY == null || entity == null) {
            return;
        }
        try {
            RENDER_VIEW_ENTITY.set(Minecraft.getMinecraft(), entity);
        }
        catch (IllegalAccessException e) {
            throw new IllegalStateException("Could not set the render view entity", e);
        }
    }

    @Nullable
    private static Field findRenderViewField() {
        try {
            return ObfuscationReflectionHelper.findField(Minecraft.class, "field_175622_Z");
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private static final class Saved {
        Entity viewEntity;
        float gamma;
        float fov;
        int thirdPersonView;
        boolean hideGui;
        /** Whether hidden sections were being left out ({@code Minecraft.renderChunksMany}). */
        boolean renderChunksMany;
        boolean addedNightVision;
        /** Whether the overlay and the open screen are being kept out of the frame. */
        boolean hidingHud;
        /** Whether the world is being drawn from a stand-in camera, not from the player. */
        boolean detached;
        long appliedAt;
    }

    /**
     * The stand-in the world is rendered from. Never spawned: it is not in the world's entity list,
     * so nothing ticks it, collides with it or sends it to the server.
     */
    private static final class Camera extends EntityLivingBase {

        Camera(World world) {
            super(world);
            setInvisible(true);
        }

        /** Zero, so the camera sits exactly at the position asked for rather than above it. */
        @Override
        public float getEyeHeight() {
            return 0.0F;
        }

        @Override
        public Iterable<ItemStack> getArmorInventoryList() {
            return Collections.emptyList();
        }

        @Override
        public ItemStack getItemStackFromSlot(EntityEquipmentSlot slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public void setItemStackToSlot(EntityEquipmentSlot slot, ItemStack stack) {
        }

        @Override
        public EnumHandSide getPrimaryHand() {
            return EnumHandSide.RIGHT;
        }
    }

    /** Whether an override is keeping the HUD and any open screen out of the frame. */
    private static boolean hidingHud() {
        Saved current = saved;
        return current != null && current.hidingHud;
    }

    /** Nested so a second register() cannot put the statics on the bus twice. */
    public static class Events {

        /**
         * {@code hideGUI} alone was not enough (#179): vanilla still draws the whole in-game overlay
         * whenever a screen is open ({@code EntityRenderer}: {@code !hideGUI || currentScreen != null}),
         * so the chat history, the input-lock banner and the F3 text all landed in a 'from' view. The
         * overlay is cancelled whole here, which takes chat and everything drawn on its Post with it.
         */
        @SubscribeEvent
        public void onRenderOverlay(RenderGameOverlayEvent.Pre event) {
            if (event.getType() == RenderGameOverlayEvent.ElementType.ALL && hidingHud()) {
                event.setCanceled(true);
            }
        }

        /**
         * The player's own in-block, underwater and on-fire overlays, which vanilla draws over the whole
         * frame from where the <em>player</em> is, whatever the view is drawn from (#185). With
         * bringPlayer the player hovers at the camera, feet at its position, so in a room their head is
         * in the ceiling, and every interior frame came back as that block's texture at a tenth of its
         * brightness: one dark colour, with the meshes settled and full-bright applied.
         */
        @SubscribeEvent
        public void onBlockOverlay(net.minecraftforge.client.event.RenderBlockOverlayEvent event) {
            Saved current = saved;
            if (current != null && current.detached) {
                event.setCanceled(true);
            }
        }

        /** The open screen itself, drawn after the overlay; its default background dims the frame. */
        @SubscribeEvent
        public void onDrawScreen(GuiScreenEvent.DrawScreenEvent.Pre event) {
            if (hidingHud()) {
                event.setCanceled(true);
            }
        }

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END || saved == null) {
                return;
            }
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.world == null || System.currentTimeMillis() - saved.appliedAt > MAX_HOLD_MILLIS) {
                restore();
            }
        }
    }
}
