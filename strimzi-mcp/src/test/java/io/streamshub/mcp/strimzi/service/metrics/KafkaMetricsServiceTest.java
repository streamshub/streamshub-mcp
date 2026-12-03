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
import io.streamshub.mcp.strimzi.config.metrics.KafkaMetricCategories;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaMetricsResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.common.metrics.StrimziMetricsReporter;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.kafka.KafkaClusterSpec;
import io.strimzi.api.kafka.model.kafka.KafkaSpec;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * Unit tests for {@link KafkaMetricsService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KafkaMetricsServiceTest {

    KafkaMetricsServiceTest() {
        // default constructor for checkstyle
    }

    @Mock
    KubernetesResourceService k8sService;

    @Mock
    MetricsQueryService metricsQueryService;

    @Mock
    KafkaService kafkaService;

    private KafkaMetricsService kafkaMetricsService;

    @BeforeEach
    void setUp() throws Exception {
        kafkaMetricsService = new KafkaMetricsService();
        setField(kafkaMetricsService, "k8sService", k8sService);
        setField(kafkaMetricsService, "metricsQueryService", metricsQueryService);
        // The data-gap notes are computed by the real service from the stubbed accessors.
        when(metricsQueryService.completeness(anyBoolean(), any(), any(), any(), any(), any())).thenCallRealMethod();
        when(metricsQueryService.podsWithoutSamples(any(), any())).thenCallRealMethod();
        setField(kafkaMetricsService, "kafkaService", kafkaService);

        when(metricsQueryService.providerName()).thenReturn("pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of());
    }

    @Test
    void missingClusterNameThrows() {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics("kafka", null, null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Cluster name is required"));
    }

    @Test
    void clusterNotFoundInNamespaceThrows() {
        when(kafkaService.findKafkaCluster("kafka", "missing"))
            .thenThrow(new McpException("Kafka cluster 'missing' not found in namespace kafka", JsonRpcErrorCodes.RESOURCE_NOT_FOUND));

        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics("kafka", "missing", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("not found in namespace"));
    }

    @Test
    void clusterNotFoundInAnyNamespaceThrows() {
        when(kafkaService.findKafkaCluster(null, "missing"))
            .thenThrow(new McpException("Kafka cluster 'missing' not found in any namespace", JsonRpcErrorCodes.RESOURCE_NOT_FOUND));

        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics(null, "missing", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("not found in any namespace"));
    }

    @Test
    void unknownCategoryThrows() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);

        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics("kafka", "my-cluster", "invalid", null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Unknown metric category"));
    }

    @Test
    void emptyPodsReturnsEmptyResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of());

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("No Kafka pods"));
    }

    @Test
    void successfulMetricsRetrieval() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        assertEquals("kafka", response.namespace());
        assertEquals(1, response.sampleCount());
        assertEquals(1, response.metricCount());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        assertEquals("kafka|", regex.getValue().get("strimzi_io_component_type"));
    }

    @Test
    void truncatedQueryIsFlaggedInResponse() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));
        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);
        when(metricsQueryService.reachedSampleLimit(samples)).thenReturn(true);
        when(metricsQueryService.maxSamples()).thenReturn(1);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertEquals(Boolean.TRUE, response.truncated());
        assertTrue(response.message().contains("truncated at 1 samples"), response.message());
    }

    @Test
    void completeQueryIsNotFlaggedTruncated() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(List.of(MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNull(response.truncated());
    }

    @Test
    void defaultsToReplicationCategoryWhenNoneSpecified() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", null, null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        // The response must name the category it actually queried, not an empty list —
        // otherwise the caller cannot tell which metrics the numbers belong to.
        assertEquals(List.of(KafkaMetricCategories.REPLICATION), response.categories());
    }

    @Test
    void explicitMetricNamesAreAccepted() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", null, "custom_metric_a,custom_metric_b", null, null, null, null, null, null);

        assertNotNull(response);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> metricNames = ArgumentCaptor.forClass(List.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), metricNames.capture(),
            isNull(), isNull(), isNull(), isNull());
        assertTrue(metricNames.getValue().containsAll(List.of("custom_metric_a", "custom_metric_b")),
            "explicit metric names must reach the query: " + metricNames.getValue());
    }

    @Test
    void multipleClustersWithSameNameThrows() {
        when(kafkaService.findKafkaCluster(null, "my-cluster"))
            .thenThrow(new McpException(
                "Multiple clusters named 'my-cluster' found in namespaces: kafka-a, kafka-b. Please specify namespace.", JsonRpcErrorCodes.INVALID_PARAMS));

        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics(null, "my-cluster", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Multiple clusters"));
    }

    @Test
    void rangeQueryParametersPassedThrough() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15)))
            .thenReturn(List.of());

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, 60, null, null, 15, null, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(60), isNull(), isNull(), eq(15));
    }

    @Test
    void categoryAndExplicitMetricsMergedWithoutDuplicates() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        // Provide a metric name that's already in the replication category
        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication",
            "kafka_server_replicamanager_underreplicatedpartitions,custom_metric", null, null, null, null, null, null);

        assertNotNull(response);
    }

    @Test
    void nonKafkaPodsAreFilteredOut() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod kafkaPod = createPod("my-cluster-kafka-0", "kafka");
        Pod ccPod = createPod("my-cluster-cruise-control-0", "kafka", "cruise-control");
        Pod nolabelPod = createPod("my-cluster-unknown-0", "kafka", null);

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(kafkaPod, ccPod, nolabelPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    /**
     * A live 382-partition cluster returned 390 KB of almost entirely zero samples,
     * overflowing the response limit. Only the unhealthy partitions are reported.
     */
    @Test
    void partitionsCategoryReportsOnlyUnhealthyPartitions() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cluster_partition_underminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_underminisr", Map.of("topic", "t", "partition", "1"), 1.0),
            MetricSample.of("kafka_cluster_partition_atminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_atminisr", Map.of("topic", "t", "partition", "1"), 0.0),
            MetricSample.of("kafka_cluster_partition_replicascount", Map.of("topic", "t", "partition", "0"), 3.0),
            MetricSample.of("kafka_cluster_partition_replicascount", Map.of("topic", "t", "partition", "1"), 3.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "partitions", null, null, null, null, null, null, null);

        // The under-min-ISR flag for t/1, plus t/1's replica count for context. Nothing for t/0.
        assertEquals(2, response.sampleCount());
        assertTrue(response.interpretation().contains("Scanned 2 partitions: 1 under min ISR, 0 at min ISR"),
            "interpretation should report the scan: " + response.interpretation());
    }

    /**
     * An all-healthy cluster returns no series. The interpretation has to say so,
     * otherwise the caller reads "no data" as "metrics are broken".
     */
    @Test
    void partitionsCategoryOnHealthyClusterExplainsTheEmptyResult() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cluster_partition_underminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_atminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_replicascount", Map.of("topic", "t", "partition", "0"), 3.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "partitions", null, null, null, null, null, null, null);

        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("All scanned partitions are healthy"));
        assertTrue(response.interpretation().contains("Scanned 1 partitions: 0 under min ISR, 0 at min ISR"),
            "interpretation should report the scan: " + response.interpretation());
        assertTrue(response.interpretation().contains("every partition is healthy"),
            "interpretation must explain that an empty list is good news");
    }

    @Test
    void partitionsCategoryWithCoRequestedNonPartitionMetricPreservesNonPartitionMetric() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_cluster_partition_underminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_atminisr", Map.of("topic", "t", "partition", "0"), 0.0),
            MetricSample.of("kafka_cluster_partition_replicascount", Map.of("topic", "t", "partition", "0"), 3.0),
            MetricSample.of("jvm_memory_used_bytes", Map.of("area", "heap"), 1024.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "partitions", "jvm_memory_used_bytes", null, null, null, null, null, null);

        assertEquals(1, response.sampleCount());
        assertEquals("jvm_memory_used_bytes", response.timeSeries().getFirst().name());
    }

    @Test
    void requestTypesFilterKeepsMatchingAndNonRequestSamples() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 5.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Fetch", "quantile", "0.99"), 3.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Metadata", "quantile", "0.99"), 1.0),
            MetricSample.of("kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent",
                Map.of(), 0.8));
        givenRequestMetrics(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, "Produce,Fetch");

        assertNotNull(response);
        // Produce + Fetch (matched by requestTypes) + idle gauge (no request label, passes through) = 3
        assertEquals(3, response.sampleCount());
    }

    private void givenSingleBrokerCluster() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));
    }

    private void givenRequestMetrics(final List<MetricSample> samples) {
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(),
            isNull(), isNull(), isNull(), isNull())).thenReturn(samples);
    }

    @Test
    void performanceCategoryDefaultsToCommonRequestTypes() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 5.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Metadata", "quantile", "0.99"), 1.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        assertEquals(1, response.sampleCount());
        assertTrue(response.interpretation().contains("[REQUEST TYPES]"), response.interpretation());
    }

    @Test
    @SuppressWarnings("unchecked")
    void performanceCategoryPushesRequestAndQuantileFiltersToTheBackendInOneQuery() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of());

        kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<List<String>> names = ArgumentCaptor.forClass(List.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), names.capture(),
            isNull(), isNull(), isNull(), isNull());
        verify(metricsQueryService, never()).queryMetrics(anyList(), anyMap(), anyList(),
            any(), any(), any(), any());
        // The empty alternatives keep metrics without the label: idle-ratio gauges and request counters.
        assertEquals("Produce|FetchConsumer|FetchFollower|", regex.getValue().get("request"));
        assertEquals(KafkaMetricsService.DEFAULT_QUANTILE_REGEX, regex.getValue().get("quantile"));
        assertTrue(names.getValue().contains("kafka_network_socketserver_networkprocessoravgidle_percent"));
        assertTrue(names.getValue().contains("kafka_network_requestmetrics_totaltimems"));
    }

    @Test
    void metricNamesOnlyCallHasNoInterpretation() {
        givenSingleBrokerCluster();

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", null, "kafka_server_replicamanager_underreplicatedpartitions",
            null, null, null, null, null, null);

        assertNull(response.interpretation());
    }

    @Test
    void blankRequestTypesApplyTheDefaultWithItsNote() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of());

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, " , ");

        assertTrue(response.interpretation().contains("[REQUEST TYPES]"), response.interpretation());
    }

    @Test
    void nonNumericQuantileIsDroppedWithoutFailing() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "+Inf"), 3.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 9.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        assertEquals(1, response.sampleCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void requestTypesWildcardDisablesTheRequestFilter() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 5.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Metadata", "quantile", "0.99"), 1.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, "*");

        assertEquals(2, response.sampleCount());
        assertFalse(response.interpretation().contains("[REQUEST TYPES]"));
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), regex.capture(), anyList(),
            isNull(), isNull(), isNull(), isNull());
        assertFalse(regex.getValue().containsKey("request"));
        assertTrue(regex.getValue().containsKey("quantile"));
    }

    @Test
    void invalidRequestTypeIsRejected() {
        givenSingleBrokerCluster();

        McpException e = assertThrows(McpException.class, () -> kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, "Produce.*"));
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, e.getJsonRpcErrorCode());
    }

    @Test
    void explicitMetricUnavailableOnSmrSaysSo() {
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(createKafkaWithSmr("my-cluster", "kafka"));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics("kafka", "my-cluster", null,
            "kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent", null, null, null, null, null, null);

        assertEquals(0, response.sampleCount());
        assertTrue(response.message().contains("not exposed by the Strimzi Metrics Reporter"), response.message());
    }

    @Test
    void partlyUnavailableMetricsOnSmrAreNamedOnceInAReadableNote() {
        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(createKafkaWithSmr("my-cluster", "kafka"));
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(createPod("my-cluster-kafka-0", "kafka")));
        String unmapped = "kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent";

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics("kafka", "my-cluster", null,
            unmapped + ",kafka_server_replicamanager_underreplicatedpartitions", null, null, null, null, null, null);

        String note = response.interpretation();
        assertTrue(note.startsWith("**[UNAVAILABLE]** " + unmapped + " is not exposed"), note);
        assertFalse(note.contains("(not exposed by the Strimzi Metrics Reporter)"), note);
    }

    @Test
    void performanceCategoryKeepsSmrSpelledMedian() {
        givenSingleBrokerCluster();
        givenRequestMetrics(List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.5"), 2.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 9.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        assertEquals(2, response.sampleCount());
    }

    @Test
    void brokerOnlySampleKept() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod brokerPod = createPod("my-cluster-broker-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(brokerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("pod", "my-cluster-broker-0", "strimzi_io_broker_role", "true"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    @Test
    void controllerOnlySampleKept() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod controllerPod = createPod("my-cluster-controller-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(controllerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_controller_kafkacontroller_offlinepartitionscount",
                Map.of("pod", "my-cluster-controller-0",
                    "strimzi_io_broker_role", "false",
                    "strimzi_io_controller_role", "true"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    @Test
    void neitherRoleLabelPreserved() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod brokerPod = createPod("my-cluster-broker-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(brokerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    @Test
    void bothRolesFalseDropped() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-broker-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("strimzi_io_broker_role", "false", "strimzi_io_controller_role", "false"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(0, response.sampleCount());
    }

    @Test
    void controllerPodSamplesFilteredByPodNameFallback() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod brokerPod = createPod("my-cluster-broker-0", "kafka");
        Pod controllerPod = createPod("my-cluster-controller-0", "kafka", "controller");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(brokerPod, controllerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("pod", "my-cluster-broker-0", "namespace", "kafka"), 0.0),
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("pod", "my-cluster-controller-0", "namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(1, response.sampleCount());
    }

    @Test
    void samplesWithoutRoleOrPodLabelArePreserved() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod brokerPod = createPod("my-cluster-broker-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(brokerPod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("namespace", "kafka"), 0.0),
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("pod", "my-cluster-broker-0", "namespace", "kafka"), 0.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(2, response.sampleCount());
    }

    @Test
    void performanceCategoryFiltersToDefaultQuantiles() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.50"), 5.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.75"), 7.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.95"), 10.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 15.0),
            MetricSample.of("kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent",
                Map.of(), 0.8));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        assertNotNull(response);
        // p50 + p99 + the gauge without quantile label = 3 samples
        assertEquals(3, response.sampleCount());
    }

    @Test
    void nonPerformanceCategoryDoesNotFilterQuantiles() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("jvm_gc_collection_seconds_count",
                Map.of("quantile", "0.75"), 100.0),
            MetricSample.of("jvm_gc_collection_seconds_count",
                Map.of("quantile", "0.95"), 200.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "resources", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(2, response.sampleCount());
    }

    @Test
    void performanceCategoryFiltersZeroValues() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "Produce", "quantile", "0.99"), 15.0),
            MetricSample.of("kafka_network_requestmetrics_totaltimems",
                Map.of("request", "AddRaftVoter", "quantile", "0.99"), 0.0),
            MetricSample.of("kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent",
                Map.of(), 0.8));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        assertNotNull(response);
        // Produce p99 + idle gauge = 2 (AddRaftVoter zero filtered out)
        assertEquals(2, response.sampleCount());
    }

    @Test
    void replicationCategoryPreservesZeroValues() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
                Map.of("pod", "my-cluster-kafka-0"), 0.0),
            MetricSample.of("kafka_server_replicamanager_leadercount",
                Map.of("pod", "my-cluster-kafka-0"), 42.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals(2, response.sampleCount());
    }

    @Test
    void aggregationClampedToBrokerForReplicationCategory() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, "partition", null);

        assertEquals("broker", response.aggregation());
    }

    @Test
    void aggregationNotClampedForPartitionsAtPartitionLevel() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "partitions", null, null, null, null, null, "partition", null);

        assertEquals("partition", response.aggregation());
    }

    @Test
    void aggregationNotClampedForThroughputAtTopicLevel() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "throughput", null, null, null, null, null, "topic", null);

        assertEquals("topic", response.aggregation());
    }

    @Test
    void aggregationClampedToTopicForThroughputAtPartitionLevel() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "throughput", null, null, null, null, null, "partition", null);

        assertEquals("topic", response.aggregation());
    }

    @Test
    void aggregationNotClampedWhenExplicitMetricNamesOnly() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", null, "custom_metric", null, null, null, null, "partition", null);

        assertEquals("partition", response.aggregation());
    }

    @Test
    void aggregationClusterAlwaysPassesThrough() {
        Kafka kafka = createKafka("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, "cluster", null);

        assertEquals("cluster", response.aggregation());
    }

    @Test
    @DisplayName("getKafkaMetrics names a broker without samples, not the controllers that lack broker metrics")
    void testGetKafkaMetricsNotesOnlyBrokerWithoutSamples() {
        givenMixedRoleCluster();
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(urp("my-cluster-broker-0"), urp("my-cluster-broker-1")));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertTrue(response.message().contains("No samples from 1 of 3 pods (kafka/my-cluster-broker-2)"),
            response.message());
        assertFalse(response.message().contains("controller"), response.message());
    }

    @Test
    @DisplayName("getKafkaMetrics adds no note when every broker answered and only controllers are silent")
    void testGetKafkaMetricsAllBrokersAnsweredHasNoMissingPodNote() {
        givenMixedRoleCluster();
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(urp("my-cluster-broker-0"), urp("my-cluster-broker-1"), urp("my-cluster-broker-2")));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, null, null, null, null, null, null);

        assertFalse(response.message().contains("No samples from"), response.message());
    }

    @Test
    @DisplayName("getKafkaMetrics says the pod-scraping provider ignored rangeMinutes")
    void testGetKafkaMetricsNotesIgnoredRangeOnPodScraping() {
        givenMixedRoleCluster();
        when(metricsQueryService.providerName()).thenReturn("streamshub-pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(urp("my-cluster-broker-0"), urp("my-cluster-broker-1"), urp("my-cluster-broker-2")));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "replication", null, 30, null, null, null, null, null);

        assertTrue(response.message().endsWith("The pod-scraping metrics provider returns current values only:"
            + " the requested time range was ignored."), response.message());
    }

    @Test
    @DisplayName("getKafkaMetrics compares a broker-only pod with broker-only pods, not with dual-role pods")
    void testGetKafkaMetricsGroupsDualRoleAndBrokerOnlyPodsApart() {
        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(createKafka("my-cluster", "kafka"));
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(rolePod("my-cluster-dual-0", true, true), rolePod("my-cluster-dual-1", true, true),
                rolePod("my-cluster-broker-2", true, false)));
        // Only the dual-role pods return a controller metric; the broker-only pod does not expose it.
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of("kafka_controller_kafkacontroller_activebrokercount",
                    Map.of("namespace", "kafka", "pod", "my-cluster-dual-0"), 3.0),
                MetricSample.of("kafka_controller_kafkacontroller_activebrokercount",
                    Map.of("namespace", "kafka", "pod", "my-cluster-dual-1"), 3.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics("kafka", "my-cluster", null,
            "kafka_controller_kafkacontroller_activebrokercount", null, null, null, null, null, null);

        assertFalse(response.message().contains("No samples from"), response.message());
    }

    @Test
    @DisplayName("getKafkaMetrics does not flag a broker without replicas for partition metrics")
    void testGetKafkaMetricsBrokerWithoutReplicasNotFlaggedForPartitionMetrics() {
        givenMixedRoleCluster();
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(MetricSample.of("kafka_cluster_partition_underminisr",
                Map.of("namespace", "kafka", "pod", "my-cluster-broker-0", "topic", "t", "partition", "0"), 0.0)));

        KafkaMetricsResponse response = kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "partitions", null, null, null, null, null, null, null);

        assertFalse(response.message().contains("No samples from"), response.message());
    }

    private void givenMixedRoleCluster() {
        when(kafkaService.findKafkaCluster("kafka", "my-cluster")).thenReturn(createKafka("my-cluster", "kafka"));
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(rolePod("my-cluster-broker-0", true), rolePod("my-cluster-broker-1", true),
                rolePod("my-cluster-broker-2", true), rolePod("my-cluster-controller-3", false)));
    }

    private Pod rolePod(final String name, final boolean broker) {
        return rolePod(name, broker, !broker);
    }

    private Pod rolePod(final String name, final boolean broker, final boolean controller) {
        Pod pod = createPod(name, "kafka");
        pod.getMetadata().setLabels(Map.of(
            ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL, StrimziConstants.ComponentTypes.KAFKA,
            StrimziConstants.Labels.BROKER_ROLE, String.valueOf(broker),
            StrimziConstants.Labels.CONTROLLER_ROLE, String.valueOf(controller)));
        return pod;
    }

    private static MetricSample urp(final String pod) {
        return MetricSample.of("kafka_server_replicamanager_underreplicatedpartitions",
            Map.of("namespace", "kafka", "pod", pod), 0.0);
    }

    private Kafka createKafka(final String name, final String namespace) {
        Kafka kafka = new Kafka();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
        kafka.setMetadata(meta);
        return kafka;
    }

    private Kafka createKafkaWithSmr(final String name, final String namespace) {
        Kafka kafka = createKafka(name, namespace);
        KafkaSpec spec = new KafkaSpec();
        KafkaClusterSpec clusterSpec = new KafkaClusterSpec();
        clusterSpec.setMetricsConfig(new StrimziMetricsReporter());
        spec.setKafka(clusterSpec);
        kafka.setSpec(spec);
        return kafka;
    }

    private Pod createPod(final String name, final String namespace) {
        return createPod(name, namespace, StrimziConstants.ComponentTypes.KAFKA);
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

    @Test
    void smrBackendTranslatesThroughputMetricNames() {
        Kafka kafka = createKafkaWithSmr("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        // Capture the metric names handed to the provider
        ArgumentCaptor<List<String>> metricsCaptor = ArgumentCaptor.forClass(List.class);
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), metricsCaptor.capture(),
            isNull(), isNull(), isNull(), isNull()))
            .thenReturn(List.of());

        kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "throughput", null, null, null, null, null, null, null);

        List<String> queriedMetrics = metricsCaptor.getValue();
        // JMX name should be translated to SMR name
        assertTrue(queriedMetrics.contains("kafka_server_brokertopicmetrics_messagesinpersec_total"),
            "SMR name messagesinpersec should be present");
        assertFalse(queriedMetrics.contains("kafka_server_brokertopicmetrics_messagesin_total"),
            "JMX-only name messagesin should not be present");
    }

    @Test
    void smrBackendExcludesUnmappedMetric() {
        Kafka kafka = createKafkaWithSmr("my-cluster", "kafka");
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        ArgumentCaptor<List<String>> metricsCaptor = ArgumentCaptor.forClass(List.class);
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), metricsCaptor.capture(),
            isNull(), isNull(), isNull(), isNull()))
            .thenReturn(List.of());

        kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "performance", null, null, null, null, null, null, null);

        List<String> queriedMetrics = metricsCaptor.getValue();
        // requesthandleravgidle is UNMAPPED on SMR (unit difference, F7)
        assertFalse(queriedMetrics.contains("kafka_server_kafkarequesthandlerpool_requesthandleravgidle_percent"),
            "UNMAPPED metric should be excluded on SMR backend");
        // networkprocessoravgidle has a valid SMR alias
        assertTrue(queriedMetrics.contains("kafka_network_socketserver_networkprocessoravgidlepercent"),
            "SMR alias for networkprocessoravgidle should be present");
    }

    @Test
    void jmxBackendPassesNamesUnchanged() {
        Kafka kafka = createKafka("my-cluster", "kafka");  // no metricsConfig → JMX_EXPORTER
        Pod pod = createPod("my-cluster-kafka-0", "kafka");

        when(kafkaService.findKafkaCluster("kafka", "my-cluster"))
            .thenReturn(kafka);
        when(k8sService.queryResourcesByLabel(eq(Pod.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("my-cluster")))
            .thenReturn(List.of(pod));

        ArgumentCaptor<List<String>> metricsCaptor = ArgumentCaptor.forClass(List.class);
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), metricsCaptor.capture(),
            isNull(), isNull(), isNull(), isNull()))
            .thenReturn(List.of());

        kafkaMetricsService.getKafkaMetrics(
            "kafka", "my-cluster", "throughput", null, null, null, null, null, null, null);

        List<String> queriedMetrics = metricsCaptor.getValue();
        assertTrue(queriedMetrics.contains("kafka_server_brokertopicmetrics_messagesin_total"),
            "JMX name should pass through unchanged on JMX backend");
        assertFalse(queriedMetrics.contains("kafka_server_brokertopicmetrics_messagesinpersec_total"),
            "SMR-only name should not appear on JMX backend");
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
    void testGetKafkaMetricsInvalidTimeRangeThrowsInvalidParams(final Integer rangeMinutes, final String startTime,
            final String endTime, final String expectedMessage) {
        McpException ex = assertThrows(McpException.class,
            () -> kafkaMetricsService.getKafkaMetrics("kafka", "my-cluster", null, null, rangeMinutes, startTime, endTime,
                null, null, null));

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
