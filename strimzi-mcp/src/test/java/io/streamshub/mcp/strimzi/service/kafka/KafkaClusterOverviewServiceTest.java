/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.ReplicasInfo;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.RoleReplicasInfo;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectResponse;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.service.ReconciliationFixtures;
import io.streamshub.mcp.strimzi.service.draincleaner.DrainCleanerService;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectorService;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2Service;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.topic.KafkaTopicBuilder;
import io.strimzi.api.kafka.model.user.KafkaUser;
import io.strimzi.api.kafka.model.user.KafkaUserBuilder;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Service-level tests for {@link KafkaClusterOverviewService}, exercising its real
 * aggregation logic (summary, counts, bootstrap-based connected-resource filtering,
 * and per-section resilience) rather than mocking the service away.
 */
@QuarkusTest
class KafkaClusterOverviewServiceTest {

    private static final String CLUSTER = "my-cluster";
    private static final String NS = "kafka";

    @InjectMock
    KubernetesResourceService k8sService;

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    KafkaNodePoolService nodePoolService;

    @InjectMock
    StrimziOperatorService operatorService;

    @InjectMock
    KafkaRebalanceService rebalanceService;

    @InjectMock
    KafkaConnectService connectService;

    @InjectMock
    KafkaConnectorService connectorService;

    @InjectMock
    KafkaBridgeService bridgeService;

    @InjectMock
    KafkaMirrorMaker2Service mirrorMakerService;

    @InjectMock
    DrainCleanerService drainCleanerService;

    @Inject
    KafkaClusterOverviewService overviewService;

    KafkaClusterOverviewServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        lenient().when(kafkaService.getCluster(any(), anyString()))
            .thenReturn(buildCluster(CLUSTER, NS, "Ready", "4.2.0", 3, 3));
        lenient().when(k8sService.queryResourcesByLabel(any(Class.class), any(), anyString(), anyString()))
            .thenReturn(List.of());
        lenient().when(nodePoolService.listNodePools(any(), anyString())).thenReturn(List.of());
        lenient().when(operatorService.listOperators(any())).thenReturn(List.of());
        lenient().when(rebalanceService.listRebalances(any(), anyString())).thenReturn(List.of());
        lenient().when(connectService.listConnects(any())).thenReturn(List.of());
        lenient().when(connectorService.listConnectors(any(), anyString())).thenReturn(List.of());
        lenient().when(bridgeService.listBridges(any())).thenReturn(List.of());
        lenient().when(mirrorMakerService.listMirrorMakers(any())).thenReturn(List.of());
        lenient().when(drainCleanerService.listDrainCleaners(any())).thenReturn(List.of());
    }

    @Test
    void testOverviewBuildsClusterSummary() {
        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertNotNull(response);
        assertEquals(CLUSTER, response.cluster().name());
        assertEquals(NS, response.cluster().namespace());
        assertEquals("Ready", response.cluster().readiness());
        assertEquals("4.2.0", response.cluster().kafkaVersion());
        assertEquals(3, response.cluster().expectedBrokers());
        assertEquals(3, response.cluster().readyBrokers());
        assertNotNull(response.timestamp());
    }

    @Test
    void testConnectedConnectsFilteredByBootstrap() {
        KafkaConnectResponse matching = KafkaConnectResponse.of(
            "connect-a", NS, "Ready", ReplicasInfo.of(2, 2), "4.2.0",
            CLUSTER + "-kafka-bootstrap:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        KafkaConnectResponse unrelated = KafkaConnectResponse.of(
            "connect-b", NS, "Ready", ReplicasInfo.of(1, 1), "4.2.0",
            "other-cluster-kafka-bootstrap:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        when(connectService.listConnects(any())).thenReturn(List.of(matching, unrelated));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(1, response.kafkaConnects().size(),
            "Only the KafkaConnect pointing at this cluster's bootstrap should be included");
        assertEquals("connect-a", response.kafkaConnects().getFirst().name());
    }

    @Test
    void testOverviewIgnoresConnectInOtherNamespaceWithUnqualifiedAddress() {
        KafkaConnectResponse local = KafkaConnectResponse.of(
            "local", NS, "Ready", ReplicasInfo.of(1, 1), "4.2.0",
            CLUSTER + "-kafka-bootstrap:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        KafkaConnectResponse foreign = KafkaConnectResponse.of(
            "foreign", "other", "Ready", ReplicasInfo.of(1, 1), "4.2.0",
            CLUSTER + "-kafka-bootstrap:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        when(connectService.listConnects(any())).thenReturn(List.of(local, foreign));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(List.of("local"), response.kafkaConnects().stream().map(c -> c.name()).toList(),
            "An unqualified bootstrap address resolves in the Connect's own namespace");
    }

    @Test
    void testConnectorCountUsesConnectNamespace() {
        KafkaConnectResponse connect = KafkaConnectResponse.of(
            "my-connect", "team-b", "Ready", ReplicasInfo.of(1, 1), "4.2.0",
            CLUSTER + "-kafka-bootstrap." + NS + ".svc:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        when(connectService.listConnects(any())).thenReturn(List.of(connect));

        overviewService.getOverview(NS, CLUSTER);

        verify(connectorService).listConnectors("team-b", "my-connect");
    }

    @Test
    void testTopicAndUserReadyCountsSplit() {
        KafkaTopic readyTopic = new KafkaTopicBuilder()
            .withNewMetadata().withName("t-ready").endMetadata()
            .withNewStatus().addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus()
            .build();
        KafkaTopic notReadyTopic = new KafkaTopicBuilder()
            .withNewMetadata().withName("t-pending").endMetadata()
            .build();
        KafkaUser readyUser = new KafkaUserBuilder()
            .withNewMetadata().withName("u-ready").endMetadata()
            .withNewStatus().addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus()
            .build();

        when(k8sService.queryResourcesByLabel(eq(KafkaTopic.class), any(), anyString(), anyString()))
            .thenReturn(List.of(readyTopic, notReadyTopic));
        when(k8sService.queryResourcesByLabel(eq(KafkaUser.class), any(), anyString(), anyString()))
            .thenReturn(List.of(readyUser));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(2, response.topics().total());
        assertEquals(1, response.topics().ready());
        assertEquals(1, response.topics().notReady());
        assertEquals(1, response.users().total());
        assertEquals(1, response.users().ready());
    }

    @Test
    void testRebalanceStatesAggregated() {
        KafkaRebalanceResponse r1 = KafkaRebalanceResponse.of(
            "rb-1", NS, CLUSTER, "ProposalReady", null, null, null, null, null, null, List.of(), null);
        KafkaRebalanceResponse r2 = KafkaRebalanceResponse.of(
            "rb-2", NS, CLUSTER, "Ready", null, null, null, null, null, null, List.of(), null);
        when(rebalanceService.listRebalances(any(), anyString())).thenReturn(List.of(r1, r2));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(2, response.rebalances().total());
        assertEquals(1, response.rebalances().states().get("ProposalReady"));
        assertEquals(1, response.rebalances().states().get("Ready"));
    }

    @Test
    void testResilienceWhenNodePoolServiceThrows() {
        when(nodePoolService.listNodePools(any(), anyString()))
            .thenThrow(new RuntimeException("boom"));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertNull(response.nodePools(), "A failing node-pool query degrades to null");
        assertEquals(List.of("node_pools: lookup failed: boom"), response.warnings(),
            "The failed section is reported, not silently dropped");
        assertNotNull(response.cluster(), "The rest of the overview is still built");
        assertEquals(CLUSTER, response.cluster().name());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"operator", "node_pools", "topics", "users", "rebalances",
        "kafka_connects", "kafka_mirror_makers", "kafka_bridges", "drain_cleaner"})
    @DisplayName("getOverview_sectionLookupFails_omitsSectionAndWarns")
    void testGetOverviewSectionLookupFailsOmitsSectionAndWarns(final String section) {
        RuntimeException forbidden = new RuntimeException("403 Forbidden");
        switch (section) {
            case "operator" -> when(operatorService.listOperators(any())).thenThrow(forbidden);
            case "node_pools" -> when(nodePoolService.listNodePools(any(), anyString())).thenThrow(forbidden);
            case "topics" -> when(k8sService.queryResourcesByLabel(eq(KafkaTopic.class), any(), anyString(),
                anyString())).thenThrow(forbidden);
            case "users" -> when(k8sService.queryResourcesByLabel(eq(KafkaUser.class), any(), anyString(),
                anyString())).thenThrow(forbidden);
            case "rebalances" -> when(rebalanceService.listRebalances(any(), anyString())).thenThrow(forbidden);
            case "kafka_connects" -> when(connectService.listConnects(any())).thenThrow(forbidden);
            case "kafka_mirror_makers" -> when(mirrorMakerService.listMirrorMakers(any())).thenThrow(forbidden);
            case "kafka_bridges" -> when(bridgeService.listBridges(any())).thenThrow(forbidden);
            default -> when(drainCleanerService.listDrainCleaners(any())).thenThrow(forbidden);
        }

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(List.of(section + ": lookup failed: 403 Forbidden"), response.warnings());
        Object value = switch (section) {
            case "operator" -> response.operator();
            case "node_pools" -> response.nodePools();
            case "topics" -> response.topics();
            case "users" -> response.users();
            case "rebalances" -> response.rebalances();
            case "kafka_connects" -> response.kafkaConnects();
            case "kafka_mirror_makers" -> response.kafkaMirrorMakers();
            case "kafka_bridges" -> response.kafkaBridges();
            default -> response.drainCleaner();
        };
        assertNull(value, "A failed lookup omits the section");
    }

    @Test
    @DisplayName("getOverview_kubernetesQueryFails_warnsWithQueryMessageNotRawClientMessage")
    void testGetOverviewKubernetesQueryFailsWarnsWithQueryMessageNotRawClientMessage() {
        KubernetesClientException raw = new KubernetesClientException(
            "Failure executing: GET at: https://10.96.0.1:443/apis/apps/v1/deployments?labelSelector=app%3Dstrimzi."
                + " Message: deployments.apps is forbidden. Received status: Status(apiVersion=v1, code=403, ...)",
            403, null);
        when(operatorService.listOperators(any())).thenThrow(new KubernetesQueryException(
            "Failed to query Deployment by app=strimzi across all namespaces (403 Forbidden)", raw));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(List.of("operator: lookup failed: Failed to query Deployment by app=strimzi"
            + " across all namespaces (403 Forbidden)"), response.warnings());
    }

    @Test
    @DisplayName("getOverview_nothingFound_omitsSectionsWithoutWarnings")
    void testGetOverviewNothingFoundOmitsSectionsWithoutWarnings() {
        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertNull(response.operator());
        assertNull(response.drainCleaner());
        assertTrue(response.warnings().isEmpty(),
            "A resource that is genuinely absent is not a warning");
    }

    @Test
    @DisplayName("getOverview_connectorLookupFails_omitsConnectorCountAndWarns")
    void testGetOverviewConnectorLookupFailsOmitsConnectorCountAndWarns() {
        KafkaConnectResponse connect = KafkaConnectResponse.of(
            "my-connect", NS, "Ready", ReplicasInfo.of(1, 1), "4.2.0",
            CLUSTER + "-kafka-bootstrap:9092", null, null, List.of(), List.of(),
            null, null, null, null);
        when(connectService.listConnects(any())).thenReturn(List.of(connect));
        when(connectorService.listConnectors(any(), anyString())).thenThrow(new RuntimeException("403 Forbidden"));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(1, response.kafkaConnects().size());
        assertNull(response.kafkaConnects().getFirst().connectorCount(),
            "A connector count that could not be read is not 0");
        assertEquals(List.of("kafka_connectors(my-connect): lookup failed: 403 Forbidden"), response.warnings());
    }

    @Test
    @DisplayName("getOverview_queryFailsWithoutStatusCode_appendsRootCause")
    void testGetOverviewQueryFailsWithoutStatusCodeAppendsRootCause() {
        when(operatorService.listOperators(any())).thenThrow(new KubernetesQueryException(
            "Failed to query Deployment by app=strimzi across all namespaces",
            new KubernetesClientException("Operation timed out")));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(List.of("operator: lookup failed: Failed to query Deployment by app=strimzi"
            + " across all namespaces: Operation timed out"), response.warnings());
    }

    @Test
    @DisplayName("getOverview_clusterWarnings_copiedWithClusterPrefix")
    void testGetOverviewClusterWarningsCopiedWithClusterPrefix() {
        KafkaClusterResponse withWarnings = KafkaClusterResponse.of(
            CLUSTER, NS, "Kafka", "4.2.0", null,
            null, null, null, "Ready",
            null, null, RoleReplicasInfo.of(3, 0, null, null), null,
            null, null, null, null, null, 1000L, null, null, null, null,
            List.of("Could not determine ready replicas: boom"));
        when(kafkaService.getCluster(any(), anyString())).thenReturn(withWarnings);

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(List.of("cluster: Could not determine ready replicas: boom"), response.warnings());
    }

    @Test
    void testRequiresClusterName() {
        assertThrows(McpException.class, () -> overviewService.getOverview(NS, null));
    }

    private static KafkaClusterResponse buildCluster(final String name, final String namespace,
                                                     final String readiness, final String version,
                                                     final int expected, final int ready) {
        return KafkaClusterResponse.of(
            name, namespace, "Kafka", version, null,
            null, null, null, readiness,
            null, null, RoleReplicasInfo.of(expected, ready, null, null), null,
            null, null, null, null, null, 1000L, null, null, null, null, List.of());
    }

    @Test
    @DisplayName("getOverview_pausedOrStaleTopicAndUser_notCountedReady")
    void testOverviewDoesNotCountPausedOrStaleTopicAndUserAsReady() {
        KafkaTopic ready = Serialization.unmarshal(
            ReconciliationFixtures.json("KafkaTopic", "t-ready", CLUSTER, 1, 1L, false, false), KafkaTopic.class);
        KafkaTopic stale = Serialization.unmarshal(
            ReconciliationFixtures.json("KafkaTopic", "t-stale", CLUSTER, 3, 2L, false, false), KafkaTopic.class);
        KafkaTopic paused = Serialization.unmarshal(
            ReconciliationFixtures.json("KafkaTopic", "t-paused", CLUSTER, 1, 1L, true, false), KafkaTopic.class);
        KafkaUser pausedUser = Serialization.unmarshal(
            ReconciliationFixtures.json("KafkaUser", "u-paused", CLUSTER, 1, 1L, false, true), KafkaUser.class);
        when(k8sService.queryResourcesByLabel(eq(KafkaTopic.class), any(), anyString(), anyString()))
            .thenReturn(List.of(ready, stale, paused));
        when(k8sService.queryResourcesByLabel(eq(KafkaUser.class), any(), anyString(), anyString()))
            .thenReturn(List.of(pausedUser));

        KafkaClusterOverviewResponse response = overviewService.getOverview(NS, CLUSTER);

        assertEquals(3, response.topics().total());
        assertEquals(1, response.topics().ready());
        assertEquals(2, response.topics().notReady());
        assertEquals(0, response.users().ready());
    }
}
