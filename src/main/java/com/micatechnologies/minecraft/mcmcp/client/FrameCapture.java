package com.micatechnologies.minecraft.mcmcp.client;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.IntBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

/**
 * Reads the last rendered frame out of the framebuffer, as {@code ScreenShotHelper.createScreenshot}
 * does, without calling it (#265): mods hook the screenshot helper and Forge's {@code ScreenshotEvent}
 * for the person's own screenshots, and one of them copies each to the clipboard.
 *
 * <p>Client thread only: it needs the GL context.
 */
@SideOnly(Side.CLIENT)
public final class FrameCapture {

    /** Kept between frames: a burst reads many, and direct memory is slow to be given back. */
    private static IntBuffer pixels;

    private FrameCapture() {
    }

    public static BufferedImage read() {
        Minecraft mc = Minecraft.getMinecraft();
        Framebuffer framebuffer = mc.getFramebuffer();
        boolean offscreen = OpenGlHelper.isFramebufferEnabled();
        int width = offscreen ? framebuffer.framebufferTextureWidth : mc.displayWidth;
        int height = offscreen ? framebuffer.framebufferTextureHeight : mc.displayHeight;

        if (pixels == null || pixels.capacity() < width * height) {
            pixels = BufferUtils.createIntBuffer(width * height);
        }
        pixels.clear();
        GlStateManager.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GlStateManager.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        if (offscreen) {
            GlStateManager.bindTexture(framebuffer.framebufferTexture);
            GlStateManager.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV,
                pixels);
        }
        else {
            GlStateManager.glReadPixels(0, 0, width, height, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels);
        }

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        int[] target = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        for (int row = 0; row < height; row++) {
            // GL's first row is the bottom one.
            pixels.position((height - 1 - row) * width);
            pixels.get(target, row * width, width);
        }
        for (int i = 0; i < target.length; i++) {
            target[i] &= 0xFFFFFF;
        }
        return image;
    }
}
