package com.micatechnologies.minecraft.mcmcp.client;

import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * What is known to be holding the client thread, for a reply that would otherwise only say a task
 * timed out (#259).
 *
 * <p>A world starting or stopping holds the client thread for seconds in a loop of its own:
 * {@code launchIntegratedServer} waits for the integrated server to reach its run loop, and
 * {@code loadWorld(null)} waits for it to stop. Neither runs scheduled tasks, so every tool call made
 * meanwhile times out. A click on "Play Selected World" is delivered and then starts exactly that
 * wait, and it was reported as a failure; a screenshot taken during it failed with a bare timeout.
 *
 * <p>Only what the game shows is reported: the integrated server existing and not yet in its run
 * loop is a world loading; one that has been told to stop is a world stopping; MCMCP's own launch and
 * leave say so while they run. Anything else is not guessed at.
 */
@SideOnly(Side.CLIENT)
public final class ClientBusy {

    /** A singleplayer world is starting: the client thread waits for its server. */
    public static final String WORLD_LOADING = "world loading";

    /** A world is being left: the client thread waits for its server to save and stop. */
    public static final String WORLD_STOPPING = "world stopping";

    /** Set by MCMCP's own world leave while it runs on the client thread. */
    private static volatile boolean leaving;

    private ClientBusy() {
    }

    /** Brackets MCMCP's own world leave, which holds the client thread. Client thread. */
    public static void markLeaving(boolean value) {
        leaving = value;
    }

    /**
     * {@link #WORLD_LOADING} or {@link #WORLD_STOPPING} when a world is known to be starting or
     * stopping, else null. Any thread: it reads references and flags the client thread writes, without
     * a lock, as {@link ClientStartupQuery#holdsClientThread} does. A stale read only changes the
     * wording of a reply.
     */
    @Nullable
    public static String worldChange(@Nullable Minecraft mc) {
        if (mc == null) {
            return null;
        }
        IntegratedServer server = mc.getIntegratedServer();
        return classify(leaving, ClientStartupQuery.isLaunching(), server != null,
            server != null && server.isServerRunning(), server != null && server.serverIsInRunLoop());
    }

    /**
     * The pure half of {@link #worldChange}: what the flags it read say.
     *
     * @param leaving        MCMCP's own world leave is running
     * @param launching      MCMCP's own world launch is running
     * @param serverPresent  the client holds an integrated server
     * @param serverRunning  that server has not been told to stop
     * @param serverInLoop   that server has reached its run loop, so it has finished starting
     */
    @Nullable
    public static String classify(boolean leaving, boolean launching, boolean serverPresent,
                                  boolean serverRunning, boolean serverInLoop) {
        if (leaving) {
            return WORLD_STOPPING;
        }
        if (launching) {
            return WORLD_LOADING;
        }
        if (!serverPresent) {
            return null;
        }
        if (!serverRunning) {
            return WORLD_STOPPING;
        }
        return serverInLoop ? null : WORLD_LOADING;
    }

    /**
     * Why a click's follow-up could not run, from what is known: the world change, else that the
     * screen's own handler for the click had not returned, else that the thread is busy for a reason
     * the game does not show.
     */
    public static String afterClick(@Nullable String worldChange, boolean clickHandlerRunning) {
        if (worldChange != null) {
            return worldChange;
        }
        return clickHandlerRunning ? "the click's own handler is still running" : "client thread busy";
    }
}
