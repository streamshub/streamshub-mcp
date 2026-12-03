/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeLogsResponse;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgePodsResponse;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeResponse;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.strimzi.api.kafka.model.bridge.KafkaBridge;
import io.strimzi.api.kafka.model.bridge.KafkaBridgeBuilder;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
/**
 * Service-level tests for {@link KafkaBridgeService} with mocked Kubernetes.
 */
@QuarkusTest
class KafkaBridgeServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    KafkaBridgeService bridgeService;

    KafkaBridgeServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.pods()).thenReturn(podOp);

        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, KafkaBridge.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);
    }

    /**
     * Verify list returns empty when no KafkaBridge resources exist.
     */
    @Test
    void testListBridgesReturnsEmptyWhenNoneExist() {
        List<KafkaBridgeResponse> result = bridgeService.listBridges("production");

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    /**
     * Verify get throws when bridge name is null.
     */
    @Test
    void testGetBridgeThrowsWhenNameIsNull() {
        McpException ex = assertThrows(McpException.class,
            () -> bridgeService.getBridge("kafka", null));

        assertTrue(ex.getMessage().contains("required"));
    }

    /**
     * Verify pods returns empty for a missing KafkaBridge.
     */
    @Test
    void testGetBridgePodsReturnsEmptyForMissingBridge() {
        KafkaBridgePodsResponse result = bridgeService.getBridgePods("kafka", "my-bridge");

        assertNotNull(result);
        assertEquals("kafka", result.namespace());
        assertEquals("my-bridge", result.bridgeName());
        assertNotNull(result.podSummary());
        assertEquals(0, result.podSummary().totalPods());
    }

    /**
     * Verify logs returns empty when no pods are found.
     */
    @Test
    void testGetBridgeLogsReturnsEmptyWhenNoPods() {
        io.streamshub.mcp.common.dto.LogCollectionParams params =
            io.streamshub.mcp.common.dto.LogCollectionParams.builder(200).build();
        KafkaBridgeLogsResponse result = bridgeService.getBridgeLogs("kafka", "my-bridge", params);

        assertNotNull(result);
        assertEquals("kafka", result.namespace());
        assertEquals("my-bridge", result.bridgeName());
        assertTrue(result.message().contains("No KafkaBridge pods found"));
    }

    /**
     * Verify get redacts secret values in the producer, consumer and admin client configs
     * but keeps non-secret keys.
     */
    @Test
    void testGetBridgeRedactsSecretConfigValues() {
        KafkaBridge bridge = new KafkaBridgeBuilder()
            .withNewMetadata().withName("my-bridge").withNamespace("kafka").endMetadata()
            .withNewSpec()
                .withBootstrapServers("my-cluster-kafka-bootstrap:9092")
                .withReplicas(1)
                .withNewHttp(8080)
                .withNewProducer().withConfig(Map.of("acks", "all", "ssl.key.password", "pw1")).endProducer()
                .withNewConsumer().withConfig(Map.of("group.id", "g", "sasl.jaas.config", "x required;"))
                    .endConsumer()
                .withNewAdminClient().withConfig(Map.of("client.id", "c", "oauth.client.secret", "s3"))
                    .endAdminClient()
            .endSpec()
            .build();
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaBridge.class, List.of(bridge));

        KafkaBridgeResponse response = bridgeService.getBridge("kafka", "my-bridge");

        assertEquals("all", response.producerConfig().get("acks"));
        assertEquals("[REDACTED]", response.producerConfig().get("ssl.key.password"));
        assertEquals("g", response.consumerConfig().get("group.id"));
        assertEquals("[REDACTED]", response.consumerConfig().get("sasl.jaas.config"));
        assertEquals("c", response.adminClientConfig().get("client.id"));
        assertEquals("[REDACTED]", response.adminClientConfig().get("oauth.client.secret"));
    }

    /**
     * Verify the status is derived from paused and stale reconciliation before the conditions.
     *
     * @param generation       metadata.generation
     * @param observed         status.observedGeneration, null when absent
     * @param pausedAnnotation whether strimzi.io/pause-reconciliation=true is set
     * @param pausedCondition  whether a ReconciliationPaused condition is reported
     * @param expected         the expected status
     */
    @ParameterizedTest(name = "generation={0} observed={1} annotation={2} condition={3} -> {4}")
    @MethodSource("io.streamshub.mcp.strimzi.service.ReconciliationFixtures#cases")
    @DisplayName("getBridge_reconciliationState_derivesStatus")
    void testGetBridgeDerivesStatusFromReconciliationState(final long generation, final Long observed,
            final boolean pausedAnnotation, final boolean pausedCondition, final String expected) {
        KafkaBridge resource = Serialization.unmarshal(ReconciliationFixtures.json("KafkaBridge", "my-bridge",
            null, generation, observed, pausedAnnotation, pausedCondition), KafkaBridge.class);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaBridge.class, List.of(resource));

        assertEquals(expected, bridgeService.getBridge("kafka", "my-bridge").readiness());
    }
}
