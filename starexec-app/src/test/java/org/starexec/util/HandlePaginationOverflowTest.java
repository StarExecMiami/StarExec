package org.starexec.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A DataTables page length near Integer.MAX_VALUE must not overflow start + length. */
class HandlePaginationOverflowTest {

    private static List<Integer> tenItems() {
        List<Integer> items = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            items.add(i);
        }
        return items;
    }

    @Test
    void aHugePageLengthReturnsTheRestOfTheList() {
        List<Integer> page = Util.handlePagination(tenItems(), Comparator.naturalOrder(), 5, Integer.MAX_VALUE);
        assertEquals(List.of(5, 6, 7, 8, 9), page);
    }

    @Test
    void anOrdinaryPageIsUnchanged() {
        assertEquals(List.of(2, 3, 4), Util.handlePagination(tenItems(), Comparator.naturalOrder(), 2, 3));
        assertEquals(List.of(8, 9), Util.handlePagination(tenItems(), Comparator.naturalOrder(), 8, 5));
        assertEquals(List.of(), Util.handlePagination(tenItems(), Comparator.naturalOrder(), 10, 5));
    }
}
