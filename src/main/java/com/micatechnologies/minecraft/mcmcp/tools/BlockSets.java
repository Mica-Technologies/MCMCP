package com.micatechnologies.minecraft.mcmcp.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;
import net.minecraft.block.Block;
import net.minecraft.block.BlockBush;
import net.minecraft.block.BlockHugeMushroom;
import net.minecraft.block.BlockLeaves;
import net.minecraft.block.BlockLog;
import net.minecraft.block.material.Material;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.common.IPlantable;
import net.minecraftforge.common.IShearable;
import net.minecraftforge.fml.common.registry.ForgeRegistries;

/**
 * A caller's list of blocks to see through, resolved to the blocks it names (#230): exact ids as
 * before, patterns as {@link BlockPatterns} reads them ({@code minecraft:leaves*}, {@code *log*}, a bare
 * {@code biomesoplenty:} for a whole namespace), and presets ({@code @vegetation}).
 *
 * <p>Naming every leaf, log and plant of every mod by hand was the only way, and an id left out
 * silently turned tree tops into "ground". A pattern resolves against every block registered, once,
 * when the call starts; one that matches nothing is reported rather than refused, since a pattern for
 * a mod that is not installed here is not a mistake in the call.
 */
final class BlockSets {

    /** What a list resolved to. */
    static final class Resolved {
        final Set<Block> blocks = new HashSet<>();
        /** Patterns and presets that named no block here. */
        final List<String> unmatched = new ArrayList<>();
        /** The first exact id that is not registered, or null: that is refused, as before. */
        @Nullable
        String unknown;
    }

    /** The presets, for messages and descriptions. */
    static final String PRESETS = "@vegetation (leaves, logs, plants, crops, vines, mushroom blocks, snow layers "
        + "and snow blocks, of every mod)";

    private BlockSets() {
    }

    /** Resolves {@code entries}; see {@link Resolved#unknown} for an exact id that is not registered. */
    static Resolved resolve(List<String> entries) {
        Resolved resolved = new Resolved();
        List<String> patterns = new ArrayList<>();
        for (String raw : entries) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String entry = raw.trim();
            if (entry.startsWith("@")) {
                if (!"@vegetation".equalsIgnoreCase(entry)) {
                    resolved.unknown = entry;
                    return resolved;
                }
                int before = resolved.blocks.size();
                for (Block block : ForgeRegistries.BLOCKS.getValuesCollection()) {
                    if (vegetation(block)) {
                        resolved.blocks.add(block);
                    }
                }
                if (resolved.blocks.size() == before) {
                    resolved.unmatched.add(entry);
                }
            }
            else if (entry.endsWith(":") || entry.indexOf('*') >= 0 || entry.indexOf(':') < 0) {
                patterns.add(entry.endsWith(":") ? entry + "*" : entry);
            }
            else {
                Block block = BlockIds.resolve(entry);
                if (block == null) {
                    resolved.unknown = entry;
                    return resolved;
                }
                resolved.blocks.add(block);
            }
        }
        for (String pattern : patterns) {
            BlockPatterns matcher = BlockPatterns.of(Collections.singletonList(pattern));
            boolean any = false;
            for (Block block : ForgeRegistries.BLOCKS.getValuesCollection()) {
                ResourceLocation name = block.getRegistryName();
                if (name != null && matcher.matches(name.toString())) {
                    resolved.blocks.add(block);
                    any = true;
                }
            }
            if (!any) {
                resolved.unmatched.add(pattern);
            }
        }
        return resolved;
    }

    /**
     * Whether a block is growth on the ground rather than the ground: by what it is (leaves, a log, a
     * plant), its material, or failing those its name, so a mod's own leaves and logs are caught
     * without being listed.
     */
    static boolean vegetation(Block block) {
        Material material;
        try {
            material = block.getDefaultState().getMaterial();
        }
        catch (RuntimeException e) {
            return false;
        }
        if (material == Material.LEAVES || material == Material.PLANTS || material == Material.VINE
            || material == Material.CACTUS || material == Material.GOURD || material == Material.SNOW
            || material == Material.CRAFTED_SNOW || material == Material.WEB) {
            return true;
        }
        if (block instanceof BlockLeaves || block instanceof BlockLog || block instanceof BlockBush
            || block instanceof BlockHugeMushroom || block instanceof IPlantable || block instanceof IShearable) {
            return true;
        }
        ResourceLocation name = block.getRegistryName();
        if (name == null) {
            return false;
        }
        String path = name.getPath().toLowerCase(Locale.ROOT);
        if (path.contains("leaves") || path.contains("leaf") || path.contains("mushroom")) {
            return true;
        }
        // A mod's log that is not a BlockLog: wood by material, and named as a log, not a plank or a door.
        return material == Material.WOOD && (path.contains("log") || path.contains("trunk") || path.contains("bark"))
            && !path.contains("plank");
    }
}
