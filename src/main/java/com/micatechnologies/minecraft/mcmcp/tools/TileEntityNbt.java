package com.micatechnologies.minecraft.mcmcp.tools;

import com.google.gson.JsonElement;
import com.micatechnologies.minecraft.mcmcp.json.Json;
import com.micatechnologies.minecraft.mcmcp.regions.TargetNbt;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import javax.annotation.Nullable;
import net.minecraft.block.state.IBlockState;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTException;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

/**
 * Writing tile-entity data as part of a block placement, the way {@code /blockdata} does.
 *
 * <p>Placing a block that needs tile-entity state — a sign's text, a beacon's mode, a panel's linked
 * positions — used to take a {@code server_set_blocks} and then one {@code /blockdata} per block
 * through {@code server_run_command}: eight to thirty extra calls per scene, hundreds in a session.
 *
 * <p>The patch is <em>merged</em> into what the tile entity writes, exactly as {@code /blockdata}
 * merges, so a caller names only the fields it cares about and the rest keep the defaults the block
 * placed with. The position fields are put back afterwards, so a patch cannot move a tile entity.
 */
public final class TileEntityNbt {

    /** What {@link #merge} did. */
    public enum Outcome {
        APPLIED,
        UNCHANGED,
        NO_TILE_ENTITY
    }

    private TileEntityNbt() {
    }

