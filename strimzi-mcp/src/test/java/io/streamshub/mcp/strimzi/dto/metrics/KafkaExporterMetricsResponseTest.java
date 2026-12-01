/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.dto.metrics;

import io.streamshub.mcp.common.dto.metrics.AggregatedTimeSeries;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Kafka Exporter's {@code -1} lag placeholders must not lower the combined consumer lag.
 */
class KafkaExporterMetricsResponseTest {

    private static final String LAG = "kafka_consumergroup_lag";

    KafkaExporterMetricsResponseTest() {
    }

    @Test
    void uncommittedPartitionsAreLeftOutOfTheTopicSum() {
        List<MetricSample> samples = List.of(
            // billing committed on partitions 0 and 1, not on 2.
            lag("billing", "0", 10.0),
            lag("billing", "1", 5.0),
            lag("billing", "2", -1.0),
            // audit never committed on the topic.
            lag("audit", "0", -1.0),
            lag("audit", "1", -1.0),
            lag("audit", "2", -1.0));

        KafkaExporterMetricsResponse response = KafkaExporterMetricsResponse.of("my-cluster", "kafka",
            "streamshub-pod-scraping", List.of(), samples, null, AggregationLevel.TOPIC, null);

        assertEquals(List.of("audit", "billing"), response.consumerGroupsWithoutCommittedOffset());
        assertEquals(1, response.timeSeries().size(), "audit has no committed partition, so no lag series");
        AggregatedTimeSeries billing = response.timeSeries().getFirst();
        assertEquals(15.0, billing.summary().latest(), "The -1 of partition 2 is not subtracted");
        assertEquals(6, response.sampleCount(), "sample_count counts every sample retrieved");
        assertTrue(response.message().contains("consumer_groups_without_committed_offset"), response.message());
    }

    @Test
    void partitionLevelKeepsTheRawValues() {
        KafkaExporterMetricsResponse response = KafkaExporterMetricsResponse.of("my-cluster", "kafka",
            "streamshub-pod-scraping", List.of(),
            List.of(lag("billing", "0", 10.0), lag("billing", "1", -1.0)), null, AggregationLevel.PARTITION, null);

        assertNull(response.consumerGroupsWithoutCommittedOffset());
        assertEquals(2, response.timeSeries().size());
    }

    @Test
    void committedGroupsAreNotListed() {
        KafkaExporterMetricsResponse response = KafkaExporterMetricsResponse.of("my-cluster", "kafka",
            "streamshub-pod-scraping", List.of(),
            List.of(lag("billing", "0", 0.0), lag("billing", "1", 3.0)), null, AggregationLevel.TOPIC, null);

        assertNull(response.consumerGroupsWithoutCommittedOffset(), "Omitted when every partition has an offset");
        assertEquals(3.0, response.timeSeries().getFirst().summary().latest());
        assertFalse(response.message().contains("committed offset"), response.message());
    }

    private static MetricSample lag(final String group, final String partition, final double value) {
        return MetricSample.of(LAG, Map.of("topic", "orders", "consumergroup", group, "partition", partition), value);
    }
}
