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
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.service.metrics.MetricsQueryService;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.metrics.CruiseControlMetricsResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.Kafka;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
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
 * Unit tests for {@link CruiseControlMetricsService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CruiseControlMetricsServiceTest {

    CruiseControlMetricsServiceTest() {
        // default constructor for checkstyle
    }

    @Mock
    KubernetesResourceService k8sService;

    @Mock
    MetricsQueryService metricsQueryService;

    @Mock
    KafkaService kafkaService;

    @Captor
    ArgumentCaptor<List<PodTarget>> podTargetsCaptor;

    @Captor
    ArgumentCaptor<List<String>> metricNamesCaptor;

    private CruiseControlMetricsService cruiseControlMetricsService;

    @BeforeEach
    void setUp() throws Exception {
        cruiseControlMetricsService = new CruiseControlMetricsService();
        setField(cruiseControlMetricsService, "k8sService", k8sService);
        setField(cruiseControlMetricsService, "metricsQueryService", metricsQueryService);
        // The data-gap notes are computed by the real service from the stubbed accessors.
        when(metricsQueryService.completeness(anyBoolean(), any(), any(), any(), any(), any())).thenCallRealMethod();
        when(metricsQueryService.podsWithoutSamples(any(), any())).thenCallRealMethod();
        setField(cruiseControlMetricsService, "kafkaService", kafkaService);

        when(metricsQueryService.providerName()).thenReturn("pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of());
    }

    @Test
    void missingClusterNameThrows() {
        McpException ex = assertThrows(McpException.class,
            () -> cruiseControlMetricsService.getCruiseControlMetrics(
                "kafka", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Cluster name is required"));
    }

    @Test
    void clusterNotFoundThrows() {
        when(kafkaService.findKafkaCluster("kafka", "missing"))
            .thenThrow(new McpException("Kafka cluster 'missing' not found in namespace kafka", JsonRpcErrorCodes.RESOURCE_NOT_FOUND));

        McpException ex = assertThrows(McpException.class,
            () -> cruiseControlMetricsService.getCruiseControlMetrics(
                "kafka", "missing", null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("not found in namespace"));
    }

    @Test
    void emptyPodsReturnsEmptyResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of());

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("No Cruise Control pods"));
    }

    @Test
    void successfulMetricsRetrieval() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cruisecontrol_loadmonitor_monitored_partitions_percentage_value",
                Map.of("namespace", "kafka"), 0.99));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        assertEquals("kafka", response.namespace());
        assertEquals(1, response.sampleCount());
        assertEquals(1, response.metricCount());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        assertEquals("cruise-control|", regex.getValue().get("strimzi_io_component_type"));
    }

    @Test
    void truncatedQueryIsFlaggedInResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cruisecontrol_loadmonitor_monitored_partitions_percentage_value",
                Map.of("namespace", "kafka"), 0.99));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);
        when(metricsQueryService.reachedSampleLimit(samples)).thenReturn(true);
        when(metricsQueryService.maxSamples()).thenReturn(1);

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, null, null, null, null, null);

        assertEquals(Boolean.TRUE, response.truncated());
        assertTrue(response.message().contains("truncated at 1 samples"), response.message());
    }

    @Test
    @DisplayName("getCruiseControlMetrics says the pod-scraping provider ignored rangeMinutes")
    void testGetCruiseControlMetricsNotesIgnoredRangeOnPodScraping() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cruisecontrol_loadmonitor_monitored_partitions_percentage_value",
                Map.of("namespace", "kafka"), 0.99));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(samples);
        when(metricsQueryService.providerName()).thenReturn("streamshub-pod-scraping");

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, 30, null, null, null, null);

        assertTrue(response.message().endsWith("The pod-scraping metrics provider returns current values only: the requested time range was ignored."),
            response.message());
    }

    @Test
    void defaultsToSamplingCategory() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        assertEquals(List.of("sampling"), response.categories());
    }

    @Test
    void unknownCategoryThrows() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);

        McpException ex = assertThrows(McpException.class,
            () -> cruiseControlMetricsService.getCruiseControlMetrics(
                "kafka", "my-cluster", "invalid", null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Unknown metric category"));
    }

    @Test
    void explicitMetricNamesAreAccepted() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", null, "kafka_cruisecontrol_anomalydetector_balancedness_score_value",
            null, null, null, null, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), metricNamesCaptor.capture(),
            isNull(), isNull(), isNull(), isNull());
        assertTrue(metricNamesCaptor.getValue()
            .contains("kafka_cruisecontrol_anomalydetector_balancedness_score_value"));
    }

    @Test
    void rangeQueryParametersPassedThrough() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15)))
            .thenReturn(List.of());

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, 60, null, null, 15, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15));
    }

    @Test
    void nonCruiseControlPodsAreFilteredOut() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod ccPod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");
        Pod brokerPod = createPod("my-cluster-kafka-0", "kafka", StrimziConstants.ComponentTypes.KAFKA);

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(ccPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cruisecontrol_loadmonitor_monitored_partitions_percentage_value",
                Map.of("namespace", "kafka"), 0.99));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, null, null, null, null, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(podTargetsCaptor.capture(), anyMap(), anyMap(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        List<PodTarget> targets = podTargetsCaptor.getValue();
        assertEquals(1, targets.size());
        assertEquals("my-cluster-cruise-control-0", targets.getFirst().podName());
        assertEquals(1, response.sampleCount());
    }

    @Test
    void aggregationAlwaysClampedToCluster() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createCruiseControlPod("my-cluster-cruise-control-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        Map<String, String> podLabels = Map.of(
            ResourceLabels.STRIMZI_CLUSTER_LABEL, "my-cluster",
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
        when(k8sService.queryResourcesByLabels(eq(Pod.class), eq("kafka"), eq(podLabels)))
            .thenReturn(List.of(pod));

        CruiseControlMetricsResponse response = cruiseControlMetricsService.getCruiseControlMetrics(
            "kafka", "my-cluster", "sampling", null, null, null, null, null, "partition");

        assertEquals("cluster", response.aggregation());
    }

    private Kafka createKafka(final String name, final String namespace) {
        Kafka kafka = new Kafka();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        kafka.setMetadata(meta);
        return kafka;
    }

    private Pod createCruiseControlPod(final String name, final String namespace) {
        return createPod(name, namespace, StrimziConstants.ComponentTypes.KAFKA_CRUISE_CONTROL);
    }

    private Pod createPod(final String name, final String namespace, final String componentType) {
        Pod pod = new Pod();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        if (componentType != null) {
            meta.setLabels(Map.of(
                ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, componentType));
        }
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
    void testGetCruiseControlMetricsInvalidTimeRangeThrowsInvalidParams(final Integer rangeMinutes, final String startTime,
            final String endTime, final String expectedMessage) {
        McpException ex = assertThrows(McpException.class,
            () -> cruiseControlMetricsService.getCruiseControlMetrics("kafka", "my-cluster", null, null, rangeMinutes,
                startTime, endTime, null, null));

        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.getJsonRpcErrorCode());
        assertTrue(ex.getMessage().contains(expectedMessage), ex.getMessage());
        verifyNoInteractions(kafkaService);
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
