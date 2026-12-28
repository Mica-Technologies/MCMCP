package com.micatechnologies.minecraft.mcmcp.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The stand-in for a world's tile entity list answers as the list it replaces (#269). */
class IndexedListTest {

    private static IndexedList<Object> filled(int count) {
        IndexedList<Object> list = new IndexedList<>(Collections.emptyList());
        for (int i = 0; i < count; i++) {
            list.add(new Object());
        }
        return list;
    }

    private static void ask(IndexedList<Object> list, int times) {
        for (int i = 0; i < times; i++) {
            list.contains(new Object());
        }
    }

    @Test
    void a_run_of_lookups_is_answered_from_the_set_and_additions_keep_it_in_step() {
        IndexedList<Object> list = filled(1000);
        ask(list, IndexedList.SCANS_BEFORE_INDEX + 1);
        assertTrue(list.isIndexed());
        Object added = new Object();
        assertFalse(list.contains(added));
        list.add(added);
        assertTrue(list.isIndexed(), "the pending pass adds after every miss");
        assertTrue(list.contains(added));
    }

    @Test
    void every_way_to_change_the_list_is_seen_by_the_next_lookup() {
        for (int way = 0; way < 12; way++) {
            IndexedList<Object> list = filled(1000);
            ask(list, IndexedList.SCANS_BEFORE_INDEX + 1);
            Object gone = list.get(500);
            Object in = new Object();
            switch (way) {
                case 0: list.remove(gone); break;
                case 1: list.remove(500); break;
                case 2: list.removeAll(Collections.singleton(gone)); break;
                case 3: list.removeIf(o -> o == gone); break;
                case 4: list.clear(); break;
                case 5: list.set(500, in); break;
                case 6: list.replaceAll(o -> o == gone ? in : o); break;
                case 7: {
                    for (Iterator<Object> it = list.iterator(); it.hasNext(); ) {
                        if (it.next() == gone) {
                            it.remove();
                        }
                    }
                    break;
                }
                case 8: {
                    ListIterator<Object> it = list.listIterator(500);
                    it.next();
                    it.set(in);
                    break;
                }
                case 9: list.subList(500, 501).set(0, in); break;
                case 10: list.subList(500, 501).clear(); break;
                default: list.retainAll(Collections.singleton(list.get(0))); break;
            }
            for (int i = 0; i < 8; i++) {
                assertFalse(list.contains(gone), "way " + way + ", lookup " + i);
                assertEquals(new ArrayList<>(list).contains(in), list.contains(in), "way " + way);
            }
        }
    }

    @Test
    void an_element_with_its_own_equals_is_found_as_an_array_list_finds_it() {
        IndexedList<Object> list = filled(1000);
        list.add(new String("same words"));
        ask(list, IndexedList.SCANS_BEFORE_INDEX + 1);
        assertTrue(list.contains(new String("same words")));
        assertFalse(list.contains("other words"));
    }

    @Test
    void random_use_always_matches_an_array_list() {
        Random random = new Random(269);
        IndexedList<Object> list = filled(600);
        List<Object> plain = new ArrayList<>(list);
        List<Object> known = new ArrayList<>(list);
        for (int step = 0; step < 20_000; step++) {
            Object one = known.get(random.nextInt(known.size()));
            switch (random.nextInt(12)) {
                case 0: {
                    Object made = new Object();
                    known.add(made);
                    list.add(made);
                    plain.add(made);
                    break;
                }
                case 1:
                    assertEquals(plain.remove(one), list.remove(one));
                    break;
                case 2:
                    list.forgetIndex();
                    break;
                default:
                    assertEquals(plain.contains(one), list.contains(one), "step " + step);
            }
        }
        assertEquals(plain, list);
    }

    @Test
    void lookups_are_counted_once() {
        IndexedList<Object> list = filled(10);
        ask(list, 7);
        assertEquals(7, list.takeLookups());
        assertEquals(0, list.takeLookups());
    }
}
