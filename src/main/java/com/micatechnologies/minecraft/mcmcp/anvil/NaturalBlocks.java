package com.micatechnologies.minecraft.mcmcp.anvil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which blocks are terrain, for an import's or a regeneration's {@code keep} rule (#260).
 *
 * <p>A whole-chunk write replaces everything in the chunk. Over open land that is the point; over a
 * chunk someone built in it destroys the build. So before a chunk is replaced, what it holds now is
 * read, and a chunk holding any block that is not natural terrain is kept (skipped, or the whole call
 * refused). Natural is a built-in list of vanilla terrain, plus what the caller adds: exact names or
 * {@code modid:*} style patterns for a pack's own stone, ores and plants.
 *
 * <p>Pure: names in, a yes or no out.
 */
public final class NaturalBlocks {

    /** The most patterns a caller may add. */
    public static final int MAX_EXTRA = 256;

    /** Vanilla blocks that world generation places on its own, in any dimension. */
    static final Set<String> BUILT_IN = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "minecraft:air", "minecraft:stone", "minecraft:grass", "minecraft:dirt", "minecraft:bedrock",
        "minecraft:flowing_water", "minecraft:water", "minecraft:flowing_lava", "minecraft:lava", "minecraft:sand",
        "minecraft:gravel", "minecraft:gold_ore", "minecraft:iron_ore", "minecraft:coal_ore", "minecraft:log",
        "minecraft:log2", "minecraft:leaves", "minecraft:leaves2", "minecraft:sandstone", "minecraft:red_sandstone",
        "minecraft:tallgrass", "minecraft:deadbush", "minecraft:yellow_flower", "minecraft:red_flower",
        "minecraft:brown_mushroom", "minecraft:red_mushroom", "minecraft:lapis_ore", "minecraft:diamond_ore",
        "minecraft:redstone_ore", "minecraft:lit_redstone_ore", "minecraft:emerald_ore", "minecraft:quartz_ore",
        "minecraft:snow_layer", "minecraft:snow", "minecraft:ice", "minecraft:packed_ice", "minecraft:cactus",
        "minecraft:clay", "minecraft:reeds", "minecraft:pumpkin", "minecraft:melon_block", "minecraft:vine",
        "minecraft:waterlily", "minecraft:mycelium", "minecraft:hardened_clay", "minecraft:stained_hardened_clay",
        "minecraft:double_plant", "minecraft:obsidian", "minecraft:monster_egg", "minecraft:brown_mushroom_block",
        "minecraft:red_mushroom_block", "minecraft:netherrack", "minecraft:soul_sand", "minecraft:glowstone",
        "minecraft:magma", "minecraft:end_stone", "minecraft:cocoa", "minecraft:chorus_plant",
        "minecraft:chorus_flower")));

    private final Set<String> exact = new HashSet<>();
    private final List<Pattern> patterns = new ArrayList<>();

    private NaturalBlocks() {
    }

    /**
     * The built-in list plus {@code extra}: each an exact registry name ({@code mod:block}) or a
     * pattern with {@code *} for any run of characters ({@code mod:*}, {@code mod:*_ore}).
     *
     * @throws IllegalArgumentException with a message for the caller when one is not a name or pattern
     */
    public static NaturalBlocks of(List<String> extra) {
        if (extra.size() > MAX_EXTRA) {
            throw new IllegalArgumentException("'natural' takes at most " + MAX_EXTRA + " names or patterns.");
        }
        NaturalBlocks natural = new NaturalBlocks();
        natural.exact.addAll(BUILT_IN);
        for (String given : extra) {
            String name = given == null ? "" : given.trim().toLowerCase(Locale.ROOT);
            if (!name.matches("[a-z0-9_.*-]+:[a-z0-9_./*-]+") || name.length() > 128) {
                throw new IllegalArgumentException("'" + given + "' in 'natural' is not a block name or a pattern "
                    + "like 'mod:*' or 'mod:*_ore'.");
            }
            if (name.indexOf('*') < 0) {
                natural.exact.add(name);
                continue;
            }
            StringBuilder regex = new StringBuilder();
            for (String part : name.split("\\*", -1)) {
                if (regex.length() > 0 || name.startsWith("*")) {
                    regex.append(".*");
                }
                regex.append(Pattern.quote(part));
            }
            natural.patterns.add(Pattern.compile(regex.toString().replace("\\Q\\E", "")));
        }
        return natural;
    }

    /** Whether a block, by registry name, is terrain. */
    public boolean isNatural(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (exact.contains(lower)) {
            return true;
        }
        for (Pattern pattern : patterns) {
            if (pattern.matcher(lower).matches()) {
                return true;
            }
        }
        return false;
    }
}
