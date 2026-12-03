/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Unit tests for {@link CompletionCache}.
 */
class CompletionCacheTest {

    private CompletionCache cache;
    private AtomicInteger fetches;

    CompletionCacheTest() {
    }

    @BeforeEach
    void setUp() {
        cache = new CompletionCache();
        cache.cacheTtlSeconds = 60;
        fetches = new AtomicInteger();
    }

    @Test
    @DisplayName("A second lookup within the TTL is served from the cache")
    void testGetOrFetchWithinTtlFetchesOnce() {
        Supplier<List<String>> fetcher = counting(List.of("my-cluster"));

        List<String> first = cache.getOrFetch("kafka", fetcher);
        List<String> second = cache.getOrFetch("kafka", fetcher);

        assertEquals(List.of("my-cluster"), first);
        assertEquals(List.of("my-cluster"), second);
        assertEquals(1, fetches.get());
    }

    @Test
    @DisplayName("Entries are cached per key")
    void testGetOrFetchDifferentKeysFetchesEach() {
        cache.getOrFetch("kafka", counting(List.of("my-cluster")));

        List<String> topics = cache.getOrFetch("topic", counting(List.of("my-topic")));

        assertEquals(List.of("my-topic"), topics);
        assertEquals(2, fetches.get());
    }

    @Test
    @DisplayName("An expired entry is fetched again")
    void testGetOrFetchExpiredEntryFetchesAgain() {
        cache.cacheTtlSeconds = -1;
        cache.getOrFetch("kafka", counting(List.of("old-cluster")));

        List<String> result = cache.getOrFetch("kafka", counting(List.of("new-cluster")));

        assertEquals(List.of("new-cluster"), result);
        assertEquals(2, fetches.get());
    }

    @Test
    @DisplayName("A failing fetch returns an empty list and is not cached")
    void testGetOrFetchFetchThrowsReturnsEmptyAndRetriesNextTime() {
        List<String> failed = cache.getOrFetch("kafka", () -> {
            fetches.incrementAndGet();
            throw new KubernetesQueryException("forbidden", null);
        });

        List<String> retried = cache.getOrFetch("kafka", counting(List.of("my-cluster")));

        assertEquals(List.of(), failed);
        assertEquals(List.of("my-cluster"), retried);
        assertEquals(2, fetches.get());
    }

    private Supplier<List<String>> counting(final List<String> names) {
        return () -> {
            fetches.incrementAndGet();
            return names;
        };
    }
}
