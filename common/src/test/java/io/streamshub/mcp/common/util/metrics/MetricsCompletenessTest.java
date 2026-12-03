/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link MetricsCompleteness}.
 */
class MetricsCompletenessTest {

    MetricsCompletenessTest() {
        // default constructor for checkstyle
    }

    @Test
    @DisplayName("appendTo leaves the message unchanged for a complete result")
    void testAppendToCompleteLeavesMessageUnchanged() {
        assertEquals("Retrieved 3 samples", MetricsCompleteness.appendTo("Retrieved 3 samples", null));
        assertEquals("Retrieved 3 samples",
            MetricsCompleteness.appendTo("Retrieved 3 samples", MetricsCompleteness.COMPLETE));
        assertNull(MetricsCompleteness.flag(null));
        assertNull(MetricsCompleteness.flag(MetricsCompleteness.COMPLETE));
    }

    @Test
    @DisplayName("appendTo adds the truncation note first, then the other notes in order")
    void testAppendToTruncatedWithNotesAppendsAllInOrder() {
        MetricsCompleteness completeness = new MetricsCompleteness(5, List.of("Note one.", "Note two."));

        String message = MetricsCompleteness.appendTo("Retrieved 3 samples", completeness);

        assertTrue(message.startsWith("Retrieved 3 samples Results truncated at 5 samples per metric"), message);
        assertTrue(message.endsWith(" Note one. Note two."), message);
        assertEquals(Boolean.TRUE, MetricsCompleteness.flag(completeness));
    }

    @Test
    @DisplayName("notes appear without a truncated flag when no metric was cut")
    void testAppendToNotesOnlyIsNotFlaggedTruncated() {
        MetricsCompleteness completeness = new MetricsCompleteness(null, List.of("Note one."));

        assertEquals("Retrieved 3 samples. Note one.", MetricsCompleteness.appendTo("Retrieved 3 samples", completeness));
        assertNull(MetricsCompleteness.flag(completeness));
    }

    @Test
    @DisplayName("appendTo ends the message with a period before a note when it has none")
    void testAppendToSeparatesNotesFromUnterminatedMessage() {
        MetricsCompleteness completeness = new MetricsCompleteness(null, List.of("Note one."));

        assertEquals("Retrieved 3 samples from KafkaConnect 'mc'. Note one.",
            MetricsCompleteness.appendTo("Retrieved 3 samples from KafkaConnect 'mc'", completeness));
    }
}
