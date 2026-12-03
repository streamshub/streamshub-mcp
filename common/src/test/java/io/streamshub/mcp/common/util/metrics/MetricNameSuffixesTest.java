/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link MetricNameSuffixes}.
 */
class MetricNameSuffixesTest {

    MetricNameSuffixesTest() {
    }

    @Test
    @DisplayName("A rate-converted name maps back to its counter name")
    void testToTotalRateNameReturnsCounterName() {
        assertEquals("kafka_server_messages_in_total",
            MetricNameSuffixes.toTotal("kafka_server_messages_in_rate_per_second"));
    }

    @Test
    @DisplayName("A counter name maps to its rate-converted name")
    void testToRateCounterNameReturnsRateName() {
        assertEquals("kafka_server_messages_in_rate_per_second",
            MetricNameSuffixes.toRate("kafka_server_messages_in_total"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"jvm_memory_used_bytes", "kafka_server_messages_in_total", "rate_per_second_suffix"})
    @DisplayName("A name that is not rate-converted has no counter spelling")
    void testToTotalNotRateNameReturnsNull(final String name) {
        assertNull(MetricNameSuffixes.toTotal(name));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"jvm_memory_used_bytes", "kafka_server_messages_in_rate_per_second", "total_suffix"})
    @DisplayName("A name that is not a counter has no rate spelling")
    void testToRateNotCounterNameReturnsNull(final String name) {
        assertNull(MetricNameSuffixes.toRate(name));
    }
}
