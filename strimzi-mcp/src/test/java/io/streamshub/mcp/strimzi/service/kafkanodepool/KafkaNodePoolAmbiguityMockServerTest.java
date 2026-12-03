/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkanodepool;

import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.PodSummaryResponse;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.service.KubernetesResourceServiceTestFactory;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.KafkaBuilder;
import io.strimzi.api.kafka.model.nodepool.KafkaNodePoolBuilder;
import io.strimzi.api.kafka.model.nodepool.ProcessRoles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link KafkaNodePoolService} against a CRUD mock API server holding same-named clusters and
 * node pools in two namespaces.
 */
@EnableKubernetesMockClient(crud = true)
class KafkaNodePoolAmbiguityMockServerTest {

    private static final String NS_A = "strimzi-kafka";
    private static final String NS_B = "strimzi-kafka-2";
    private static final String CLUSTER = "mcp-cluster";
    private static final String POOL = "dup-combined";

    KubernetesClient client;

    private KafkaNodePoolService service;

    KafkaNodePoolAmbiguityMockServerTest() {
    }

    @BeforeEach
    void setUp() {
        service = new KafkaNodePoolService();
        service.k8sService = KubernetesResourceServiceTestFactory.forClient(client);
        service.podsService = KubernetesResourceServiceTestFactory.podsServiceForClient(client);
    }

    @Test
    @DisplayName("listNodePools_sameNamedClustersInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testListNodePoolsSameNamedClustersInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createCluster(NS_A);
        createCluster(NS_B);
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, CLUSTER);

        McpException ex = assertThrows(McpException.class, () -> service.listNodePools(null, CLUSTER));

        assertAmbiguous(ex, NS_A, NS_B);
    }

    @Test
    @DisplayName("listNodePools_sameNamedClustersWithNamespace_returnsOnlyThatClustersPools")
    void testListNodePoolsSameNamedClustersWithNamespaceReturnsOnlyThatClustersPools() {
        createCluster(NS_A);
        createCluster(NS_B);
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, "other-pool", CLUSTER);

        List<KafkaNodePoolResponse> pools = service.listNodePools(NS_B, CLUSTER);

        assertEquals(1, pools.size());
        assertEquals("other-pool", pools.getFirst().name());
        assertEquals(NS_B, pools.getFirst().namespace());
    }

    @Test
    @DisplayName("listNodePools_singleCluster_listsAcrossNamespaces")
    void testListNodePoolsSingleClusterListsAcrossNamespaces() {
        createCluster(NS_A);
        createPool(NS_A, POOL, CLUSTER);

        List<KafkaNodePoolResponse> pools = service.listNodePools(null, CLUSTER);

        assertEquals(1, pools.size());
        assertEquals(NS_A, pools.getFirst().namespace());
    }

    @Test
    @DisplayName("listNodePools_unknownCluster_throwsNotFound")
    void testListNodePoolsUnknownClusterThrowsNotFound() {
        McpException ex = assertThrows(McpException.class, () -> service.listNodePools(null, "missing"));

        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) ex.getData()).category());
    }

    @Test
    @DisplayName("getNodePool_sameNamePoolInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testGetNodePoolSameNamePoolInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, CLUSTER);

        McpException ex = assertThrows(McpException.class, () -> service.getNodePool(null, null, POOL));
        McpException withCluster = assertThrows(McpException.class, () -> service.getNodePool(null, CLUSTER, POOL));

        assertAmbiguous(ex, NS_A, NS_B);
        assertAmbiguous(withCluster, NS_A, NS_B);
    }

    @Test
    @DisplayName("getNodePool_sameNamePoolDifferentClusters_clusterNameDisambiguates")
    void testGetNodePoolSameNamePoolDifferentClustersClusterNameDisambiguates() {
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, "other-cluster");

        KafkaNodePoolResponse pool = service.getNodePool(null, "other-cluster", POOL);

        assertEquals(NS_B, pool.namespace());
    }

    @Test
    @DisplayName("getNodePool_sameNamePoolInTwoNamespacesWithNamespace_returnsThatPool")
    void testGetNodePoolSameNamePoolInTwoNamespacesWithNamespaceReturnsThatPool() {
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, CLUSTER);

        KafkaNodePoolResponse pool = service.getNodePool(NS_B, CLUSTER, POOL);

        assertEquals(NS_B, pool.namespace());
    }

    @Test
    @DisplayName("getNodePool_singlePool_resolvesWithoutNamespace")
    void testGetNodePoolSinglePoolResolvesWithoutNamespace() {
        createPool(NS_A, POOL, CLUSTER);

        KafkaNodePoolResponse pool = service.getNodePool(null, null, POOL);

        assertEquals(NS_A, pool.namespace());
    }

    @Test
    @DisplayName("getNodePoolPods_sameNamePoolInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testGetNodePoolPodsSameNamePoolInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, CLUSTER);

        McpException ex = assertThrows(McpException.class, () -> service.getNodePoolPods(null, null, POOL));

        assertAmbiguous(ex, NS_A, NS_B);
    }

    @Test
    @DisplayName("getNodePoolPods_sameNamePoolInTwoNamespacesWithNamespace_returnsThatNamespacesPods")
    void testGetNodePoolPodsSameNamePoolInTwoNamespacesWithNamespaceReturnsThatNamespacesPods() {
        createPool(NS_A, POOL, CLUSTER);
        createPool(NS_B, POOL, CLUSTER);
        createPod(NS_A, POOL + "-0");
        createPod(NS_B, POOL + "-1");

        List<PodSummaryResponse.PodInfo> pods = service.getNodePoolPods(NS_B, CLUSTER, POOL);

        assertEquals(1, pods.size());
        assertEquals(POOL + "-1", pods.getFirst().name());
    }

    @Test
    @DisplayName("getNodePoolPods_invalidNodePoolName_throwsInvalidParams")
    void testGetNodePoolPodsInvalidNodePoolNameThrowsInvalidParams() {
        McpException ex = assertThrows(McpException.class, () -> service.getNodePoolPods(null, null, "Bad_Name"));

        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) ex.getData()).category());
    }

    private static void assertAmbiguous(final McpException ex, final String... namespaces) {
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertTrue(data.candidates().containsAll(List.of(namespaces)), data.candidates().toString());
    }

    private void createCluster(final String namespace) {
        client.resource(new KafkaBuilder()
            .withNewMetadata().withName(CLUSTER).withNamespace(namespace).endMetadata()
            .withNewSpec().withNewKafka().withVersion("4.3.1").endKafka().endSpec()
            .build()).create();
    }

    private void createPool(final String namespace, final String name, final String cluster) {
        client.resource(new KafkaNodePoolBuilder()
            .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(Map.of(ResourceLabels.STRIMZI_CLUSTER_LABEL, cluster))
            .endMetadata()
            .withNewSpec()
                .withReplicas(1)
                .withRoles(List.of(ProcessRoles.BROKER, ProcessRoles.CONTROLLER))
                .withNewEphemeralStorage().endEphemeralStorage()
            .endSpec()
            .build()).create();
    }

    private void createPod(final String namespace, final String name) {
        client.resource(new PodBuilder()
            .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(Map.of(StrimziConstants.Labels.POOL_NAME, POOL))
            .endMetadata()
            .build()).create();
    }
}
