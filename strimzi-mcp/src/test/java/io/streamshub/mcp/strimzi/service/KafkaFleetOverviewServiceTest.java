/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.client.KubernetesClientException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse.ClusterSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse.ClusterWarning;
import io.streamshub.mcp.strimzi.dto.kafka.RoleReplicasInfo;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeResponse;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response.ClusterInfo;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaFleetOverviewService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectService;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2Service;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.user.KafkaUser;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
/**
 * Service-level tests for {@link KafkaFleetOverviewService}.
 */
@QuarkusTest
class KafkaFleetOverviewServiceTest {

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    KubernetesResourceService k8sService;

    @InjectMock
    KafkaRebalanceService rebalanceService;

    @InjectMock
    KafkaConnectService connectService;

    @InjectMock
    KafkaBridgeService bridgeService;

    @InjectMock
    KafkaMirrorMaker2Service mirrorMakerService;

    @Inject
    KafkaFleetOverviewService fleetOverviewService;

    KafkaFleetOverviewServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        lenient().when(k8sService.queryResourcesByLabel(
            any(Class.class), anyString(), anyString(), anyString())).thenReturn(List.of());
        lenient().when(rebalanceService.listRebalances(anyString(), anyString()))
            .thenReturn(List.of());
        lenient().when(connectService.listConnects(any())).thenReturn(List.of());
        lenient().when(bridgeService.listBridges(any())).thenReturn(List.of());
        lenient().when(mirrorMakerService.listMirrorMakers(any())).thenReturn(List.of());
    }

    @Test
    void testEmptyFleetReturnsZeros() {
        when(kafkaService.listClusters(null)).thenReturn(List.of());

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertNotNull(response);
        assertEquals(0, response.totalClusters());
        assertEquals(0, response.totalBrokers());
        assertEquals(0, response.statusDistribution().ready());
        assertEquals(0, response.statusDistribution().notReady());
        assertEquals(0, response.statusDistribution().error());
        assertEquals(0, response.statusDistribution().unknown());
        assertTrue(response.clusters().isEmpty());
        assertTrue(response.warnings().isEmpty());
        assertNotNull(response.timestamp());
        assertNull(response.namespaceFilter());
        assertNull(response.resourceErrors());
    }

    @Test
    void testMixedStatusDistribution() {
        List<KafkaClusterResponse> clusters = List.of(
            buildCluster("prod", "kafka-prod", "Ready", "4.2.0", 3, 3),
            buildCluster("staging", "kafka-staging", "NotReady", "4.2.0", 3, 3),
            buildCluster("dev", "kafka-dev", "Error", "4.3.0", 3, 3),
            buildCluster("test", "kafka-test", "Unknown", "4.2.0", 1, 0)
        );
        when(kafkaService.listClusters(null)).thenReturn(clusters);

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(4, response.totalClusters());
        assertEquals(10, response.totalBrokers());
        assertEquals(1, response.statusDistribution().ready());
        assertEquals(1, response.statusDistribution().notReady());
        assertEquals(1, response.statusDistribution().error());
        assertEquals(1, response.statusDistribution().unknown());
    }

    @Test
    void testWarningsGeneratedForNotReadyAndError() {
        List<KafkaClusterResponse> clusters = List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3),
            buildCluster("staging", "kafka", "NotReady", "4.2.0", 3, 3),
            buildCluster("dev", "kafka", "Error", "4.3.0", 3, 3)
        );
        when(kafkaService.listClusters(null)).thenReturn(clusters);

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(2, response.warnings().size());
        assertTrue(response.warnings().stream()
            .anyMatch(w -> "staging".equals(w.clusterName()) && "NotReady".equals(w.warningType())));
        assertTrue(response.warnings().stream()
            .anyMatch(w -> "dev".equals(w.clusterName()) && "Error".equals(w.warningType())));
    }

    @Test
    void testReplicaMismatchWarning() {
        List<KafkaClusterResponse> clusters = List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 2)
        );
        when(kafkaService.listClusters(null)).thenReturn(clusters);

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.warnings().size());
        ClusterWarning warning = response.warnings().get(0);
        assertEquals("prod", warning.clusterName());
        assertEquals("ReplicaMismatch", warning.warningType());
        assertTrue(warning.message().contains("2/3"));
    }

    @Test
    void testWarningsCappedAtTwenty() {
        List<KafkaClusterResponse> clusters = new ArrayList<>();
        IntStream.range(0, 25).forEach(i ->
            clusters.add(buildCluster("cluster-" + i, "ns", "Error", "4.2.0", 3, 1)));
        when(kafkaService.listClusters(null)).thenReturn(clusters);

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(20, response.warnings().size());
    }

    @Test
    void testNamespaceFilterPassedThrough() {
        when(kafkaService.listClusters("kafka-prod")).thenReturn(List.of(
            buildCluster("prod", "kafka-prod", "Ready", "4.2.0", 3, 3)
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("kafka-prod");

        assertEquals(1, response.totalClusters());
        assertEquals("kafka-prod", response.namespaceFilter());
    }

    @Test
    void testNamespaceFilterCountsMirrorMakerFromOtherNamespace() {
        when(kafkaService.listClusters("strimzi-kafka")).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(mirrorMakerService.listMirrorMakers(null)).thenReturn(List.of(
            buildMirrorMaker("mcp-mirror-maker", "strimzi-mirror-maker",
                new ClusterInfo("mcp-cluster-mirror",
                    "mcp-cluster-mirror-kafka-bootstrap.strimzi-kafka-mirror.svc:9092", null, null),
                new ClusterInfo("mcp-cluster", "mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9777",
                    "scram-sha-512", true))
        ));
        when(mirrorMakerService.listMirrorMakers("strimzi-kafka")).thenReturn(List.of());

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("strimzi-kafka");

        assertEquals(1, response.clusters().get(0).mirrorMakerCount());
    }

    @Test
    void testNamespaceFilterFallsBackToNamespaceLocalWhenAllNamespaceListForbidden() {
        when(kafkaService.listClusters("strimzi-kafka")).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenThrow(forbidden("KafkaConnect"));
        when(connectService.listConnects("strimzi-kafka")).thenReturn(List.of(
            buildConnect("connect", "strimzi-kafka", "mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9093")
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("strimzi-kafka");

        assertEquals(1, response.clusters().getFirst().connectCount());
        assertNull(response.resourceErrors());
        assertEquals(List.of("KafkaConnect"), response.namespaceLocalResources());
        verify(connectService).listConnects(null);
        verify(connectService).listConnects("strimzi-kafka");
    }

    @Test
    void testNamespaceFilterDoesNotFallBackOnServerError() {
        when(kafkaService.listClusters("strimzi-kafka")).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenThrow(serverError("KafkaConnect"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("strimzi-kafka");

        assertNull(response.clusters().getFirst().connectCount());
        assertEquals(List.of("KafkaConnect"), response.resourceErrors());
        assertNull(response.namespaceLocalResources());
        verify(connectService, never()).listConnects("strimzi-kafka");
    }

    @Test
    void testNamespaceFilterRecordsErrorWhenBothListsFail() {
        when(kafkaService.listClusters("strimzi-kafka")).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenThrow(forbidden("KafkaConnect"));
        when(connectService.listConnects("strimzi-kafka")).thenThrow(forbidden("KafkaConnect"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("strimzi-kafka");

        assertNull(response.clusters().getFirst().connectCount());
        assertEquals(List.of("KafkaConnect"), response.resourceErrors());
        assertNull(response.namespaceLocalResources());
        verify(connectService).listConnects(null);
        verify(connectService).listConnects("strimzi-kafka");
    }

    @Test
    void testNoNamespaceFilterRecordsForbiddenListAsErrorWithoutFallback() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenThrow(forbidden("KafkaConnect"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(List.of("KafkaConnect"), response.resourceErrors());
        assertNull(response.namespaceLocalResources());
        verify(connectService, times(1)).listConnects(any());
    }

    @Test
    void testBridgeAndMirrorMakerFallBackToo() {
        when(kafkaService.listClusters("strimzi-kafka")).thenReturn(List.of(
            buildCluster("mcp-cluster", "strimzi-kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenThrow(forbidden("KafkaConnect"));
        when(bridgeService.listBridges(null)).thenThrow(forbidden("KafkaBridge"));
        when(mirrorMakerService.listMirrorMakers(null)).thenThrow(forbidden("KafkaMirrorMaker2"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview("strimzi-kafka");

        assertEquals(List.of("KafkaConnect", "KafkaBridge", "KafkaMirrorMaker2"), response.namespaceLocalResources());
        assertNull(response.resourceErrors());
        assertEquals(0, response.clusters().getFirst().bridgeCount());
        assertEquals(0, response.clusters().getFirst().mirrorMakerCount());
        verify(bridgeService).listBridges("strimzi-kafka");
        verify(mirrorMakerService).listMirrorMakers("strimzi-kafka");
    }

    @Test
    void testNullReplicasHandled() {
        KafkaClusterResponse cluster = KafkaClusterResponse.of(
            "test", "ns", "Kafka", "4.2.0", null,
            null, null, null, "Ready",
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, List.of());
        when(kafkaService.listClusters(null)).thenReturn(List.of(cluster));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.totalClusters());
        assertEquals(0, response.totalBrokers());
        assertEquals(0, response.clusters().get(0).brokers());
        assertEquals(0, response.clusters().get(0).readyBrokers());
    }

    @Test
    void testClusterSummaryFields() {
        List<KafkaClusterResponse> clusters = List.of(
            buildCluster("prod", "kafka-prod", "Ready", "4.2.0", 3, 3)
        );
        when(kafkaService.listClusters(null)).thenReturn(clusters);

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.clusters().size());
        ClusterSummary summary = response.clusters().get(0);
        assertEquals("prod", summary.name());
        assertEquals("kafka-prod", summary.namespace());
        assertEquals("Ready", summary.readiness());
        assertEquals("4.2.0", summary.kafkaVersion());
        assertEquals(3, summary.brokers());
        assertEquals(3, summary.readyBrokers());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testTopicAndUserCounts() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        KafkaTopic topic1 = new KafkaTopic();
        KafkaTopic topic2 = new KafkaTopic();
        when(k8sService.queryResourcesByLabel(
            eq(KafkaTopic.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("prod")))
            .thenReturn(List.of(topic1, topic2));

        KafkaUser user1 = new KafkaUser();
        when(k8sService.queryResourcesByLabel(
            eq(KafkaUser.class), eq("kafka"),
            eq(ResourceLabels.STRIMZI_CLUSTER_LABEL), eq("prod")))
            .thenReturn(List.of(user1));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        ClusterSummary summary = response.clusters().get(0);
        assertEquals(2, summary.topicCount());
        assertEquals(1, summary.userCount());
    }

    @Test
    void testActiveRebalanceCounts() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(rebalanceService.listRebalances("kafka", "prod")).thenReturn(List.of(
            buildRebalance("rebalance-1", "Rebalancing"),
            buildRebalance("rebalance-2", "Ready"),
            buildRebalance("rebalance-3", "ProposalReady")
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(2, response.clusters().get(0).activeRebalances());
    }

    @Test
    void testConnectedConnectCount() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenReturn(List.of(
            buildConnect("my-connect", "kafka", "prod-kafka-bootstrap:9092"),
            buildConnect("other-connect", "kafka", "other-cluster-kafka-bootstrap:9092")
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.clusters().get(0).connectCount());
    }

    @Test
    void testSameNamedClustersInDifferentNamespacesAreCountedSeparately() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("my-cluster", "team-a", "Ready", "4.2.0", 3, 3),
            buildCluster("my-cluster", "team-b", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(null)).thenReturn(List.of(
            buildConnect("connect", "team-b", "my-cluster-kafka-bootstrap:9092")
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(0, summaryIn(response, "team-a").connectCount());
        assertEquals(1, summaryIn(response, "team-b").connectCount());
    }

    @Test
    void testConnectedBridgeCount() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(bridgeService.listBridges(null)).thenReturn(List.of(
            buildBridge("my-bridge", "kafka", "prod-kafka-bootstrap:9092")
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.clusters().get(0).bridgeCount());
    }

    @Test
    void testConnectedMirrorMakerCount() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(mirrorMakerService.listMirrorMakers(null)).thenReturn(List.of(
            buildMirrorMaker("my-mm2", "kafka",
                new ClusterInfo("prod", "prod-kafka-bootstrap:9092", null, null),
                new ClusterInfo("source-cluster", "source-kafka-bootstrap.other.svc:9092", null, null))
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.clusters().get(0).mirrorMakerCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testFailedResourceQueryReturnsNullAndReportsError() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(k8sService.queryResourcesByLabel(
            eq(KafkaTopic.class), anyString(), anyString(), anyString()))
            .thenThrow(new RuntimeException("API unavailable"));
        when(k8sService.queryResourcesByLabel(
            eq(KafkaUser.class), anyString(), anyString(), anyString()))
            .thenThrow(new RuntimeException("API unavailable"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        ClusterSummary summary = response.clusters().get(0);
        assertNull(summary.topicCount());
        assertNull(summary.userCount());
        assertNotNull(summary.resourceErrors());
        assertTrue(summary.resourceErrors().contains("KafkaTopic"));
        assertTrue(summary.resourceErrors().contains("KafkaUser"));
        assertNull(response.resourceErrors());
    }

    @Test
    void testBulkFetchFailureReportsFleetError() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));
        when(connectService.listConnects(any()))
            .thenThrow(new RuntimeException("CRD not installed"));
        when(bridgeService.listBridges(any()))
            .thenThrow(new RuntimeException("CRD not installed"));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertNotNull(response.resourceErrors());
        assertTrue(response.resourceErrors().contains("KafkaConnect"));
        assertTrue(response.resourceErrors().contains("KafkaBridge"));
        ClusterSummary summary = response.clusters().get(0);
        assertNull(summary.connectCount());
        assertNull(summary.bridgeCount());
        assertNotNull(summary.mirrorMakerCount());
        assertNotNull(summary.resourceErrors());
        assertTrue(summary.resourceErrors().contains("KafkaConnect"));
        assertTrue(summary.resourceErrors().contains("KafkaBridge"));
    }

    @Test
    void testSuccessfulQueriesReportNoErrors() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka", "Ready", "4.2.0", 3, 3)
        ));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertNull(response.resourceErrors());
        assertNull(response.clusters().get(0).resourceErrors());
        assertEquals(0, response.clusters().get(0).topicCount());
        assertEquals(0, response.clusters().get(0).userCount());
    }

    // ---- Test helpers ----

    private static KafkaClusterResponse buildCluster(String name, String namespace,
                                                      String readiness, String version,
                                                      int expected, int ready) {
        return KafkaClusterResponse.of(
            name, namespace, "Kafka", version, null,
            null, null, null, readiness,
            null, null, RoleReplicasInfo.of(expected, ready, null, null), null,
            null, null, null, null, null, 1000L, null, null, null, null, List.of());
    }

    private static KafkaRebalanceResponse buildRebalance(String name, String state) {
        return KafkaRebalanceResponse.of(
            name, "kafka", "prod", state, null, null, null, null, null, null, null, null);
    }

    private static KafkaConnectResponse buildConnect(String name, String namespace, String bootstrapServers) {
        return KafkaConnectResponse.of(
            name, namespace, "Ready", null, null, bootstrapServers,
            null, null, null, null, null, null, null, null);
    }

    private static KafkaBridgeResponse buildBridge(String name, String namespace, String bootstrapServers) {
        return KafkaBridgeResponse.of(
            name, namespace, "Ready", null, bootstrapServers,
            null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
    }

    /** A list-shaped MirrorMaker2 summary: target first in {@code clusters}, then each mirror source. */
    private static KafkaMirrorMaker2Response buildMirrorMaker(String name, String namespace,
                                                               ClusterInfo target, ClusterInfo... sources) {
        List<ClusterInfo> clusters = new ArrayList<>();
        clusters.add(target);
        clusters.addAll(List.of(sources));
        return KafkaMirrorMaker2Response.summary(name, namespace, "Ready", null, target.alias(),
            Arrays.stream(sources).map(ClusterInfo::alias).toList(), clusters, null, null);
    }

    private static KubernetesQueryException forbidden(String kind) {
        return new KubernetesQueryException("Failed to query " + kind + " across all namespaces (403 Forbidden)",
            new KubernetesClientException("Forbidden", 403, null));
    }

    private static KubernetesQueryException serverError(String kind) {
        return new KubernetesQueryException("Failed to query " + kind + " across all namespaces (503 Unavailable)",
            new KubernetesClientException("Unavailable", 503, null));
    }

    private static ClusterSummary summaryIn(KafkaFleetOverviewResponse response, String namespace) {
        return response.clusters().stream()
            .filter(c -> namespace.equals(c.namespace()))
            .findFirst()
            .orElseThrow();
    }

    @Test
    @DisplayName("getFleetOverview_pausedAndReconcilingClusters_countedSeparatelyAndWarned")
    void getFleetOverview_pausedAndReconcilingClusters_countedSeparatelyAndWarned() {
        when(kafkaService.listClusters(null)).thenReturn(List.of(
            buildCluster("prod", "kafka-prod", "Ready", "4.2.0", 3, 3),
            buildCluster("paused", "kafka-paused", "Paused", "4.2.0", 3, 3),
            buildCluster("stale", "kafka-stale", "Reconciling", "4.2.0", 3, 3)));

        KafkaFleetOverviewResponse response = fleetOverviewService.getFleetOverview(null);

        assertEquals(1, response.statusDistribution().ready());
        assertEquals(1, response.statusDistribution().paused());
        assertEquals(1, response.statusDistribution().reconciling());
        assertEquals(0, response.statusDistribution().unknown());
        assertEquals(List.of("Paused", "Reconciling"),
            response.warnings().stream().map(KafkaFleetOverviewResponse.ClusterWarning::warningType).toList());
    }
}
