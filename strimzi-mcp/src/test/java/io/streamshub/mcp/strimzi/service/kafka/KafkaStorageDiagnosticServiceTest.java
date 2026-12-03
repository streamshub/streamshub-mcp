/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.PodSummaryResponse;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.VolumeUsageResponse;
import io.streamshub.mcp.common.service.metrics.VolumeUsageService;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.config.metrics.KafkaMetricCategories;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcInfo;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaStorageDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaMetricsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziEventsResponse;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.metrics.KafkaMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link KafkaStorageDiagnosticService}.
 */
@QuarkusTest
class KafkaStorageDiagnosticServiceTest {

    private static final String NAMESPACE = "kafka";
    private static final String CLUSTER_NAME = "my-cluster";

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    KafkaNodePoolService nodePoolService;

    @InjectMock
    KafkaMetricsService metricsService;

    @InjectMock
    VolumeUsageService volumeUsageService;

    @InjectMock
    StrimziEventsService eventsService;

    @Inject
    KafkaStorageDiagnosticService diagnosticService;

    KafkaStorageDiagnosticServiceTest() {
    }

    @BeforeEach
    void setUp() {
        when(kafkaService.getCluster(NAMESPACE, CLUSTER_NAME)).thenReturn(
            new KafkaClusterResponse(CLUSTER_NAME, NAMESPACE, "Kafka", "4.2.0",
                "4.2.0", null, null, null, "Ready", List.of(), List.of(), null, null,
                false, true, null, false, null, 60L, "strimzi", null, null, null, List.of())
        );
        when(kafkaService.getClusterPvcs(NAMESPACE, CLUSTER_NAME)).thenReturn(
            KafkaPvcResponse.of(CLUSTER_NAME, NAMESPACE, List.of(
                KafkaPvcInfo.of("data-0", NAMESPACE, "Bound", "standard", "100Gi", "100Gi", "pvc-1", true)
            ))
        );
        when(kafkaService.getClusterPods(NAMESPACE, CLUSTER_NAME)).thenReturn(
            KafkaClusterPodsResponse.of(CLUSTER_NAME, NAMESPACE, PodSummaryResponse.of(NAMESPACE, List.of()))
        );
        when(nodePoolService.listNodePools(NAMESPACE, CLUSTER_NAME)).thenReturn(List.of());
        when(metricsService.getKafkaMetrics(eq(NAMESPACE), eq(CLUSTER_NAME), eq(KafkaMetricCategories.STORAGE), any(), any(), any(), any(), any(), any(), any())).thenReturn(
            KafkaMetricsResponse.empty(CLUSTER_NAME, NAMESPACE, "No storage metrics found")
        );
        when(eventsService.getEvents(eq(NAMESPACE), eq(CLUSTER_NAME), eq(StrimziConstants.KindValues.KAFKA), any())).thenReturn(
            StrimziEventsResponse.empty(CLUSTER_NAME, NAMESPACE)
        );
        when(volumeUsageService.getVolumeUsage(NAMESPACE, List.of("data-0"))).thenReturn(
            VolumeUsageResponse.of(List.of(VolumeUsageResponse.VolumeUsage.of("data-0", 90L, 100L)), null,
                "Volume usage for 1 PVCs"));
    }

    @Test
    void testThrowsWhenClusterNameNull() {
        assertThrows(McpException.class, () ->
            diagnosticService.diagnose(NAMESPACE, null, null, null, null, null, null, null));
    }

    @Test
    void testThrowsWhenClusterNotFound() {
        when(kafkaService.getCluster(NAMESPACE, "nonexistent")).thenThrow(
            new McpException("Kafka cluster 'nonexistent' not found", -32002)
        );
        assertThrows(McpException.class, () ->
            diagnosticService.diagnose(NAMESPACE, "nonexistent", null, null, null, null, null, null));
    }

    @Test
    void testFullWorkflowWithoutSampling() {
        KafkaStorageDiagnosticReport report = diagnosticService.diagnose(
            NAMESPACE, CLUSTER_NAME, null, null, null, null, null, null);

        assertNotNull(report);
        assertNotNull(report.cluster());
        assertEquals(CLUSTER_NAME, report.cluster().name());
        assertNotNull(report.pvcs());
        assertEquals(1, report.pvcs().pvcs().size());
        assertNotNull(report.pods());
        assertNotNull(report.nodePools());
        assertNotNull(report.storageMetrics());
        assertNotNull(report.events());
        assertNull(report.analysis());
        assertTrue(report.stepsCompleted().contains("cluster_status"));
        assertTrue(report.stepsCompleted().contains("pvcs"));
        assertTrue(report.stepsCompleted().contains("node_pools"));
        assertTrue(report.stepsCompleted().contains("pods"));
        assertTrue(report.stepsCompleted().contains("storage_metrics"));
        assertTrue(report.stepsCompleted().contains("events"));
        assertTrue(report.stepsCompleted().contains("volume_usage"));
        assertEquals(90.0, report.volumeUsage().volumes().getFirst().usagePercent());
        assertNull(report.stepsFailed(), "An empty steps_failed is left out, as in the other diagnostics");
        assertNull(report.stepsDegraded(), "An empty steps_degraded is left out");
        assertEquals("Kafka storage diagnostic completed: 7 steps succeeded", report.message());
        // Log size per broker (summed over partitions), not one series per topic partition.
        verify(metricsService).getKafkaMetrics(NAMESPACE, CLUSTER_NAME, KafkaMetricCategories.STORAGE,
            null, null, null, null, null, "BROKER", null);
    }

