/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkauser;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.service.KubernetesResourceServiceTestFactory;
import io.streamshub.mcp.strimzi.dto.kafkauser.KafkaUserResponse;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.KafkaBuilder;
import io.strimzi.api.kafka.model.user.KafkaUserBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link KafkaUserService} list and ACL matrix against a CRUD mock API server holding
 * same-named Kafka clusters in two namespaces.
 */
@EnableKubernetesMockClient(crud = true)
class KafkaUserAmbiguityMockServerTest {

    private static final String NS_A = "strimzi-kafka";
    private static final String NS_B = "strimzi-kafka-2";
    private static final String CLUSTER = "mcp-cluster";

    KubernetesClient client;

    private KafkaUserService service;

    KafkaUserAmbiguityMockServerTest() {
    }

    @BeforeEach
    void setUp() {
        service = new KafkaUserService();
        service.k8sService = KubernetesResourceServiceTestFactory.forClient(client);
    }

    @Test
    @DisplayName("listUsers_sameNamedClustersInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testListUsersSameNamedClustersInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser(NS_A, "alice");
        createUser(NS_B, "bob");

        McpException ex = assertThrows(McpException.class, () -> service.listUsers(null, CLUSTER));

        assertAmbiguous(ex);
    }

    @Test
    @DisplayName("listUsers_sameNamedClustersWithNamespace_returnsOnlyThatClustersUsers")
    void testListUsersSameNamedClustersWithNamespaceReturnsOnlyThatClustersUsers() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser(NS_A, "alice");
        createUser(NS_B, "bob");

        List<KafkaUserResponse> users = service.listUsers(NS_B, CLUSTER);

        assertEquals(1, users.size());
        assertEquals("bob", users.getFirst().name());
    }

    @Test
    @DisplayName("listUsers_singleCluster_listsAcrossNamespaces")
    void testListUsersSingleClusterListsAcrossNamespaces() {
        createCluster(NS_A);
        createUser(NS_A, "alice");
        createUser(NS_B, "bob");

        List<KafkaUserResponse> users = service.listUsers(null, CLUSTER);

        assertEquals(2, users.size());
    }

    @Test
    @DisplayName("listUsers_noClusterName_listsAllWithoutAmbiguityCheck")
    void testListUsersNoClusterNameListsAllWithoutAmbiguityCheck() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser(NS_A, "alice");
        createUser(NS_B, "bob");

        assertEquals(2, service.listUsers(null, null).size());
    }

    @Test
    @DisplayName("getAclMatrix_sameNamedClustersInTwoNamespaces_throwsAmbiguousWithBothCandidates")
    void testGetAclMatrixSameNamedClustersInTwoNamespacesThrowsAmbiguousWithBothCandidates() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser(NS_A, "alice");
        createUser(NS_B, "bob");

        McpException ex = assertThrows(McpException.class, () -> service.getAclMatrix(null, CLUSTER, "topic"));

        assertAmbiguous(ex);
    }

    @Test
    @DisplayName("getAclMatrix_sameNamedClustersWithNamespace_succeeds")
    void testGetAclMatrixSameNamedClustersWithNamespaceSucceeds() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser(NS_A, "alice");

        assertEquals(CLUSTER, service.getAclMatrix(NS_A, CLUSTER, "topic").cluster());
    }

    @Test
    @DisplayName("listUsers_usersInWatchedNamespace_candidatesAreTheUserNamespaces")
    void testListUsersUsersInWatchedNamespaceCandidatesAreTheUserNamespaces() {
        createCluster(NS_A);
        createCluster(NS_B);
        createUser("users-a", "alice");

        McpException ex = assertThrows(McpException.class, () -> service.listUsers(null, CLUSTER));

        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals(List.of("users-a"), data.candidates());
        assertTrue(ex.getMessage().contains("User Operator"), ex.getMessage());
        assertEquals(1, service.listUsers("users-a", CLUSTER).size());
    }

    private static void assertAmbiguous(final McpException ex) {
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals("Kafka cluster", data.resourceKind());
        assertTrue(data.candidates().containsAll(List.of(NS_A, NS_B)), data.candidates().toString());
    }

    private void createCluster(final String namespace) {
        client.resource(new KafkaBuilder()
            .withNewMetadata().withName(CLUSTER).withNamespace(namespace).endMetadata()
            .withNewSpec().withNewKafka().withVersion("4.3.1").endKafka().endSpec()
            .build()).create();
    }

    private void createUser(final String namespace, final String name) {
        client.resource(new KafkaUserBuilder()
            .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(Map.of(ResourceLabels.STRIMZI_CLUSTER_LABEL, CLUSTER))
            .endMetadata()
            .withNewSpec().endSpec()
            .build()).create();
    }
}
