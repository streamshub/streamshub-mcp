/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util;

import io.streamshub.mcp.common.dto.PaginatedResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link PaginationUtils}.
 */
class PaginationUtilsTest {

    PaginationUtilsTest() {
    }

    @Test
    void defaultOffsetAndLimit() {
        List<String> items = List.of("a", "b", "c");

        PaginatedResponse<String> result = PaginationUtils.paginate(items, null, null, 100, 5000);

        assertEquals(3, result.items().size());
        assertEquals(3, result.total());
        assertEquals(0, result.offset());
        assertEquals(100, result.limit());
        assertFalse(result.hasMore());
    }

    @Test
    void customOffsetAndLimit() {
        List<String> items = IntStream.range(0, 20).mapToObj(i -> "item-" + i).toList();

        PaginatedResponse<String> result = PaginationUtils.paginate(items, 5, 3, 100, 5000);

        assertEquals(3, result.items().size());
        assertEquals("item-5", result.items().get(0));
        assertEquals("item-7", result.items().get(2));
        assertEquals(20, result.total());
        assertEquals(5, result.offset());
        assertEquals(3, result.limit());
        assertTrue(result.hasMore());
    }

    @Test
    void offsetBeyondTotalReturnsEmptyPage() {
        List<String> items = List.of("a", "b");

        PaginatedResponse<String> result = PaginationUtils.paginate(items, 10, 5, 100, 5000);

        assertTrue(result.items().isEmpty());
        assertEquals(2, result.total());
        assertFalse(result.hasMore());
    }

    @Test
    void negativeOffsetClampedToZero() {
        List<String> items = List.of("a", "b", "c");

        PaginatedResponse<String> result = PaginationUtils.paginate(items, -5, null, 100, 5000);

        assertEquals(0, result.offset());
        assertEquals(3, result.items().size());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -3})
    @DisplayName("A limit below 1 is raised to 1, so a page always makes progress")
    void testPaginateNonPositiveLimitReturnsOneItemPage(final int limit) {
        List<String> items = List.of("a", "b", "c");

        PaginatedResponse<String> result = PaginationUtils.paginate(items, 1, limit, 100, 5000);

        assertEquals(List.of("b"), result.items());
        assertEquals(1, result.limit());
        assertTrue(result.hasMore());
    }

    @Test
    void hasMoreBoundary() {
        List<String> items = IntStream.range(0, 10).mapToObj(i -> "item-" + i).toList();

        PaginatedResponse<String> exactFit = PaginationUtils.paginate(items, 0, 10, 100, 5000);
        assertFalse(exactFit.hasMore());

        PaginatedResponse<String> oneShort = PaginationUtils.paginate(items, 0, 9, 100, 5000);
        assertTrue(oneShort.hasMore());
    }

    @Test
    void maxListSizeTruncationReportsRealTotalAndFlag() {
        List<String> items = new ArrayList<>(IntStream.range(0, 200).mapToObj(i -> "item-" + i).toList());

        PaginatedResponse<String> result = PaginationUtils.paginate(items, 0, 50, 100, 100);

        assertEquals(200, result.total(), "total must be the real size, not the capped size");
        assertEquals(Boolean.TRUE, result.truncated());
        assertEquals(50, result.items().size());
        assertTrue(result.hasMore());
    }

    @Test
    void lastPageOfTruncatedListHasNoMoreButStaysTruncated() {
        List<String> items = new ArrayList<>(IntStream.range(0, 200).mapToObj(i -> "item-" + i).toList());

        PaginatedResponse<String> result = PaginationUtils.paginate(items, 50, 50, 100, 100);

        assertEquals(50, result.items().size());
        assertEquals("item-99", result.items().get(49));
        assertFalse(result.hasMore());
        assertEquals(200, result.total());
        assertEquals(Boolean.TRUE, result.truncated());
    }

    @Test
    void untruncatedListOmitsTruncatedFlag() {
        PaginatedResponse<String> result = PaginationUtils.paginate(List.of("a", "b"), null, null, 100, 5000);

        assertEquals(null, result.truncated());
    }

    @Test
    void emptyInputList() {
        PaginatedResponse<String> result = PaginationUtils.paginate(List.of(), null, null, 100, 5000);

        assertTrue(result.items().isEmpty());
        assertEquals(0, result.total());
        assertFalse(result.hasMore());
    }

    @Test
    void offsetPlusLimitOverflowReturnsEmptyPageWithoutThrowing() {
        List<String> items = List.of("a", "b", "c");

        PaginatedResponse<String> result =
            PaginationUtils.paginate(items, Integer.MAX_VALUE - 1, Integer.MAX_VALUE, 100, 5000);

        assertTrue(result.items().isEmpty());
        assertEquals(3, result.total());
        assertFalse(result.hasMore());
    }
}
