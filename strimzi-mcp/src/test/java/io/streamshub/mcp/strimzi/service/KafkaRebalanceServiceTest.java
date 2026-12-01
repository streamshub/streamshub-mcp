/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.strimzi.api.kafka.model.rebalance.KafkaRebalance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
/**
 * Service-level tests for {@link KafkaRebalanceService} with mocked Kubernetes.
 */
@QuarkusTest
class KafkaRebalanceServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    KafkaRebalanceService rebalanceService;

    KafkaRebalanceServiceTest() {
    }

    @BeforeEach
    void setUp() {
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, KafkaRebalance.class);
    }

    /**
     * Verify list returns empty for various namespace/cluster filter combinations.
     *
     * @param namespace   the namespace filter
     * @param clusterName the cluster name filter
     */
    @ParameterizedTest
    @CsvSource(value = {
        "kafka,",
        "kafka,my-cluster",
        ",",
        ",my-cluster"
    })
    void testListRebalancesReturnsEmpty(final String namespace, final String clusterName) {
        List<KafkaRebalanceResponse> result = rebalanceService.listRebalances(
            namespace, clusterName);

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    /**
     * Verify get throws when rebalance name is null.
     */
    @Test
    void testGetRebalanceThrowsWhenNameNull() {
        McpException ex = assertThrows(McpException.class,
            () -> rebalanceService.getRebalance("kafka", null));

        assertTrue(ex.getMessage().contains("required"));
    }

    /**
     * Verify get throws when rebalance is not found in namespace.
     */
    @Test
    void testGetRebalanceThrowsWhenNotFoundInNamespace() {
        McpException ex = assertThrows(McpException.class,
            () -> rebalanceService.getRebalance("kafka", "nonexistent"));

        assertTrue(ex.getMessage().contains("not found"));
        assertTrue(ex.getMessage().contains("namespace"));
    }

    /**
     * Verify get throws when rebalance is not found in any namespace.
     */
    @Test
    void testGetRebalanceThrowsWhenNotFoundInAnyNamespace() {
        McpException ex = assertThrows(McpException.class,
            () -> rebalanceService.getRebalance(null, "nonexistent"));

        assertTrue(ex.getMessage().contains("not found"));
        assertTrue(ex.getMessage().contains("any namespace"));
    }

    /**
     * Verify active rebalance states are correctly identified.
     *
     * @param state the rebalance state name
     */
    @ParameterizedTest
    @ValueSource(strings = {"New", "PendingProposal", "ProposalReady", "Rebalancing", "Stopped"})
    void testIsActiveRebalanceStateTrue(final String state) {
        assertTrue(KafkaRebalanceService.isActiveRebalanceState(state));
    }

    /**
     * Verify terminal and unknown rebalance states are not active.
     *
     * @param state the rebalance state name
     */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Ready", "NotReady", "ReconciliationPaused", "Unknown"})
    void testIsActiveRebalanceStateFalse(final String state) {
        assertFalse(KafkaRebalanceService.isActiveRebalanceState(state));
    }

    /**
     * Verify get throws for invalid K8s name format.
     */
    @Test
    void testGetRebalanceThrowsForInvalidName() {
        assertThrows(McpException.class,
            () -> rebalanceService.getRebalance("kafka", "INVALID_NAME"));
    }

    /**
     * Verify the state is the rebalance state condition even when a Warning condition comes first.
     *
     * @param state the rebalance state condition type
     */
    @ParameterizedTest
    @ValueSource(strings = {"ProposalReady", "PendingProposal", "Rebalancing"})
    @DisplayName("getRebalance_warningConditionFirst_returnsRebalanceState")
    void getRebalance_warningConditionFirst_returnsRebalanceState(final String state) {
        KafkaRebalance rebalance = Serialization.unmarshal(rebalanceJson(
            "{\"type\":\"Warning\",\"status\":\"True\",\"reason\":\"DeprecatedFields\","
                + "\"message\":\"Resource uses a deprecated field\"},"
                + "{\"type\":\"" + state + "\",\"status\":\"True\"}"), KafkaRebalance.class);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaRebalance.class, List.of(rebalance));

        String actual = rebalanceService.getRebalance("kafka", "my-rebalance").state();

        assertEquals(state, actual);
        assertTrue(KafkaRebalanceService.isActiveRebalanceState(actual));
    }

    /**
     * Verify a false rebalance-state condition is skipped and the true one is used.
     */
    @Test
    @DisplayName("getRebalance_falseConditionBeforeTrueOne_returnsTrueState")
    void getRebalance_falseConditionBeforeTrueOne_returnsTrueState() {
        KafkaRebalance rebalance = Serialization.unmarshal(rebalanceJson(
            "{\"type\":\"Warning\",\"status\":\"True\"},"
                + "{\"type\":\"PendingProposal\",\"status\":\"False\"},"
                + "{\"type\":\"Ready\",\"status\":\"True\"}"), KafkaRebalance.class);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaRebalance.class, List.of(rebalance));

        assertEquals("Ready", rebalanceService.getRebalance("kafka", "my-rebalance").state());
    }

    /**
     * Verify a lone Warning condition keeps today's behaviour (reported as the state).
     */
    @Test
    @DisplayName("getRebalance_onlyWarningCondition_returnsWarning")
    void getRebalance_onlyWarningCondition_returnsWarning() {
        KafkaRebalance rebalance = Serialization.unmarshal(rebalanceJson(
            "{\"type\":\"Warning\",\"status\":\"True\"}"), KafkaRebalance.class);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaRebalance.class, List.of(rebalance));

        assertEquals("Warning", rebalanceService.getRebalance("kafka", "my-rebalance").state());
    }

    private static String rebalanceJson(final String conditions) {
        return "{\"apiVersion\":\"kafka.strimzi.io/v1\",\"kind\":\"KafkaRebalance\","
            + "\"metadata\":{\"name\":\"my-rebalance\",\"namespace\":\"kafka\","
            + "\"labels\":{\"strimzi.io/cluster\":\"my-cluster\"}},\"spec\":{},"
            + "\"status\":{\"conditions\":[" + conditions + "]}}";
    }
}
