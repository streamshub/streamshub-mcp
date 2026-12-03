/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.metrics;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.quarkiverse.mcp.server.JsonRpcErrorCodes;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.service.metrics.MetricsQueryService;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaConnectMetricsResponse;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.connect.KafkaConnect;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
/**
 * Unit tests for {@link KafkaConnectMetricsService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KafkaConnectMetricsServiceTest {

    KafkaConnectMetricsServiceTest() {
    }

    @Mock
    KubernetesResourceService k8sService;

    @Mock
    MetricsQueryService metricsQueryService;

    @Mock
    KafkaConnectService kafkaConnectService;

    private KafkaConnectMetricsService kafkaConnectMetricsService;

    @BeforeEach
    void setUp() throws Exception {
        kafkaConnectMetricsService = new KafkaConnectMetricsService();
        setField(kafkaConnectMetricsService, "k8sService", k8sService);
        setField(kafkaConnectMetricsService, "metricsQueryService", metricsQueryService);
        // The data-gap notes are computed by the real service from the stubbed accessors.
        when(metricsQueryService.completeness(anyBoolean(), any(), any(), any(), any(), any())).thenCallRealMethod();
        when(metricsQueryService.podsWithoutSamples(any(), any())).thenCallRealMethod();
        setField(kafkaConnectMetricsService, "kafkaConnectService", kafkaConnectService);

        when(metricsQueryService.providerName()).thenReturn("pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of());
    }

    /**
     * Verify missing connect name throws.
     */
    @Test
    void missingConnectNameThrows() {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaConnectMetricsService.getKafkaConnectMetrics(
                "kafka", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("KafkaConnect name is required"));
    }

    /**
     * Verify connect not found throws.
     */
    @Test
    void connectNotFoundThrows() {
        when(kafkaConnectService.findKafkaConnect("kafka", "missing"))
            .thenThrow(new McpException("KafkaConnect cluster 'missing' not found in namespace kafka", JsonRpcErrorCodes.RESOURCE_NOT_FOUND));

        McpException ex = assertThrows(McpException.class,
            () -> kafkaConnectMetricsService.getKafkaConnectMetrics(
                "kafka", "missing", null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("not found in namespace"));
    }

    /**
     * Verify empty pods returns empty response.
     */
    @Test
    void emptyPodsReturnsEmptyResponse() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of());

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("No KafkaConnect pods"));
    }

    /**
     * Verify successful metrics retrieval.
     */
    @Test
    void successfulMetricsRetrieval() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_connect_worker_connector_count",
                Map.of("namespace", "kafka"), 2.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-connect", response.connectName());
        assertEquals("kafka", response.namespace());
        assertEquals(1, response.sampleCount());
        assertEquals(1, response.metricCount());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        assertEquals(Map.of("strimzi_io_kind", "KafkaConnect|"), regex.getValue());
    }

    @Test
    void truncatedQueryIsFlaggedInResponse() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_connect_worker_connector_count",
                Map.of("namespace", "kafka"), 2.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);
        when(metricsQueryService.reachedSampleLimit(samples)).thenReturn(true);
        when(metricsQueryService.maxSamples()).thenReturn(1);

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, null, null, null, null, null);

        assertEquals(Boolean.TRUE, response.truncated());
        assertTrue(response.message().contains("truncated at 1 samples"), response.message());
    }

    /**
     * Verify defaults to worker category.
     */
    @Test
    void defaultsToWorkerCategory() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-connect", response.connectName());
    }

    /**
     * Verify unknown category throws.
     */
    @Test
    void unknownCategoryThrows() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);

        McpException ex = assertThrows(McpException.class,
            () -> kafkaConnectMetricsService.getKafkaConnectMetrics(
                "kafka", "my-connect", "invalid", null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Unknown metric category"));
    }

    /**
     * Verify explicit metric names are accepted.
     */
    @Test
    void explicitMetricNamesAreAccepted() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", null, "kafka_connect_worker_connector_count,custom_metric",
            null, null, null, null, null);

        assertNotNull(response);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> metricNames = ArgumentCaptor.forClass(List.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), metricNames.capture(),
            isNull(), isNull(), isNull(), isNull());
        assertTrue(metricNames.getValue().containsAll(List.of("kafka_connect_worker_connector_count", "custom_metric")),
            "explicit metric names must reach the query: " + metricNames.getValue());
    }

    /**
     * Verify range query parameters are passed through.
     */
    @Test
    void rangeQueryParametersPassedThrough() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15)))
            .thenReturn(List.of());

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, 60, null, null, 15, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15));
    }

    /**
     * Verify aggregation is clamped to cluster for worker category.
     */
    @Test
    void aggregationClampedToClusterForWorkerCategory() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, null, null, null, null, "broker");

        assertEquals("cluster", response.aggregation());
    }

    /**
     * Verify aggregation is clamped to cluster for default category.
     */
    @Test
    void aggregationClampedToClusterForDefaultCategory() {
        KafkaConnect connect = createConnect("my-connect", "kafka");
        Pod connectPod = createConnectPod("my-connect-connect-0", "kafka", "my-connect");

        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(connect);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(connectPod));

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", null, null, null, null, null, null, null);

        assertEquals("cluster", response.aggregation());
    }

    @Test
    @DisplayName("getKafkaConnectMetrics names the worker that returned no samples")
    void testGetKafkaConnectMetricsNotesWorkerWithoutSamples() {
        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(createConnect("my-connect", "kafka"));
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap()))
            .thenReturn(List.of(createConnectPod("my-connect-connect-0", "kafka", "my-connect"),
                createConnectPod("my-connect-connect-1", "kafka", "my-connect")));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(List.of(MetricSample.of("kafka_connect_worker_connector_count",
                Map.of("namespace", "kafka", "pod", "my-connect-connect-0"), 2.0)));

        KafkaConnectMetricsResponse response = kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, null, null, null, null, null);

        assertTrue(response.message().contains("No samples from 1 of 2 pods (kafka/my-connect-connect-1)"),
            response.message());
    }

    @Test
    @DisplayName("getKafkaConnectMetrics selects only worker pods, not the build pod")
    void testGetKafkaConnectMetricsSelectsWorkerPodsOnly() {
        when(kafkaConnectService.findKafkaConnect("kafka", "my-connect"))
            .thenReturn(createConnect("my-connect", "kafka"));
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), anyMap())).thenReturn(List.of());

        kafkaConnectMetricsService.getKafkaConnectMetrics(
            "kafka", "my-connect", "worker", null, null, null, null, null, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(k8sService).queryResourcesByLabels(eq(Pod.class), eq("kafka"), labels.capture());
        assertEquals(StrimziConstants.ComponentTypes.KAFKA_CONNECT,
            labels.getValue().get(ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL));
    }

    private KafkaConnect createConnect(final String name, final String namespace) {
        KafkaConnect connect = new KafkaConnect();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        connect.setMetadata(meta);
        return connect;
    }

    private Pod createConnectPod(final String name, final String namespace, final String clusterName) {
        Pod pod = new Pod();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        meta.setLabels(Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName,
            ResourceLabels.STRIMZI_KIND_LABEL, StrimziConstants.KindValues.KAFKA_CONNECT,
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CONNECT));
        pod.setMetadata(meta);
        return pod;
    }

    @ParameterizedTest(name = "rangeMinutes={0}, startTime={1}, endTime={2}")
    @CsvSource(nullValues = "null", value = {
        "30,   2026-01-01T10:00:00Z, 2026-01-01T11:00:00Z, Cannot specify both rangeMinutes",
        "null, 2026-01-01T10:00:00Z, null,                 Both startTime and endTime must be specified",
        "null, null,                 2026-01-01T11:00:00Z, Both startTime and endTime must be specified",
        "null, 2026-01-01T11:00:00Z, 2026-01-01T10:00:00Z, startTime must be before endTime",
        "null, 2026-01-01T10:00:00Z, 2026-01-01T10:00:00Z, startTime must be before endTime",
        "0,    null,                 null,                 rangeMinutes must be a positive integer",
        "-5,   null,                 null,                 rangeMinutes must be a positive integer"
    })
    @DisplayName("An invalid time range is rejected with INVALID_PARAMS before any lookup or query")
    void testGetKafkaConnectMetricsInvalidTimeRangeThrowsInvalidParams(final Integer rangeMinutes, final String startTime,
            final String endTime, final String expectedMessage) {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaConnectMetricsService.getKafkaConnectMetrics("kafka", "my-connect", null, null, rangeMinutes,
                startTime, endTime, null, null));

        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.getJsonRpcErrorCode());
        assertTrue(ex.getMessage().contains(expectedMessage), ex.getMessage());
        verifyNoInteractions(kafkaConnectService);
        verify(metricsQueryService, never())
            .queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any());
    }

    private static void setField(final Object target, final String fieldName,
                                  final Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
