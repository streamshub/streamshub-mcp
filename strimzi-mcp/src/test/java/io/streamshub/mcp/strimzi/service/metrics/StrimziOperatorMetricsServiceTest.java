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
import io.streamshub.mcp.common.service.metrics.MetricsQueryService;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.metrics.StrimziOperatorMetricsResponse;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
/**
 * Unit tests for {@link StrimziOperatorMetricsService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StrimziOperatorMetricsServiceTest {

    StrimziOperatorMetricsServiceTest() {
        // default constructor for checkstyle
    }

    @Mock
    MetricsQueryService metricsQueryService;

    @Mock
    StrimziOperatorService strimziOperatorService;

    private StrimziOperatorMetricsService strimziOperatorMetricsService;

    @BeforeEach
    void setUp() throws Exception {
        strimziOperatorMetricsService = new StrimziOperatorMetricsService();
        setField(strimziOperatorMetricsService, "metricsQueryService", metricsQueryService);
        // The data-gap notes are computed by the real service from the stubbed accessors.
        when(metricsQueryService.completeness(anyBoolean(), any(), any(), any(), any(), any())).thenCallRealMethod();
        when(metricsQueryService.podsWithoutSamples(any(), any())).thenCallRealMethod();
        setField(strimziOperatorMetricsService, "strimziOperatorService", strimziOperatorService);

        when(metricsQueryService.providerName()).thenReturn("pod-scraping");
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of());
    }

    @Test
    void noOperatorPodsFoundInNamespaceThrows() {
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of());

        McpException ex = assertThrows(McpException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics(
                "kafka-system", null, null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Strimzi operator pods not found"));
    }

    @Test
    void noOperatorPodsFoundInAnyNamespaceThrows() {
        when(strimziOperatorService.findClusterOperatorPods(null, null))
            .thenReturn(List.of());

        McpException ex = assertThrows(McpException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics(
                null, null, null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Strimzi operator pods not found"));
    }

    @Test
    void namedOperatorNotFoundThrows() {
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", "strimzi-cluster-operator"))
            .thenReturn(List.of());

        McpException ex = assertThrows(McpException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics(
                "kafka-system", "strimzi-cluster-operator", null, null, null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Strimzi operator pods not found"));
    }

    @Test
    void unknownCategoryThrows() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        McpException ex = assertThrows(McpException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics(
                "kafka-system", null, null, "invalid", null, null, null, null, null, null));
        assertTrue(ex.getMessage().contains("Unknown metric category"));
    }

    @Test
    void successfulMetricsRetrieval() {
        Pod pod = createPod("strimzi-cluster-operator-7f9c8d6b5-abc12", "kafka-system");
        pod.getMetadata().setOwnerReferences(List.of(new io.fabric8.kubernetes.api.model.OwnerReferenceBuilder()
            .withKind("ReplicaSet").withName("strimzi-cluster-operator-7f9c8d6b5").build()));
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        List<MetricSample> samples = List.of(
            MetricSample.of("strimzi_reconciliations_successful_total",
                Map.of("namespace", "kafka-system"), 42.0));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), isNull(), isNull(), isNull(), isNull()))
            .thenReturn(samples);

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, "reconciliation", null, null, null, null, null, null);

        assertNotNull(response);
        // Named by its Deployment, as list_strimzi_operators names it.
        assertEquals("strimzi-cluster-operator", response.operatorName());
        assertNull(response.clusterName());
        assertEquals("kafka-system", response.namespace());
        assertEquals(1, response.sampleCount());
        assertEquals(1, response.metricCount());
    }

    @Test
    void defaultsToReconciliationCategoryWhenNoneSpecified() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("kafka-system", response.namespace());
    }

    @Test
    void explicitMetricNamesAreAccepted() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, null, "strimzi_resources,strimzi_resource_state", null, null, null, null, null);

        assertNotNull(response);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> metricNames = ArgumentCaptor.forClass(List.class);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), metricNames.capture(),
            isNull(), isNull(), isNull(), isNull());
        assertTrue(metricNames.getValue().containsAll(List.of("strimzi_resources", "strimzi_resource_state")),
            "explicit metric names must reach the query: " + metricNames.getValue());
    }

    @Test
    @DisplayName("A metrics provider failure propagates with its message instead of an empty response")
    void testGetOperatorMetricsProviderFailsPropagatesFailure() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenThrow(new IllegalStateException("Prometheus query failed: connection refused"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics(
                "kafka-system", null, null, "reconciliation", null, null, null, null, null, null));

        assertEquals("Prometheus query failed: connection refused", ex.getMessage());
    }

    @Test
    void operatorPodsInMultipleNamespacesWithoutClusterName() {
        Pod pod1 = createPod("strimzi-cluster-operator-abc", "ns-a");
        Pod pod2 = createPod("strimzi-cluster-operator-def", "ns-b");
        when(strimziOperatorService.findClusterOperatorPods(null, null))
            .thenReturn(List.of(pod1, pod2));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            null, null, null, null, null, null, null, null, null, null);

        assertNotNull(response);
    }

    @Test
    void namedOperatorFilterMatchesPodNamePrefix() {
        Pod matchingPod = createPod("my-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", "my-operator"))
            .thenReturn(List.of(matchingPod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", "my-operator", null, null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-operator", response.operatorName());
    }

    @Test
    void rangeQueryParametersPassedThrough() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(30), isNull(), isNull(), eq(10)))
            .thenReturn(List.of());

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, "reconciliation", null, 30, null, null, 10, null);

        assertNotNull(response);
        verify(metricsQueryService).queryMetrics(anyList(), anyMap(), anyMap(), anyList(), eq(30), isNull(), isNull(), eq(10));
    }

    @Test
    void podMatcherUsesTheDeploymentNamingPatternSoReplacedPodsStillMatch() {
        Pod coPod = createPod("strimzi-cluster-operator-7f9c8d6b5-x2k4j", "strimzi");
        coPod.getMetadata().setOwnerReferences(List.of(new io.fabric8.kubernetes.api.model.OwnerReferenceBuilder()
            .withKind("ReplicaSet").withName("strimzi-cluster-operator-7f9c8d6b5").build()));
        Pod standalone = createPod("operator.v1", "strimzi");

        Map<String, String> matcher = StrimziOperatorMetricsService.podMatcher(List.of(coPod, standalone));

        String regex = matcher.get("pod");
        assertEquals("strimzi-cluster-operator-[a-z0-9]+-[a-z0-9]+|strimzi-cluster-operator-7f9c8d6b5-x2k4j"
            + "|operator\\.v1", regex);
        assertTrue("strimzi-cluster-operator-55d4b7c9f-abcde".matches(regex));
        assertTrue("operator.v1".matches(regex));
        assertFalse("operatorXv1".matches(regex));
        assertFalse("my-cluster-kafka-0".matches(regex));
        assertTrue(StrimziOperatorMetricsService.podMatcher(List.of()).isEmpty());
    }

    /**
     * Kubernetes cuts generateName to 58 characters, so with a long cluster name the dash between the
     * ReplicaSet hash and the random suffix is lost and the pod does not fit the Deployment pattern.
     */
    @Test
    void podMatcherMatchesAPodWhoseNameLostTheDashBeforeItsSuffix() {
        String replicaSet = "a-very-long-cluster-name-of-31-ch-entity-operator-6d8f9b7c4d";
        String podName = replicaSet.substring(0, 58) + "x2k4j";
        Pod eoPod = createPod(podName, "kafka");
        eoPod.getMetadata().setOwnerReferences(List.of(new io.fabric8.kubernetes.api.model.OwnerReferenceBuilder()
            .withKind("ReplicaSet").withName(replicaSet).build()));

        String regex = StrimziOperatorMetricsService.podMatcher(List.of(eoPod)).get("pod");

        assertTrue(podName.matches(regex), regex);
    }

    // Entity operator tests

    @Test
    @SuppressWarnings("unchecked")
    void clusterNameIncludesEntityOperatorPods() {
        Pod coPod = createPod("strimzi-cluster-operator-abc", "strimzi-system");
        when(strimziOperatorService.findClusterOperatorPods(null, null))
            .thenReturn(List.of(coPod));

        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka-prod");
        when(strimziOperatorService.findEntityOperatorPods(null, "my-cluster"))
            .thenReturn(List.of(eoPod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            null, null, "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());

        // Different namespaces → 2 separate queries (CO + EO)
        ArgumentCaptor<List<PodTarget>> targetsCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Map<String, String>> matchersCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map<String, String>> regexCaptor = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService, times(2)).queryMetrics(targetsCaptor.capture(),
            matchersCaptor.capture(), regexCaptor.capture(), anyList(), any(), any(), any(), any());

        // First call: CO targets with CO namespace
        List<PodTarget> coTargets = targetsCaptor.getAllValues().get(0);
        assertEquals(1, coTargets.size());
        assertNull(coTargets.get(0).port());
        assertEquals("strimzi-system", coTargets.get(0).namespace());
        assertEquals("strimzi-system", matchersCaptor.getAllValues().get(0).get("namespace"));

        // Second call: EO targets with EO namespace + pod filter
        List<PodTarget> eoTargets = targetsCaptor.getAllValues().get(1);
        assertEquals(2, eoTargets.size());
        assertEquals(StrimziConstants.EntityOperator.USER_OPERATOR_PORT, eoTargets.get(0).port());
        assertEquals(StrimziConstants.EntityOperator.TOPIC_OPERATOR_PORT, eoTargets.get(1).port());
        assertEquals("kafka-prod", matchersCaptor.getAllValues().get(1).get("namespace"));
        assertEquals("strimzi-cluster-operator-abc", regexCaptor.getAllValues().get(0).get("pod"));
        assertEquals("my-cluster-entity-operator-xyz", regexCaptor.getAllValues().get(1).get("pod"));
    }

    @Test
    void clusterNameWithNoEntityOperatorPodsReturnsCOOnly() {
        Pod coPod = createPod("strimzi-cluster-operator-abc", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(coPod));
        when(strimziOperatorService.findEntityOperatorPods("kafka-system", "my-cluster"))
            .thenReturn(List.of());

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("my-cluster", response.clusterName());
        assertEquals("kafka-system", response.namespace());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clusterNameWithDifferentNamespacesCOandEO() {
        Pod coPod = createPod("strimzi-cluster-operator-abc", "strimzi-system");
        when(strimziOperatorService.findClusterOperatorPods(null, null))
            .thenReturn(List.of(coPod));

        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka-prod");
        when(strimziOperatorService.findEntityOperatorPods(null, "my-cluster"))
            .thenReturn(List.of(eoPod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            null, null, "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("strimzi-system", response.namespace());

        // Different namespaces → 2 separate queries
        ArgumentCaptor<Map<String, String>> matchersCaptor = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService, times(2)).queryMetrics(anyList(),
            matchersCaptor.capture(), anyMap(), anyList(), any(), any(), any(), any());
        assertEquals("strimzi-system", matchersCaptor.getAllValues().get(0).get("namespace"));
        assertEquals("kafka-prod", matchersCaptor.getAllValues().get(1).get("namespace"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void clusterNameWithNoEOPodsQueriesByNamespaceOnly() {
        Pod coPod = createPod("strimzi-cluster-operator-abc", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(coPod));
        when(strimziOperatorService.findEntityOperatorPods("kafka-system", "my-cluster"))
            .thenReturn(List.of());

        strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, "my-cluster", null, null, null, null, null, null, null);

        ArgumentCaptor<Map<String, String>> matchersCaptor = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), matchersCaptor.capture(), anyMap(), anyList(),
            any(), any(), any(), any());
        Map<String, String> matchers = matchersCaptor.getValue();
        assertEquals("kafka-system", matchers.get("namespace"));
        assertNull(matchers.get("strimzi_io_cluster"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void entityOperatorOnlyWhenNoCOPodsFound() {
        when(strimziOperatorService.findClusterOperatorPods(null, null))
            .thenReturn(List.of());

        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka-prod");
        when(strimziOperatorService.findEntityOperatorPods(null, "my-cluster"))
            .thenReturn(List.of(eoPod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            null, null, "my-cluster", null, null, null, null, null, null, null);

        assertNotNull(response);
        assertEquals("kafka-prod", response.namespace());

        ArgumentCaptor<Map<String, String>> matchersCaptor = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(anyList(), matchersCaptor.capture(), anyMap(), anyList(),
            any(), any(), any(), any());
        Map<String, String> matchers = matchersCaptor.getValue();
        assertEquals("kafka-prod", matchers.get("namespace"));
        assertNull(matchers.get("strimzi_io_cluster"));
    }

    @Test
    void aggregationClampedToClusterForReconciliationCategory() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, "reconciliation", null, null, null, null, null, "broker");

        assertEquals("cluster", response.aggregation());
    }

    @Test
    void aggregationClampedToClusterForDefaultCategory() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null))
            .thenReturn(List.of(pod));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, null, null, null, null, null, null, null);

        assertEquals("cluster", response.aggregation());
    }

    @Test
    void twoUnderLimitQueriesAreNotFlaggedTruncatedWhenTheirSumReachesTheLimit() {
        Pod coPod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka-apps");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null)).thenReturn(List.of(coPod));
        when(strimziOperatorService.findEntityOperatorPods("kafka-apps", "my-cluster")).thenReturn(List.of(eoPod));
        // Limit 3: each query returns 2 samples (under the limit), the concatenation has 4.
        when(metricsQueryService.reachedSampleLimit(anyList()))
            .thenAnswer(invocation -> ((List<?>) invocation.getArgument(0)).size() >= 3);
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of("strimzi_resources", Map.of("pod", "a"), 1.0),
                MetricSample.of("strimzi_resources", Map.of("pod", "b"), 2.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, "my-cluster", "resources", null, null, null, null, null, null);

        assertNull(response.truncated());
    }

    @Test
    void oneQueryAtTheLimitIsFlaggedTruncated() {
        Pod pod = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null)).thenReturn(List.of(pod));
        when(metricsQueryService.reachedSampleLimit(anyList())).thenReturn(true);
        when(metricsQueryService.maxSamples()).thenReturn(3);
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(MetricSample.of("strimzi_resources", Map.of("pod", "a"), 1.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, null, "resources", null, null, null, null, null, null);

        assertEquals(Boolean.TRUE, response.truncated());
    }

    @Test
    void sharedNamespaceQuerySaysWhenNoEntityOperatorSampleCameBack() {
        Pod coPod = createPod("strimzi-cluster-operator-abc123", "kafka");
        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka");
        when(strimziOperatorService.findClusterOperatorPods("kafka", null)).thenReturn(List.of(coPod));
        when(strimziOperatorService.findEntityOperatorPods("kafka", "my-cluster")).thenReturn(List.of(eoPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(MetricSample.of("jvm_threads_live_threads",
                Map.of("pod", "strimzi-cluster-operator-abc123"), 40.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka", null, "my-cluster", "jvm", null, null, null, null, null, null);

        assertTrue(response.message().contains("No entity operator metrics were returned"), response.message());
    }

    @Test
    void sharedNamespaceQueryCountsEntityOperatorSamplesByPod() {
        Pod coPod = createPod("strimzi-cluster-operator-abc123", "kafka");
        Pod eoPod = createPod("my-cluster-entity-operator-xyz", "kafka");
        when(strimziOperatorService.findClusterOperatorPods("kafka", null)).thenReturn(List.of(coPod));
        when(strimziOperatorService.findEntityOperatorPods("kafka", "my-cluster")).thenReturn(List.of(eoPod));
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of("jvm_threads_live_threads", Map.of("pod", "strimzi-cluster-operator-abc123"), 40.0),
                MetricSample.of("jvm_threads_live_threads", Map.of("pod", "my-cluster-entity-operator-xyz"), 30.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka", null, "my-cluster", "jvm", null, null, null, null, null, null);

        assertFalse(response.message().contains("No entity operator metrics"), response.message());
    }

    @Test
    @DisplayName("getOperatorMetrics names a Cluster Operator replica without JVM samples")
    void testGetOperatorMetricsNotesReplicaWithoutJvmSamples() {
        givenTwoCoReplicasAndEo();
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of("jvm_threads_live_threads", Map.of("pod", "strimzi-cluster-operator-abc123"), 40.0),
                MetricSample.of("jvm_threads_live_threads", Map.of("pod", "my-cluster-entity-operator-xyz"), 30.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, "my-cluster", "jvm", null, null, null, null, null, null);

        assertTrue(response.message().contains(
            "No samples from 1 of 3 pods (kafka-system/strimzi-cluster-operator-def456)"), response.message());
    }

    @Test
    @DisplayName("getOperatorMetrics does not flag a standby replica for leader-only metrics")
    void testGetOperatorMetricsStandbyReplicaNotFlaggedForLeaderOnlyMetrics() {
        givenTwoCoReplicasAndEo();
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of("strimzi_resources", Map.of("pod", "strimzi-cluster-operator-abc123"), 1.0),
                MetricSample.of("strimzi_resources", Map.of("pod", "my-cluster-entity-operator-xyz"), 2.0)));

        StrimziOperatorMetricsResponse response = strimziOperatorMetricsService.getOperatorMetrics(
            "kafka-system", null, "my-cluster", "resources", null, null, null, null, null, null);

        assertFalse(response.message().contains("No samples from"), response.message());
    }

    private void givenTwoCoReplicasAndEo() {
        Pod co1 = createPod("strimzi-cluster-operator-abc123", "kafka-system");
        Pod co2 = createPod("strimzi-cluster-operator-def456", "kafka-system");
        Pod eo = createPod("my-cluster-entity-operator-xyz", "kafka-system");
        when(strimziOperatorService.findClusterOperatorPods("kafka-system", null)).thenReturn(List.of(co1, co2));
        when(strimziOperatorService.findEntityOperatorPods("kafka-system", "my-cluster")).thenReturn(List.of(eo));
    }

    private Pod createPod(final String name, final String namespace) {
        Pod pod = new Pod();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        meta.setNamespace(namespace);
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
    void testGetOperatorMetricsInvalidTimeRangeThrowsInvalidParams(final Integer rangeMinutes, final String startTime,
            final String endTime, final String expectedMessage) {
        McpException ex = assertThrows(McpException.class,
            () -> strimziOperatorMetricsService.getOperatorMetrics("kafka-system", null, null, null, null, rangeMinutes,
                startTime, endTime, null, null));

        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.getJsonRpcErrorCode());
        assertTrue(ex.getMessage().contains(expectedMessage), ex.getMessage());
        verifyNoInteractions(strimziOperatorService);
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
