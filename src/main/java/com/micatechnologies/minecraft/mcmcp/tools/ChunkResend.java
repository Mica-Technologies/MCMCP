package com.micatechnologies.minecraft.mcmcp.tools;

import com.micatechnologies.minecraft.mcmcp.Mcmcp;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityTracker;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.ClassInheritanceMultiMap;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/**
 * Sends a whole chunk again to the players who have it, without losing the entities standing in it.
 *
 * <h2>Why the entities need care</h2>
 *
 * A whole-chunk packet for a chunk the client already has makes it put a new {@code Chunk} in place of
 * the old one. Entities are drawn from their chunk's lists, and one that does not move is never added
 * to the new chunk's, so an item frame, a painting or an armour stand went unseen until the player
 * walked away and back.
 *
 * <p>Sending such an entity afresh in the same tick does not help, and is what this class first did:
 * the client keeps the old entity until its next tick, then removes it from its chunk <i>by
 * equality</i>, and two entities are equal when their ids are. The old one is not in the new chunk's
 * lists, the fresh one is, so the fresh one is what gets removed. Seen live: an armour stand and an
 * item frame gone from the client after a biome write, with the server still tracking both.
 *
 * <p>So the two halves are kept apart. The entity is untracked with the chunk packet, which destroys
 * it on the client, and tracked again {@link #DELAY_TICKS} server ticks and {@link #DELAY_MILLIS}
 * later, when the client has ticked and the old one is gone. Players are left alone: untracking one
 * takes every entity off its own client.
 *
 * <p>Game thread only.
 */
final class ChunkResend {

    /** Both must pass before an entity is tracked again: the client has to tick in between. */
    private static final int DELAY_TICKS = 10;
    private static final long DELAY_MILLIS = 500L;

    /** An entity waiting to be tracked again. */
    private static final class Waiting {
        final int dimension;
        final int entityId;
        final long dueMillis;
        int ticksLeft = DELAY_TICKS;

        Waiting(int dimension, int entityId) {
            this.dimension = dimension;
            this.entityId = entityId;
            this.dueMillis = System.currentTimeMillis() + DELAY_MILLIS;
        }
    }

    private static final List<Waiting> WAITING = new ArrayList<>();
    private static boolean registered;

    private ChunkResend() {
    }

    /**
     * Sends {@code chunk} whole to every player who has it and sets its standing entities to be sent
     * afresh shortly after.
     *
     * @param players collects the names sent to, or null
     * @param counts  {@code counts[0]} gains the entities to be sent again, or null
     * @return how many players the chunk went to; 0 when nobody has it
     */
    static int send(WorldServer world, Chunk chunk, @Nullable Set<String> players, @Nullable int[] counts) {
        PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(chunk.x, chunk.z);
        if (entry == null || !entry.isSentToPlayers()) {
            return 0;
        }
        List<EntityPlayerMP> watching = entry.getWatchingPlayers();
        if (watching.isEmpty()) {
            return 0;
        }
        // Biomes and a replaced chunk's sections travel only in a whole-chunk packet.
        SPacketChunkData packet = new SPacketChunkData(chunk, 65535);
        int sent = 0;
        for (EntityPlayerMP player : watching) {
            if (player.connection != null) {
                player.connection.sendPacket(packet);
                sent++;
                if (players != null) {
                    players.add(player.getName());
                }
            }
        }
        int again = resendEntitiesLater(world, chunk);
        if (counts != null) {
            counts[0] += again;
        }
        return sent;
    }

    /**
     * Untracks each non-player entity standing in {@code chunk} that somebody is tracking, and tracks
     * it again after the delay. For a caller that has sent the chunk its own way.
     *
     * @return how many entities will be sent again
     */
    static int resendEntitiesLater(WorldServer world, Chunk chunk) {
        EntityTracker tracker = world.getEntityTracker();
        List<Entity> standing = new ArrayList<>();
        for (ClassInheritanceMultiMap<Entity> list : chunk.getEntityLists()) {
            for (Entity entity : list) {
                if (!(entity instanceof EntityPlayer)) {
                    standing.add(entity);
                }
            }
        }
        int again = 0;
        for (Entity entity : standing) {
            try {
                if (tracker.getTrackingPlayers(entity).isEmpty()) {
                    continue;
                }
                tracker.untrack(entity);
                WAITING.add(new Waiting(world.provider.getDimension(), entity.getEntityId()));
                again++;
            }
            catch (RuntimeException e) {
                Mcmcp.LOGGER.debug("MCMCP could not untrack an entity to send it again", e);
            }
        }
        if (again > 0 && !registered) {
            MinecraftForge.EVENT_BUS.register(new Ticker());
            registered = true;
        }
        return again;
    }

    /** Tracks again whatever is due. Never throws onto the server thread. */
    private static void tick() {
        if (WAITING.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Iterator<Waiting> it = WAITING.iterator(); it.hasNext(); ) {
            Waiting waiting = it.next();
            if (--waiting.ticksLeft > 0 || now < waiting.dueMillis) {
                continue;
            }
            it.remove();
            try {
                WorldServer world = DimensionManager.getWorld(waiting.dimension);
                Entity entity = world == null ? null : world.getEntityByID(waiting.entityId);
                // Gone, or its chunk unloaded and loaded again, which tracked it already.
                if (entity != null && !entity.isDead) {
                    world.getEntityTracker().track(entity);
                }
            }
            catch (RuntimeException e) {
                // "Entity is already tracked!" when something else tracked it meanwhile: as wanted.
                Mcmcp.LOGGER.debug("MCMCP did not track an entity again after a chunk resend", e);
            }
        }
    }

    /** Public so Forge's event bus can call it. */
    public static final class Ticker {
        @SubscribeEvent
        public void onServerTick(TickEvent.ServerTickEvent event) {
            if (event.phase == TickEvent.Phase.END) {
                tick();
            }
        }
    }
}
