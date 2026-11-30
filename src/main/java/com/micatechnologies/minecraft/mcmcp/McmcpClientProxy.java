package com.micatechnologies.minecraft.mcmcp;

import com.micatechnologies.minecraft.mcmcp.client.ClientActivityBanner;
import com.micatechnologies.minecraft.mcmcp.client.ClientStartupQuery;
import com.micatechnologies.minecraft.mcmcp.client.ClientThreadBridge;
import com.micatechnologies.minecraft.mcmcp.client.ClientIdentification;
import com.micatechnologies.minecraft.mcmcp.client.ClientWatchdog;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientBlockClickTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientCommandBlockTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientCommandTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientDebugTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientGuiTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientInputTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientLifecycleTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientMapTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientMarkTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientOptionsTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientTooltipTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientPerformanceTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientTraceTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientPrompts;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientResources;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientSequenceTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientStateTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientSurveyTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientSyncTools;
import com.micatechnologies.minecraft.mcmcp.client.tools.ClientWorldTools;
import com.micatechnologies.minecraft.mcmcp.game.McmcpSide;
import com.micatechnologies.minecraft.mcmcp.transport.McpEndpoint;
import javax.annotation.Nullable;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * Client-side proxy: owns the client MCP endpoint and registers the client-only tool set.
 *
 * <p>The client endpoint is MCMCP's primary mode. A model attached here drives one player on
 * whatever server that player is connected to — no server-side install, no operator rights, no
 * inbound port on the server. It also gets the things only a client has: a framebuffer to
 * screenshot, an input pipeline to drive, and a GUI stack to inspect.
 */
@SideOnly(Side.CLIENT)
public class McmcpClientProxy implements McmcpProxy {

    @Nullable
    private McpEndpoint clientEndpoint;

    @Override
    public void preInit(FMLPreInitializationEvent event) {
    }

    @Override
    public void init(FMLInitializationEvent event) {
    }

    @Override
    public void registerSideSpecific() {
        ClientIdentification.register();
        ClientActivityBanner.register();
        ClientStartupQuery.register();
        ClientStateTools.register();
        ClientSurveyTools.register();
        ClientMapTools.register();
        ClientCommandTools.register();
        ClientCommandBlockTools.register();
        ClientDebugTools.register();
        ClientInputTools.register();
        ClientBlockClickTools.register();
        ClientGuiTools.register();
        ClientOptionsTools.register();
        com.micatechnologies.minecraft.mcmcp.client.tools.ClientPayloadTools.register();
        com.micatechnologies.minecraft.mcmcp.client.tools.ClientSoundTools.register();
        ClientTooltipTools.register();
        ClientMarkTools.register();
        ClientSyncTools.register();
        ClientSequenceTools.register();
        ClientWorldTools.register();
        com.micatechnologies.minecraft.mcmcp.client.tools.ClientChunkTools.register();
        ClientLifecycleTools.register();
        ClientPerformanceTools.register();
        ClientTraceTools.register();
        ClientResources.register();
        com.micatechnologies.minecraft.mcmcp.client.ClientEventHooks.register();
        ClientPrompts.register();
        com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.register();
        com.micatechnologies.minecraft.mcmcp.client.ClientEstop.register();
        // Not a tool, and not optional: it is the way out of a hung game, which nothing on the client
        // thread can be.
        ClientWatchdog.start();
    }

    @Override
    public void startClientEndpoint() {
        if (clientEndpoint != null) {
            return;
        }
        if (!McmcpConfig.isClientEndpointEnabled()) {
            Mcmcp.LOGGER.info("MCMCP client endpoint is disabled in the config; not starting it.");
            return;
        }
        clientEndpoint = McmcpEndpoints.start(McmcpSide.CLIENT, new ClientThreadBridge());
    }

    @Override
    public void stopClientEndpoint() {
        if (clientEndpoint != null) {
            clientEndpoint.stop();
            clientEndpoint = null;
        }
    }

    @Override
    @Nullable
    public McpEndpoint getClientEndpoint() {
        return clientEndpoint;
    }

    @Override
    @Nullable
    public McpEndpoint getCompanionEndpoint() {
        return com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.endpoint();
    }

    @Override
    public com.google.gson.JsonObject companionStatus() {
        return com.micatechnologies.minecraft.mcmcp.client.companion.ClientCompanion.status();
    }

    @Override
    @Nullable
    public String creativeTabLabel(net.minecraft.creativetab.CreativeTabs tab) {
        return tab.getTabLabel();
    }

    @Override
    @Nullable
    public com.google.gson.JsonObject describeTileEntityRendering(net.minecraft.tileentity.TileEntity tileEntity) {
        return com.micatechnologies.minecraft.mcmcp.client.TileEntityRenderers.describe(tileEntity);
    }
}
