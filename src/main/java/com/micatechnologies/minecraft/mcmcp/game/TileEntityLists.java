package com.micatechnologies.minecraft.mcmcp.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import com.micatechnologies.minecraft.mcmcp.McmcpConfig;
import com.micatechnologies.minecraft.mcmcp.perf.IndexedList;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import javax.annotation.Nullable;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/**
 * Puts an {@link IndexedList} in place of each server world's {@code loadedTileEntityList} (#269).
 *
 * <p>At the end of {@code World.updateEntities} vanilla takes each tile entity that was added while tile
 * entities were ticking and asks that list whether it is already there, a scan of every loaded tile
 * entity each time. The list is replaced rather than the method patched, so MCMCP stays free of
 * mixins and a mod that does patch {@code updateEntities} is not in the way, nor MCMCP in its.
 *
 * <p>Done once, as the world loads and before it ticks, and only when the list is still vanilla's plain
 * {@code ArrayList}: one another mod has put there is left alone. {@code health.fastTileEntityList} off
 * leaves every world as it is.
 */
final class TileEntityLists {

    /** The most tile entities one tick had pending, and in the last tick that had any, by world. */
    private static final class Seen {
        int size;
        int last;
        int most;
    }

    private static final Map<World, Seen> SEEN = new WeakHashMap<>();

    @Nullable
    private static Field field;
    private static boolean unavailable;

    private TileEntityLists() {
    }

    @Nullable
    private static Field listField() {
        if (field == null && !unavailable) {
            for (String name : new String[] {"loadedTileEntityList", "field_147482_g"}) {
                try {
                    Field found = World.class.getDeclaredField(name);
                    found.setAccessible(true);
                    field = found;
                    break;
                }
                catch (NoSuchFieldException | RuntimeException e) {
                    // The other name: one is the dev environment's, the other a released game's.
                }
            }
            unavailable = field == null;
            if (unavailable) {
                Mcmcp.LOGGER.warn("MCMCP could not find the world's tile entity list; it stays as vanilla has it.");
            }
        }
        return field;
    }

    /** What the pending pass of the tick that just ended looked up, over every world. Server thread. */
    static int takePending() {
        int total = 0;
        for (WorldServer world : DimensionManager.getWorlds()) {
            List<TileEntity> list = world.loadedTileEntityList;
            Seen seen = SEEN.computeIfAbsent(world, key -> new Seen());
            seen.size = list.size();
            if (list instanceof IndexedList) {
                IndexedList<TileEntity> indexed = (IndexedList<TileEntity>) list;
                int asked = indexed.takeLookups();
                indexed.forgetIndex();
                if (asked > 0) {
                    seen.last = asked;
                    seen.most = Math.max(seen.most, asked);
                    total += asked;
                }
            }
        }
        return total;
    }

    /** For {@code server_tick_stats}, a row a world that has any. Server thread. */
    static JsonArray toJson() {
        JsonArray rows = new JsonArray();
        for (WorldServer world : DimensionManager.getWorlds()) {
            Seen seen = SEEN.get(world);
            if (seen == null || world.loadedTileEntityList.isEmpty()) {
                continue;
            }
            JsonObject row = new JsonObject();
            row.addProperty("dim", world.provider.getDimension());
            row.addProperty("loaded", world.loadedTileEntityList.size());
            boolean indexed = world.loadedTileEntityList instanceof IndexedList;
            row.addProperty("fastList", indexed);
            if (indexed) {
                row.addProperty("lastPending", seen.last);
                row.addProperty("mostPending", seen.most);
            }
            rows.add(row);
        }
        return rows;
    }

    /** On Forge's bus. */
    public static final class Events {

        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onLoad(WorldEvent.Load event) {
            World world = event.getWorld();
            if (!(world instanceof WorldServer) || !McmcpConfig.isHealthFastTileEntityList()) {
                return;
            }
            List<TileEntity> now = world.loadedTileEntityList;
            if (now.getClass() != ArrayList.class) {
                Mcmcp.LOGGER.info("MCMCP left dimension " + world.provider.getDimension() + "'s tile entity list alone: "
                    + "it is another mod's " + now.getClass().getName() + ".");
                return;
            }
            Field target = listField();
            if (target == null) {
                return;
            }
            try {
                target.set(world, new IndexedList<>(now));
            }
            catch (IllegalAccessException | RuntimeException e) {
                Mcmcp.LOGGER.warn("MCMCP could not replace a world's tile entity list; it stays as vanilla has it.", e);
            }
        }

        @SubscribeEvent
        public void onUnload(WorldEvent.Unload event) {
            SEEN.remove(event.getWorld());
        }
    }
}
