package com.micatechnologies.minecraft.mcmcp.client.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ContactSheetsTest {

    @Test
    void upToNineFramesGoOnOneSheetUnderItsOldName() {
        List<List<Integer>> pages = ContactSheets.pages(9);
        assertEquals(1, pages.size());
        assertEquals(9, pages.get(0).size());
        assertEquals("shots_sheet.png", ContactSheets.fileName("shots", 0, 1));
    }

    @Test
    void elevenFramesGoOnTwoNumberedSheetsInOrder() {
        // The script that sent its own view and ten more, and found no sheet.
        List<List<Integer>> pages = ContactSheets.pages(11);
        assertEquals(2, pages.size());
        assertEquals(Arrays.asList(0, 1, 2, 3, 4, 5, 6, 7, 8), pages.get(0));
        assertEquals(Arrays.asList(9, 10), pages.get(1));
        assertEquals("shots_sheet_1.png", ContactSheets.fileName("shots", 0, 2));
        assertEquals("shots_sheet_2.png", ContactSheets.fileName("shots", 1, 2));
    }

    @Test
    void everyFrameIsOnExactlyOneSheetAndNoSheetIsOverFull() {
        for (int frames = 1; frames <= ContactSheets.MAX_FRAMES; frames++) {
            int seen = 0;
            for (List<Integer> page : ContactSheets.pages(frames)) {
                assertTrue(page.size() >= 1 && page.size() <= ContactSheets.PER_SHEET);
                for (int index : page) {
                    assertEquals(seen++, index);
                }
            }
            assertEquals(frames, seen);
        }
    }

    @Test
    void noFramesMakeNoSheets() {
        assertTrue(ContactSheets.pages(0).isEmpty());
    }

    @Test
    void theMostViewsACallTakesIsBoundedByTheFrameLimit() {
        assertEquals(ContactSheets.MAX_FRAMES - 1, ClientDebugTools.MAX_VIEWS);
    }
}
