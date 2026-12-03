package com.micatechnologies.minecraft.mcmcp.regions;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StateFilterTest {

    @Test
    void anIdPatternTakesEveryStateOfTheBlock() {
        StateFilter filter = new StateFilter(null, "csm:panel");
        assertTrue(filter.accepts("minecraft:air", "csm:panel[facing=north]"));
        assertFalse(filter.accepts("minecraft:air", "csm:panels[facing=north]"));
    }

    @Test
    void aStarMatchesAnyRunInTheIdAndThePatternsAreAnded() {
        StateFilter filter = new StateFilter("csm:kiddesmoke*", "csm:kiddesmoke*");
        assertTrue(filter.accepts("csm:kiddesmoke", "csm:kiddesmoke_on[state=1]"));
        assertFalse(filter.accepts("csm:kiddesmoke", "minecraft:stone"));
        assertFalse(filter.accepts("minecraft:stone", "csm:kiddesmoke"));
    }

    @Test
    void aPatternWithAStateInItIsMatchedAgainstTheWholeStateText() {
        StateFilter filter = new StateFilter(null, "minecraft:stone[variant=granite]");
        assertTrue(filter.accepts("x", "minecraft:stone[variant=granite]"));
        assertFalse(filter.accepts("x", "minecraft:stone[variant=diorite]"));
    }

    @Test
    void anUnloadedCellPassesOnlyWhenNothingIsAskedOfWhatItHolds() {
        assertTrue(new StateFilter("a:b", null).accepts("a:b", null));
        assertFalse(new StateFilter(null, "a:b").accepts("a:b", null));
        assertTrue(new StateFilter(" ", "").isEmpty());
    }
}