    @Test
    void testVolumeUsageWithoutStatsIsDegraded() {
        when(volumeUsageService.getVolumeUsage(NAMESPACE, List.of("data-0"))).thenReturn(
            VolumeUsageResponse.of(null, List.of("data-0"), "Volume usage needs a metrics provider that can query"
                + " the kubelet"));

        KafkaStorageDiagnosticReport report = diagnosticService.diagnose(
            NAMESPACE, CLUSTER_NAME, null, null, null, null, null, null);

        assertFalse(report.stepsCompleted().contains("volume_usage"),
            "A step that returned only part of its data is not listed as completed");
        assertEquals(List.of("volume_usage: no volume stats for 1 of 1 PVCs, see volume_usage.message"),
            report.stepsDegraded());
        assertEquals("Kafka storage diagnostic completed: 6 steps succeeded, 1 steps degraded", report.message());
    }

    @Test
    void testTruncatedStorageMetricsAreDegraded() {
        KafkaMetricsResponse truncated = KafkaMetricsResponse.of(CLUSTER_NAME, NAMESPACE, "streamshub-pod-scraping",
            List.of(KafkaMetricCategories.STORAGE),
            List.of(MetricSample.of("kafka_log_log_size", Map.of("pod", "my-cluster-broker-0"), 1024.0)),
            null, AggregationLevel.BROKER, MetricsCompleteness.truncatedAt(1));
        when(metricsService.getKafkaMetrics(eq(NAMESPACE), eq(CLUSTER_NAME), eq(KafkaMetricCategories.STORAGE), any(),
            any(), any(), any(), any(), any(), any())).thenReturn(truncated);

        KafkaStorageDiagnosticReport report = diagnosticService.diagnose(
            NAMESPACE, CLUSTER_NAME, null, null, null, null, null, null);

        assertFalse(report.stepsCompleted().contains("storage_metrics"),
            "A sum over a truncated sample set is not a completed step");
        assertEquals(List.of("storage_metrics: truncated at mcp.metrics.max-samples, the per-broker sum is partial"),
            report.stepsDegraded());
        assertEquals(Boolean.TRUE, report.storageMetrics().truncated(), "The partial metrics are still in the report");
        assertNull(report.stepsFailed());
        assertEquals("Kafka storage diagnostic completed: 6 steps succeeded, 1 steps degraded", report.message());
    }

    @Test
    void testVolumeUsageFailsWhenThePvcListFailed() {
        when(kafkaService.getClusterPvcs(NAMESPACE, CLUSTER_NAME)).thenThrow(new RuntimeException("forbidden"));

        KafkaStorageDiagnosticReport report = diagnosticService.diagnose(
            NAMESPACE, CLUSTER_NAME, null, null, null, null, null, null);

        assertFalse(report.stepsCompleted().contains("volume_usage"),
            "Without the PVC list the report must not read as \"the cluster has no PVCs\"");
        assertNull(report.volumeUsage());
        assertEquals(List.of("pvcs: forbidden", "volume_usage: PVC list unavailable, see the pvcs step"),
            report.stepsFailed());
        assertNull(report.stepsDegraded());
        assertEquals("Kafka storage diagnostic completed: 5 steps succeeded, 2 steps failed", report.message());
        verify(volumeUsageService, never()).getVolumeUsage(any(), any());
    }

    @Test
    void testClusterWithoutPvcsCompletesVolumeUsage() {
        // Ephemeral storage: the PVC step succeeds with an empty list, which is not a failure.
        when(kafkaService.getClusterPvcs(NAMESPACE, CLUSTER_NAME)).thenReturn(
            KafkaPvcResponse.of(CLUSTER_NAME, NAMESPACE, List.of()));
        when(volumeUsageService.getVolumeUsage(NAMESPACE, List.of())).thenReturn(
            VolumeUsageResponse.of(null, null, "No PersistentVolumeClaims to check"));

        KafkaStorageDiagnosticReport report = diagnosticService.diagnose(
            NAMESPACE, CLUSTER_NAME, null, null, null, null, null, null);

        assertTrue(report.stepsCompleted().contains("pvcs"));
        assertTrue(report.stepsCompleted().contains("volume_usage"));
        assertNull(report.stepsDegraded());
        assertNull(report.stepsFailed());
        assertEquals("Kafka storage diagnostic completed: 7 steps succeeded", report.message());
    }
}
