/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.util;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.quarkiverse.mcp.server.JsonRpcErrorCodes;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.strimzi.api.kafka.model.kafka.Kafka;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link KafkaClusterChecks}.
 */
class KafkaClusterChecksTest {

    private KubernetesResourceService k8sService;

    KafkaClusterChecksTest() {
    }

    @BeforeEach
    void setUp() {
        k8sService = mock(KubernetesResourceService.class);
    }

    @Test
    @DisplayName("An existing cluster passes")
    void testRequireClusterExistsClusterExistsPasses() {
        when(k8sService.resourceExists(Kafka.class, "kafka", "my-cluster")).thenReturn(true);

        assertDoesNotThrow(() -> KafkaClusterChecks.requireClusterExists(k8sService, "kafka", "my-cluster"));
    }

    @Test
    @DisplayName("A cluster name that matches no Kafka throws RESOURCE_NOT_FOUND naming it")
    void testRequireClusterExistsNoSuchClusterThrowsNotFound() {
        when(k8sService.resourceExists(Kafka.class, "kafka", "missing")).thenReturn(false);

        McpException ex = assertThrows(McpException.class,
            () -> KafkaClusterChecks.requireClusterExists(k8sService, "kafka", "missing"));

        assertEquals(JsonRpcErrorCodes.RESOURCE_NOT_FOUND, ex.getJsonRpcErrorCode());
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, data.category());
        assertEquals("missing", data.resourceName());
        assertTrue(ex.getMessage().contains("list_kafka_clusters"), ex.getMessage());
    }

    @Test
    @DisplayName("A not-found error carries the caller's hint")
    void testRequireClusterExistsWithHintAppendsHint() {
        when(k8sService.resourceExists(Kafka.class, null, "missing")).thenReturn(false);

        McpException ex = assertThrows(McpException.class,
            () -> KafkaClusterChecks.requireClusterExists(k8sService, null, "missing", "Check the clusterName."));

        assertTrue(ex.getMessage().contains("Check the clusterName."), ex.getMessage());
    }

    @Test
    @DisplayName("When the Kafka resources cannot be read (403) the check passes, so the caller keeps its empty list")
    void testRequireClusterExistsKafkaUnreadablePasses() {
        when(k8sService.resourceExists(Kafka.class, "kafka", "my-cluster"))
            .thenThrow(new KubernetesQueryException("Forbidden", null));

        assertDoesNotThrow(() -> KafkaClusterChecks.requireClusterExists(k8sService, "kafka", "my-cluster"));
    }

    @Test
    @DisplayName("A cluster name used in two namespaces throws AMBIGUOUS with both namespaces")
    void testRequireUniqueClusterSameNameInTwoNamespacesThrowsAmbiguous() {
        when(k8sService.queryResourcesInAnyNamespace(Kafka.class)).thenReturn(List.of(
            kafka("my-cluster", "ns-a"), kafka("my-cluster", "ns-b"), kafka("other", "ns-c")));

        McpException ex = assertThrows(McpException.class,
            () -> KafkaClusterChecks.requireUniqueCluster(k8sService, "my-cluster"));

        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals(List.of("ns-a", "ns-b"), data.candidates());
    }

    @Test
    @DisplayName("A cluster name used in one namespace, or in none, passes")
    void testRequireUniqueClusterSingleOrNoMatchPasses() {
        when(k8sService.queryResourcesInAnyNamespace(Kafka.class)).thenReturn(List.of(
            kafka("my-cluster", "ns-a"), kafka("other", "ns-b")));

        assertDoesNotThrow(() -> KafkaClusterChecks.requireUniqueCluster(k8sService, "my-cluster"));
        assertDoesNotThrow(() -> KafkaClusterChecks.requireUniqueCluster(k8sService, "missing"));
    }

    @Test
    @DisplayName("When the Kafka resources cannot be read the uniqueness check passes")
    void testRequireUniqueClusterKafkaUnreadablePasses() {
        when(k8sService.queryResourcesInAnyNamespace(Kafka.class))
            .thenThrow(new KubernetesQueryException("Forbidden", null));

        assertDoesNotThrow(() -> KafkaClusterChecks.requireUniqueCluster(k8sService, "my-cluster"));
    }

    private static Kafka kafka(final String name, final String namespace) {
        Kafka kafka = new Kafka();
        kafka.setMetadata(new ObjectMetaBuilder().withName(name).withNamespace(namespace).build());
        return kafka;
    }
}
