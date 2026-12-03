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
import io.streamshub.mcp.strimzi.dto.metrics.KafkaExporterMetricsResponse;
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
 * Unit tests for {@link KafkaExporterMetricsService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KafkaExporterMetricsServiceTest {

    KafkaExporterMetricsServiceTest() {
        // default constructor for checkstyle
    }

    @Mock
    KubernetesResourceService k8sService;

    @Mock
    MetricsQueryService metricsQueryService;

    @Mock
    KafkaService kafkaService;

    private KafkaExporterMetricsService kafkaExporterMetricsService;

    @BeforeEach
    void setUp() throws Exception {
        kafkaExporterMetricsService = new KafkaExporterMetricsService();
        setField(kafkaExporterMetricsService, "k8sService", k8sService);
        setField(kafkaExporterMetricsService, "metricsQueryService", metricsQueryService);
        // The data-gap notes are computed by the real service from the stubbed accessors.
        when(metricsQueryService.completeness(anyBoolean(), any(), any(), any(), any(), any())).thenCallRealMethod();
        when(metricsQueryService.podsWithoutSamples(any(), any())).thenCallRealMethod();
        setField(kafkaExporterMetricsService, "kafkaService", kafkaService);

        when(metricsQueryService.providerName()).thenReturn("pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of());
    }

    @Test
    void missingClusterNameThrows() {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaExporterMetricsService.getKafkaExporterMetrics(
                "kafka", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Cluster name is required"));
    }

    @Test
    void clusterNotFoundThrows() {
        when(kafkaService.findKafkaCluster("kafka", "missing"))
            .thenThrow(new McpException("Kafka cluster 'missing' not found in namespace kafka", JsonRpcErrorCodes.RESOURCE_NOT_FOUND));

        McpException ex = assertThrows(McpException.class,
            () -> kafkaExporterMetricsService.getKafkaExporterMetrics(
                "kafka", "missing", null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("not found in namespace"));
    }

    @Test
    void emptyPodsReturnsEmptyResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of());

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("No Kafka Exporter pods"));
    }

    @Test
    void successfulMetricsRetrieval() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_consumergroup_lag",
                Map.of("namespace", "kafka"), 42.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        assertEquals("kafka", response.namespace());
        assertEquals(1, response.sampleCount());
        assertEquals(1, response.metricCount());

        // Broker and Cruise Control pods share process_* and jvm_* names; only the exporter is queried.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> matchers = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), matchers.capture(), regex.capture(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        assertEquals(Map.of("namespace", "kafka", "strimzi_io_cluster", "my-cluster"), matchers.getValue());
        // A series without the label (no labelmap relabeling) still matches.
        assertEquals(Map.of("strimzi_io_component_type", "kafka-exporter|"), regex.getValue());
    }

    @Test
    void truncatedQueryIsFlaggedInResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));
        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_consumergroup_lag", Map.of("namespace", "kafka"), 42.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);
        when(metricsQueryService.reachedSampleLimit(samples)).thenReturn(true);
        when(metricsQueryService.maxSamples()).thenReturn(1);

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, null, null, null, null, null);

        assertEquals(Boolean.TRUE, response.truncated());
        assertTrue(response.message().contains("truncated at 1 samples"), response.message());
    }

    @Test
    @DisplayName("getKafkaExporterMetrics says the pod-scraping provider ignored rangeMinutes")
    void testGetKafkaExporterMetricsNotesIgnoredRangeOnPodScraping() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));
        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_consumergroup_lag", Map.of("namespace", "kafka"), 42.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(samples);
        when(metricsQueryService.providerName()).thenReturn("streamshub-pod-scraping");

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, 30, null, null, null, null);

        assertTrue(response.message().endsWith("The pod-scraping metrics provider returns current values only: the requested time range was ignored."),
            response.message());
    }

    @Test
    void metricRequestedByNameGetsItsCategoryGuide() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(MetricSample.of("kafka_consumergroup_lag", Map.of("consumergroup", "billing"), 3.0)));

        // How diagnose_kafka_topic asks for the lag: by name, without a category.
        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", null, "kafka_consumergroup_lag", 15, null, null, null, "TOPIC");

        assertNotNull(response.interpretation());
        assertTrue(response.interpretation().contains("CONSUMER GROUP LAG"), response.interpretation());
        assertTrue(response.categories().isEmpty(), "categories still lists only what was requested");
    }

    @Test
    void defaultsToConsumerLagCategory() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
    }

    @Test
    void unknownCategoryThrows() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);

        McpException ex = assertThrows(McpException.class,
            () -> kafkaExporterMetricsService.getKafkaExporterMetrics(
                "kafka", "my-cluster", "invalid", null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Unknown metric category"));
    }

    @Test
    void explicitMetricNamesAreAccepted() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", null, "kafka_consumergroup_lag,custom_metric", null, null, null, null, null);

        assertNotNull(response);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> metricNames = ArgumentCaptor.forClass(List.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), metricNames.capture(),
            isNull(), isNull(), isNull(), isNull());
        assertTrue(metricNames.getValue().containsAll(List.of("kafka_consumergroup_lag", "custom_metric")),
            "explicit metric names must reach the query: " + metricNames.getValue());
    }

    @Test
    void rangeQueryParametersPassedThrough() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15)))
            .thenReturn(List.of());

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, 60, null, null, 15, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15));
    }

    @Test
    void nonExporterPodsAreFilteredOut() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod exporterPod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");
        Pod brokerPod = createPod("my-cluster-kafka-0", "kafka", StrimziConstants.ComponentTypes.KAFKA);

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(exporterPod, brokerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_consumergroup_lag",
                Map.of("namespace", "kafka"), 10.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    @Test
    void aggregationNotClampedForConsumerLagAtPartitionLevel() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, null, null, null, null, "partition");

        assertEquals("partition", response.aggregation());
    }

    @Test
    void aggregationClampedToBrokerForResourcesCategory() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createExporterPod("my-cluster-kafka-exporter-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaExporterMetricsResponse response = kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "resources", null, null, null, null, null, "partition");

        assertEquals("broker", response.aggregation());
    }

    @Test
    void labelFiltersScopeTheQueryInTheBackend() {
        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(createKafka("my-cluster", "kafka"));
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(createExporterPod("my-cluster-kafka-exporter-0", "kafka")));

        kafkaExporterMetricsService.getKafkaExporterMetrics(
            "kafka", "my-cluster", "consumer_lag", null, 15, null, null, null, "topic", Map.of("topic", "orders.v1"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), anyList(),
            eq(15), isNull(), isNull(), isNull());
        // A regex matcher, so the pod-scraping provider applies it too; the dot matches only a dot.
        assertEquals(Map.of("strimzi_io_component_type", "kafka-exporter|", "topic", "orders\\.v1"),
            regex.getValue());
    }

    private Kafka createKafka(final String name, final String namespace) {
        Kafka kafka = new Kafka();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        kafka.setMetadata(meta);
        return kafka;
    }

    private Pod createExporterPod(final String name, final String namespace) {
        return createPod(name, namespace, StrimziConstants.ComponentTypes.KAFKA_EXPORTER);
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
    void testGetKafkaExporterMetricsInvalidTimeRangeThrowsInvalidParams(final Integer rangeMinutes, final String startTime,
            final String endTime, final String expectedMessage) {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaExporterMetricsService.getKafkaExporterMetrics("kafka", "my-cluster", null, null, rangeMinutes,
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
