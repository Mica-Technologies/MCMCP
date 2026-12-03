package com.micatechnologies.minecraft.mcmcp.client.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * How a {@code client_screenshot views} call's frames are split over contact sheets. No Minecraft
 * class, so it is unit-tested on its own.
 *
 * <p>A sheet holds at most {@link #PER_SHEET} frames, the 3 x 3 the layout reads well at. More views
 * than that used to be refused outright, and a script that sent eleven found no sheet and never saw
 * why; now they go on as many sheets as they need, all from one trip of the player.
 */
final class ContactSheets {

    /** Frames on one sheet: this call's own view and eight more, 3 x 3. */
    static final int PER_SHEET = 9;

    /** Frames one call may ask for in all, its own view included. Bounds the trip and the disk. */
    static final int MAX_FRAMES = 32;

    private ContactSheets() {
    }

    /**
     * The frames, by index, on each sheet, in order: consecutive runs of up to {@link #PER_SHEET}.
     * None for no frames.
     */
    static List<List<Integer>> pages(int frames) {
        if (frames <= 0) {
            return Collections.emptyList();
        }
        List<List<Integer>> pages = new ArrayList<>();
        for (int start = 0; start < frames; start += PER_SHEET) {
            List<Integer> page = new ArrayList<>();
            for (int i = start; i < Math.min(frames, start + PER_SHEET); i++) {
                page.add(i);
            }
            pages.add(page);
        }
        return pages;
    }

    /**
     * The file name of sheet {@code page} (from 0) of {@code pages}: {@code <base>_sheet.png} when there
     * is one, as it always was, and {@code <base>_sheet_1.png}, {@code _2} ... when there are more.
     */
    static String fileName(String base, int page, int pages) {
        return pages <= 1 ? base + "_sheet.png" : base + "_sheet_" + (page + 1) + ".png";
    }
}
