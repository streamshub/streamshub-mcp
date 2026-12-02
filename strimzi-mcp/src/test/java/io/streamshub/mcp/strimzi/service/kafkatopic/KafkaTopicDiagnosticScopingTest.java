/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkatopic;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaExporterMetricsResponse;
import io.streamshub.mcp.strimzi.service.metrics.KafkaExporterMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The topic diagnostic gathers events and exporter metrics for the topic, not the whole cluster.
 */
@QuarkusTest
class KafkaTopicDiagnosticScopingTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @InjectMock
    KafkaExporterMetricsService exporterMetricsService;

    @InjectMock
    StrimziEventsService eventsService;

    @Inject
    KafkaTopicDiagnosticService diagnosticService;

    KafkaTopicDiagnosticScopingTest() {
    }

    @Test
    void testExporterMetricsAreFilteredToTheTopic() {
        List<String> completed = new ArrayList<>();
        diagnosticService.gatherExporterMetrics("kafka", "my-cluster", "orders.v1", completed, new ArrayList<>());

        verify(exporterMetricsService).getKafkaExporterMetrics("kafka", "my-cluster", "partitions",
            null, null, null, null, null, null, Map.of("topic", "orders.v1"));
        assertEquals(List.of("exporter_metrics"), completed);
    }

    @Test
    void testConsumerLagCoversTheTopicOverFifteenMinutesPerGroup() {
        List<String> completed = new ArrayList<>();
        diagnosticService.gatherConsumerLag("kafka", "my-cluster", "orders.v1", completed, new ArrayList<>(),
            new ArrayList<>());

        verify(exporterMetricsService).getKafkaExporterMetrics("kafka", "my-cluster", null,
            "kafka_consumergroup_lag", 15, null, null, null, "TOPIC", Map.of("topic", "orders.v1"));
        assertEquals(List.of("consumer_lag"), completed);
    }

    @Test
    void testEventsCoverTheKafkaTopicResource() {
        diagnosticService.gatherEvents("topics", "orders", "kafka", "my-cluster", new ArrayList<>(), new ArrayList<>());

        verify(eventsService).getKafkaTopicEvents(eq("topics"), eq("orders"), eq("kafka"), eq("my-cluster"), isNull());
    }

    @Test
    void testTruncatedConsumerLagIsDegraded() {
        // The per-group sum is computed from the samples under mcp.metrics.max-samples, so it is too low.
        when(exporterMetricsService.getKafkaExporterMetrics(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any())).thenReturn(consumerLag(1));
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        KafkaExporterMetricsResponse result = diagnosticService.gatherConsumerLag(
            "kafka", "my-cluster", "orders", completed, degraded, failed);

        assertNotNull(result, "The partial data is still returned");
        assertTrue(completed.isEmpty());
        assertEquals(List.of("consumer_lag: truncated at mcp.metrics.max-samples, the per-group sum is partial"),
            degraded);
        assertTrue(failed.isEmpty());
    }

    @Test
    void testCompleteConsumerLagIsCompleted() {
        when(exporterMetricsService.getKafkaExporterMetrics(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any())).thenReturn(consumerLag(null));
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();

        diagnosticService.gatherConsumerLag("kafka", "my-cluster", "orders", completed, degraded, new ArrayList<>());

        assertEquals(List.of("consumer_lag"), completed);
        assertTrue(degraded.isEmpty());
    }

    @Test
    void testConsumerLagErrorIsFailed() {
        when(exporterMetricsService.getKafkaExporterMetrics(any(), any(), any(), any(), any(), any(), any(), any(),
            any(), any())).thenThrow(new IllegalStateException("No metrics provider configured."));
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        KafkaExporterMetricsResponse result = diagnosticService.gatherConsumerLag(
            "kafka", "my-cluster", "orders", completed, degraded, failed);

        assertNull(result);
        assertTrue(completed.isEmpty());
        assertTrue(degraded.isEmpty());
        assertEquals(List.of("consumer_lag: No metrics provider configured."), failed);
    }

    private static KafkaExporterMetricsResponse consumerLag(final Integer truncatedAtLimit) {
        return KafkaExporterMetricsResponse.of("my-cluster", "kafka", "streamshub-pod-scraping", List.of(),
            List.of(MetricSample.of("kafka_consumergroup_lag", Map.of("topic", "orders", "consumergroup", "billing"),
                42.0)),
            null, AggregationLevel.TOPIC,
            truncatedAtLimit != null ? MetricsCompleteness.truncatedAt(truncatedAtLimit) : null);
    }
}
