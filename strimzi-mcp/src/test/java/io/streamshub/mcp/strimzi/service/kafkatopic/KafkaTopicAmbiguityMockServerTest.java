/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkatopic;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.PaginatedResponse;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.service.KubernetesResourceServiceTestFactory;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.KafkaBuilder;
import io.strimzi.api.kafka.model.topic.KafkaTopicBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link KafkaTopicService#listTopics} against a CRUD mock API server holding same-named
 * Kafka clusters in two namespaces.
 */
@EnableKubernetesMockClient(crud = true)
class KafkaTopicAmbiguityMockServerTest {

    private static final String NS_A = "strimzi-kafka";
    private static final String NS_B = "strimzi-kafka-2";
    private static final String CLUSTER = "mcp-cluster";

    KubernetesClient client;

    private KafkaTopicService service;

    KafkaTopicAmbiguityMockServerTest() {
    }

    @BeforeEach
    void setUp() {
        service = new KafkaTopicService();
        service.k8sService = KubernetesResourceServiceTestFactory.forClient(client);
        service.defaultPageSize = 100;
        service.maxTopicListSize = 5000;
    }

    @Test
    @DisplayName("listTopics_sameNamedClustersInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testListTopicsSameNamedClustersInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createCluster(NS_A);
        createCluster(NS_B);
        createTopic(NS_A, "orders");
        createTopic(NS_B, "payments");

        McpException ex = assertThrows(McpException.class,
            () -> service.listTopics(null, CLUSTER, null, null, null, null));

        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertTrue(data.candidates().containsAll(List.of(NS_A, NS_B)), data.candidates().toString());
    }

    @Test
    @DisplayName("listTopics_sameNamedClustersWithNamespace_returnsOnlyThatClustersTopics")
    void testListTopicsSameNamedClustersWithNamespaceReturnsOnlyThatClustersTopics() {
        createCluster(NS_A);
        createCluster(NS_B);
        createTopic(NS_A, "orders");
        createTopic(NS_B, "payments");

        PaginatedResponse<KafkaTopicResponse> result = service.listTopics(NS_B, CLUSTER, null, null, null, null);

        assertEquals(1, result.items().size());
        assertEquals("payments", result.items().getFirst().name());
    }

    @Test
    @DisplayName("listTopics_singleCluster_listsAcrossNamespaces")
    void testListTopicsSingleClusterListsAcrossNamespaces() {
        createCluster(NS_A);
        createTopic(NS_A, "orders");

        PaginatedResponse<KafkaTopicResponse> result = service.listTopics(null, CLUSTER, null, null, null, null);

        assertEquals(1, result.items().size());
        assertEquals(NS_A, result.items().getFirst().namespace());
    }

    @Test
    @DisplayName("listTopics_topicsInWatchedNamespace_candidatesAreTheTopicNamespaces")
    void testListTopicsTopicsInWatchedNamespaceCandidatesAreTheTopicNamespaces() {
        createCluster(NS_A);
        createCluster(NS_B);
        createTopic("topics-a", "orders");

        McpException ex = assertThrows(McpException.class,
            () -> service.listTopics(null, CLUSTER, null, null, null, null));

        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals(List.of("topics-a"), data.candidates());
        assertTrue(ex.getMessage().contains("Topic Operator"), ex.getMessage());
        assertEquals(1, service.listTopics("topics-a", CLUSTER, null, null, null, null).items().size());
    }

    @Test
    @DisplayName("listTopics_noTopics_candidatesFallBackToTheKafkaNamespaces")
    void testListTopicsNoTopicsCandidatesFallBackToTheKafkaNamespaces() {
        createCluster(NS_A);
        createCluster(NS_B);

        McpException ex = assertThrows(McpException.class,
            () -> service.listTopics(null, CLUSTER, null, null, null, null));

        assertEquals(List.of(NS_A, NS_B), ((McpErrorData) ex.getData()).candidates());
    }

    private void createCluster(final String namespace) {
        client.resource(new KafkaBuilder()
            .withNewMetadata().withName(CLUSTER).withNamespace(namespace).endMetadata()
            .withNewSpec().withNewKafka().withVersion("4.3.1").endKafka().endSpec()
            .build()).create();
    }

    private void createTopic(final String namespace, final String name) {
        client.resource(new KafkaTopicBuilder()
            .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(Map.of(ResourceLabels.STRIMZI_CLUSTER_LABEL, CLUSTER))
            .endMetadata()
            .withNewSpec().withPartitions(1).withReplicas(1).endSpec()
            .build()).create();
    }
}
