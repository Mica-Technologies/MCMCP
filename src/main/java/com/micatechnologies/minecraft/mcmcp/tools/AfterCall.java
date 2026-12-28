package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolContext;
import com.micatechnologies.minecraft.mcmcp.mcp.ToolResult;

/**
 * What a server call does once its handler has returned, whichever tool it was: lights the cells it wrote
 * beside chunks that were not loaded ({@link LightSettle}), and says when MCMCP's own files have grown
 * large ({@link StorageWatch}).
 */
public final class AfterCall {

    private AfterCall() {
    }

    public static void register() {
        ToolContext.setWriteFinisher(AfterCall::finish);
    }

    private static ToolResult finish(ToolContext context, ToolResult result) {
        if (context.getSide().isClient()) {
            return result;
        }
        ToolResult lit = LightSettle.finish(context, result);
        // A job's parts are folded into its totals, where nobody would read it: its submission is told.
        if (lit.isError() || context.isJob()
            || !StorageWatch.addsFiles(context.getToolName(), lit.getStructuredContent())) {
            return lit;
        }
        JsonObject warning = StorageWatch.SERVER.warning(context.callerKey(), System.currentTimeMillis(),
            McmcpConfig.getHealthStorageWarnBytes(), McmcpConfig.getHealthStorageWarnFreePercent(),
            context.getPrincipal().isCompanion());
        return warning == null ? lit : lit.withField("storageWarning", warning);
    }
}