    /**
     * Parses a patch given as an SNBT string ({@code {Text1:"\"hi\""}}) or a JSON object.
     *
     * <p>A JSON object is read as SNBT, which accepts quoted keys, so {@code {"Text1": "..."}} works
     * — but JSON has one kind of number, so an integer arrives as an NBT int and a fraction as a
     * double. A field that must be a byte, short, long or float needs the SNBT string form with its
     * suffix ({@code 1b}, {@code 5L}).
     *
     * @throws IllegalArgumentException with a message a caller can act on
     */
    public static NBTTagCompound parse(JsonElement value) {
        String text;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            text = value.getAsString();
        } else if (value.isJsonObject()) {
            text = Json.write(value);
        } else {
            throw new IllegalArgumentException("nbt must be an SNBT string or a JSON object; got "
                + Json.write(value) + ".");
        }
        try {
            return JsonToNBT.getTagFromJson(text);
        } catch (NBTException e) {
            String message = "nbt is not valid SNBT: " + e.getMessage() + ".";
            if (String.valueOf(e.getMessage()).contains("Invalid escape")) {
                message += " SNBT has no \\n escape: put a literal line feed in the string for a line "
                    + "break.";
            }
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Whether {@link #merge} would change the tile entity at {@code pos}: the patch merged into what it
     * writes, compared with what it writes. False when there is no tile entity or no patch. Game thread
     * only; reads, never writes. It decides by the same comparison as {@code merge}, so a cell counted
     * here as differing is one the merge then applies (#238).
     */
    public static boolean differs(World world, BlockPos pos, @Nullable NBTTagCompound patch) {
        return differs(world, pos, patch, true);
    }

    /**
     * As {@link #differs(World, BlockPos, NBTTagCompound)}; with {@code create} false it only looks, for a
     * dry run (a repair's preview among them): {@code World.getTileEntity} makes a missing tile entity,
     * which is a write. A block with none is then not counted as differing.
     */
    public static boolean differs(World world, BlockPos pos, @Nullable NBTTagCompound patch, boolean create) {
        TileEntity tileEntity = create ? world.getTileEntity(pos) : existing(world, pos);
        if (tileEntity == null || patch == null || patch.isEmpty()) {
            return false;
        }
        NBTTagCompound current = tileEntity.writeToNBT(new NBTTagCompound());
        NBTTagCompound before = current.copy();
        current.merge(patch);
        current.setInteger("x", pos.getX());
        current.setInteger("y", pos.getY());
        current.setInteger("z", pos.getZ());
        return !current.equals(before);
    }

    /**
     * A tag as a build target keeps it (#238): binary NBT, with the root's position and id taken out
     * ({@link TargetNbt#VOLATILE}), so the same data at two places is stored once and compares equal.
     */
    public static byte[] storedBytes(NBTTagCompound tag) {
        NBTTagCompound copy = tag.copy();
        for (String key : TargetNbt.VOLATILE) {
            copy.removeTag(key);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            CompressedStreamTools.write(copy, out);
        }
        catch (IOException e) {
            throw new IllegalStateException("could not write tile-entity data", e);
        }
        return bytes.toByteArray();
    }

    /** A tag a build target keeps, back as NBT, for an op's {@code {nbt}}. */
    public static NBTTagCompound fromStored(byte[] stored) throws IOException {
        return CompressedStreamTools.read(new DataInputStream(new ByteArrayInputStream(stored)));
    }

    /**
     * The tile entity's tag at {@code pos} as {@link #storedBytes} gives it, or null when there is none.
     * Game thread. A read, for {@code server_verify}, a repair's comparison and a target's capture: it
     * never loads a chunk (#219) and never creates a tile entity. {@code World.getTileEntity} makes one
     * for a block that should have one and has none, which is a write in a read-only tool and would hide
     * the very cell a verify should report as missing its data.
     */
    @Nullable
    public static byte[] liveBytes(World world, BlockPos pos) {
        TileEntity tileEntity = existing(world, pos);
        return tileEntity == null ? null : storedBytes(tileEntity.writeToNBT(new NBTTagCompound()));
    }

    /** The tile entity at {@code pos} if there is one, never made and never loading a chunk. */
    @Nullable
    private static TileEntity existing(World world, BlockPos pos) {
        return world.isBlockLoaded(pos) ? world.getChunk(pos).getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK)
            : null;
    }

    /**
     * {@link #merge}, recorded in {@code recorder} when it changes the data: for a cell whose block the
     * call did not write, so that the merge is the cell's only change and the undo point would otherwise
     * not hold it (#247). The capture is taken in the same game-thread task as the merge. A cell whose
     * block the call wrote is already recorded; pass a null recorder for it, since a second entry would
     * restore the old block and then put the new one back over it. Game thread only.
     */
    public static Outcome mergeRecorded(World world, BlockPos pos, @Nullable NBTTagCompound patch,
                                        @Nullable UndoPoints.Recorder recorder) {
        UndoPoints.Before was = recorder == null || patch == null || patch.isEmpty() ? null
            : recorder.capture(world, pos);
        Outcome outcome = merge(world, pos, patch);
        if (was != null && outcome == Outcome.APPLIED) {
            recorder.record(pos, was, world.getBlockState(pos));
        }
        return outcome;
    }

    /**
     * Sets the tile entity at {@code pos} to hold {@code tag}, as an undo puts back data it took before a
     * data-only write: set, not merged, so a field the write added that the old data lacked is gone again.
     * Game thread only.
     */
    public static Outcome replace(World world, BlockPos pos, NBTTagCompound tag) {
        TileEntity tileEntity = world.getTileEntity(pos);
        if (tileEntity == null) {
            return Outcome.NO_TILE_ENTITY;
        }
        NBTTagCompound before = tileEntity.writeToNBT(new NBTTagCompound());
        NBTTagCompound next = tag.copy();
        next.setInteger("x", pos.getX());
        next.setInteger("y", pos.getY());
        next.setInteger("z", pos.getZ());
        if (next.equals(before)) {
            return Outcome.UNCHANGED;
        }
        tileEntity.readFromNBT(next);
        tileEntity.markDirty();
        IBlockState state = world.getBlockState(pos);
        world.notifyBlockUpdate(pos, state, state, 3);
        return Outcome.APPLIED;
    }

    /**
     * Merges {@code patch} into the tile entity at {@code pos}. Game thread only.
     *
     * @return what happened; {@link Outcome#UNCHANGED} when the patch matched what was there
     */
    public static Outcome merge(World world, BlockPos pos, @Nullable NBTTagCompound patch) {
        TileEntity tileEntity = world.getTileEntity(pos);
        if (tileEntity == null) {
            return Outcome.NO_TILE_ENTITY;
        }
        if (patch == null || patch.isEmpty()) {
            return Outcome.UNCHANGED;
        }
        NBTTagCompound current = tileEntity.writeToNBT(new NBTTagCompound());
        NBTTagCompound before = current.copy();
        current.merge(patch);
        current.setInteger("x", pos.getX());
        current.setInteger("y", pos.getY());
        current.setInteger("z", pos.getZ());
        if (current.equals(before)) {
            return Outcome.UNCHANGED;
        }
        tileEntity.readFromNBT(current);
        tileEntity.markDirty();
        // What /blockdata does to get the new data to clients: a block update carries the tile
        // entity's update packet with it.
        IBlockState state = world.getBlockState(pos);
        world.notifyBlockUpdate(pos, state, state, 3);
        return Outcome.APPLIED;
    }
}
