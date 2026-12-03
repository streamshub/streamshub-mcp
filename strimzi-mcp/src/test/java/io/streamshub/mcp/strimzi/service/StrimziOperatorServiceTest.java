/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.PodSummaryResponse;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.guardrail.SensitiveKeys;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorConfigResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorLogsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorResponse;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
/**
 * Service-level tests for {@link StrimziOperatorService} with mocked Kubernetes.
 */
@QuarkusTest
class StrimziOperatorServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    StrimziOperatorService operatorService;

    StrimziOperatorServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.pods()).thenReturn(podOp);

        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deploymentOp =
            Mockito.mock(MixedOperation.class);
        AppsAPIGroupDSL appsApi = Mockito.mock(AppsAPIGroupDSL.class);
        Mockito.lenient().when(kubernetesClient.apps()).thenReturn(appsApi);
        Mockito.lenient().when(appsApi.deployments()).thenReturn(deploymentOp);

        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Deployment.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);
    }

    @Test
    void testGetOperatorLogsReturnsNotFoundWhenNoPodsExist() {
        setupEmptyPodResponses("kafka-system");

        StrimziOperatorLogsResponse result = operatorService.getOperatorLogs(
            "kafka-system", null, LogCollectionParams.of(null, null, 200, null));

        assertNotNull(result);
        assertEquals("kafka-system", result.namespace());
        assertNotNull(result.message());
        assertTrue(result.message().contains("No Strimzi operator pods found"));
    }

    @Test
    void testGetOperatorLogsNormalizesNamespaceInput() {
        setupEmptyPodResponses("kafka");

        StrimziOperatorLogsResponse result1 = operatorService.getOperatorLogs(
            "  KAFKA  ", null, LogCollectionParams.of(null, null, 200, null));
        StrimziOperatorLogsResponse result2 = operatorService.getOperatorLogs(
            "kafka", null, LogCollectionParams.of(null, null, 200, null));

        assertEquals("kafka", result1.namespace());
        assertEquals("kafka", result2.namespace());
    }

    @Test
    void testListOperatorsReturnsEmptyWhenNoneExist() {
        List<StrimziOperatorResponse> result = operatorService.listOperators("kafka-system");

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    void testGetEntityOperatorLogsReturnsNotFoundWhenNoPodsExist() {
        setupEmptyPodResponses("kafka");

        StrimziOperatorLogsResponse result = operatorService.getEntityOperatorLogs(
            "kafka", "my-cluster", LogCollectionParams.of(null, null, 200, null));

        assertNotNull(result);
        assertEquals("kafka", result.namespace());
        assertNotNull(result.message());
        assertTrue(result.message().contains("No Strimzi operator pods found"));
    }

    @Test
    void testGetOperatorConfigReturnsAllEnvVars() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(operatorDeployment()));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        // All env var names are returned, including credential-named ones
        assertTrue(result.config().containsKey("STRIMZI_FEATURE_GATES"), "Should contain STRIMZI_FEATURE_GATES");
        assertTrue(result.config().containsKey("STRIMZI_NAMESPACE"), "Should contain STRIMZI_NAMESPACE");
        assertTrue(result.config().containsKey("STRIMZI_KAFKA_IMAGES"), "Should contain STRIMZI_KAFKA_IMAGES");
        assertTrue(result.config().containsKey("STRIMZI_REGISTRY_PASSWORD"), "Should contain STRIMZI_REGISTRY_PASSWORD");
        assertTrue(result.config().containsKey("STRIMZI_WEBHOOK_TOKEN"), "Should contain STRIMZI_WEBHOOK_TOKEN");
        assertTrue(result.config().containsKey("STRIMZI_TLS_KEY"), "Should contain STRIMZI_TLS_KEY");
        assertTrue(result.config().containsKey("STRIMZI_CLIENT_SECRET"), "Should contain STRIMZI_CLIENT_SECRET");
    }

    @Test
    @DisplayName("Literal values of secret-named env vars are redacted, reference-style names are kept")
    void testGetOperatorConfigRedactsSecretNamedEnvValues() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(operatorDeployment()));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        assertEquals(SensitiveKeys.REDACTED, result.config().get("STRIMZI_REGISTRY_PASSWORD"));
        assertEquals(SensitiveKeys.REDACTED, result.config().get("STRIMZI_WEBHOOK_TOKEN"));
        assertEquals(SensitiveKeys.REDACTED, result.config().get("STRIMZI_TLS_KEY"));
        assertEquals(SensitiveKeys.REDACTED, result.config().get("STRIMZI_CLIENT_SECRET"));
        assertEquals("regcred", result.config().get("STRIMZI_IMAGE_PULL_SECRETS"));
        assertEquals("my-ca", result.config().get("STRIMZI_CLUSTER_CA_CERT_SECRET_NAME"));
        assertEquals("120000", result.config().get("STRIMZI_FULL_RECONCILIATION_INTERVAL_MS"));
    }

    @Test
    @DisplayName("A Deployment without the cluster-operator pod template label is not an operator")
    void testGetOperatorRejectsDeploymentWithoutOperatorLabel() {
        Deployment other = operatorDeployment();
        other.getSpec().getTemplate().getMetadata().setLabels(Map.of("app", "my-app"));
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, List.of(other));

        McpException getEx = assertThrows(McpException.class,
            () -> operatorService.getOperator("kafka-system", "strimzi-cluster-operator"));
        McpException configEx = assertThrows(McpException.class,
            () -> operatorService.getOperatorConfig("kafka-system", "strimzi-cluster-operator"));

        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) getEx.getData()).category());
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) configEx.getData()).category());
    }

    @Test
    @DisplayName("Auto-discovery skips selector matches that do not run the Cluster Operator")
    void testGetOperatorConfigDiscoverySkipsNonOperatorMatches() {
        Deployment operator = operatorDeployment();
        operator.getMetadata().setLabels(Map.of("app", "strimzi"));
        Deployment other = operatorDeployment();
        other.getMetadata().setName("strimzi-helper");
        other.getMetadata().setLabels(Map.of("app", "strimzi"));
        other.getSpec().getTemplate().getMetadata().setLabels(Map.of("app", "strimzi-helper"));
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, List.of(other, operator));

        StrimziOperatorConfigResponse inNamespace = operatorService.getOperatorConfig("kafka-system", null);
        StrimziOperatorConfigResponse anyNamespace = operatorService.getOperatorConfig(null, null);

        assertEquals("strimzi-cluster-operator", inNamespace.name());
        assertEquals("strimzi-cluster-operator", anyNamespace.name());
    }

    @Test
    @DisplayName("Listing skips selector matches without the cluster-operator pod template label")
    void testListOperatorsSkipsStandaloneOperators() {
        Deployment operator = operatorDeployment();
        operator.getMetadata().setLabels(Map.of("app", "strimzi"));
        Deployment standalone = operatorDeployment();
        standalone.getMetadata().setName("strimzi-topic-operator");
        standalone.getMetadata().setLabels(Map.of("app", "strimzi"));
        standalone.getSpec().getTemplate().getMetadata().setLabels(Map.of("name", "strimzi-topic-operator"));
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(standalone, operator));

        List<String> inNamespace = operatorService.listOperators("kafka-system").stream()
            .map(StrimziOperatorResponse::name).toList();
        List<String> anyNamespace = operatorService.listOperators(null).stream()
            .map(StrimziOperatorResponse::name).toList();

        assertEquals(List.of("strimzi-cluster-operator"), inNamespace);
        assertEquals(List.of("strimzi-cluster-operator"), anyNamespace);
    }

    @Test
    @DisplayName("A Deployment with the cluster-operator pod template label is returned")
    void testGetOperatorReturnsClusterOperatorDeployment() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(operatorDeployment()));

        StrimziOperatorResponse result = operatorService.getOperator("kafka-system", "strimzi-cluster-operator");

        assertEquals("strimzi-cluster-operator", result.name());
    }

    @Test
    @DisplayName("Cluster Operator and Entity Operator pods are described")
    void testGetOperatorPodDescribesOperatorPods() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Pod.class, List.of(
            pod("strimzi-cluster-operator-abc", Map.of("strimzi.io/kind", "cluster-operator")),
            pod("my-cluster-entity-operator-xyz", Map.of("strimzi.io/component-type", "entity-operator"))));

        PodSummaryResponse co = operatorService.getOperatorPod("kafka-system", "strimzi-cluster-operator-abc", null);
        PodSummaryResponse eo = operatorService.getOperatorPod("kafka-system", "my-cluster-entity-operator-xyz", "env");

        assertEquals("strimzi-cluster-operator-abc", co.pods().getFirst().name());
        assertEquals("my-cluster-entity-operator-xyz", eo.pods().getFirst().name());
        assertEquals(SensitiveKeys.REDACTED, eo.pods().getFirst().containers().getFirst().envVars().getFirst().value());
    }

    @Test
    @DisplayName("Kafka, Drain Cleaner and missing pods are all reported as not found")
    void testGetOperatorPodRejectsNonOperatorOrMissingPod() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Pod.class, List.of(
            pod("my-cluster-broker-0", Map.of("strimzi.io/kind", "Kafka", "strimzi.io/component-type", "kafka")),
            pod("strimzi-drain-cleaner-abc", Map.of("app", "strimzi-drain-cleaner"))));

        for (String podName : List.of("my-cluster-broker-0", "strimzi-drain-cleaner-abc", "missing-pod")) {
            McpException ex = assertThrows(McpException.class,
                () -> operatorService.getOperatorPod("kafka-system", podName, "env"), podName);

            McpErrorData data = (McpErrorData) ex.getData();
            assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, data.category(), podName);
            assertEquals(podName, data.resourceName(), podName);
        }
    }

    @Test
    @DisplayName("A namespace or pod name that is not a valid Kubernetes name is an invalid-params error")
    void testGetOperatorPodInvalidNamesInvalidParams() {
        McpException badNs = assertThrows(McpException.class,
            () -> operatorService.getOperatorPod("Bad_NS", "strimzi-cluster-operator-abc", null));
        McpException badPod = assertThrows(McpException.class,
            () -> operatorService.getOperatorPod("kafka-system", "Bad_Pod", null));

        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) badNs.getData()).category());
        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) badPod.getData()).category());
    }

    @Test
    @DisplayName("Missing namespace or pod name is an invalid-params error")
    void testGetOperatorPodRejectsMissingArguments() {
        McpException noNs = assertThrows(McpException.class,
            () -> operatorService.getOperatorPod(" ", "strimzi-cluster-operator-abc", null));
        McpException noPod = assertThrows(McpException.class,
            () -> operatorService.getOperatorPod("kafka-system", "", null));

        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) noNs.getData()).category());
        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) noPod.getData()).category());
    }

    private static Pod pod(final String name, final Map<String, String> labels) {
        return new PodBuilder()
            .withNewMetadata().withName(name).withNamespace("kafka-system").withLabels(labels).endMetadata()
            .withNewSpec()
                .addNewContainer().withName("main").withImage("quay.io/strimzi/operator:0.48.0")
                    .withEnv(new EnvVarBuilder().withName("STRIMZI_REGISTRY_PASSWORD").withValue("hunter" + 2).build())
                .endContainer()
            .endSpec()
            .build();
    }

    @Test
    void testGetOperatorConfigEncodesValueFromAsReferenceString() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(operatorDeployment()));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        // STRIMZI_OPERATION_TIMEOUT_MS is sourced from a Secret via valueFrom — should appear as a reference descriptor
        assertEquals("secretKeyRef:operator-config/timeout", result.config().get("STRIMZI_OPERATION_TIMEOUT_MS"),
            "valueFrom entry should be encoded as a reference string, not the resolved secret value");
        // The structured field on the response also picks up the reference string
        assertEquals("secretKeyRef:operator-config/timeout", result.operationTimeoutMs());
    }

    @Test
    void testGetOperatorConfigParsesNamespacesAndKafkaVersions() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(operatorDeployment()));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        assertEquals(List.of("kafka", "kafka-dev"), result.watchedNamespaces());
        assertFalse(result.watchesAllNamespaces());
        assertEquals(List.of("4.2.0", "4.3.0"), result.supportedKafkaVersions());
        assertEquals("+UseKRaft", result.featureGates());
        assertEquals("true", result.leaderElectionEnabled());
    }

    @Test
    void testGetOperatorConfigDetectsWatchAllNamespaces() {
        Deployment deployment = operatorDeployment();
        deployment.getSpec().getTemplate().getSpec().getContainers().getFirst()
            .setEnv(List.of(new EnvVarBuilder().withName("STRIMZI_NAMESPACE").withValue("*").build()));
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, List.of(deployment));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        assertTrue(result.watchesAllNamespaces());
        assertTrue(result.watchedNamespaces().isEmpty());
        assertTrue(result.supportedKafkaVersions().isEmpty());
    }

    @Test
    void testGetOperatorConfigHandlesNullContainers() {
        Deployment deployment = operatorDeployment();
        deployment.getSpec().getTemplate().getSpec().setContainers(null);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, List.of(deployment));

        StrimziOperatorConfigResponse result = operatorService.getOperatorConfig(
            "kafka-system", "strimzi-cluster-operator");

        assertNotNull(result);
        assertTrue(result.config().isEmpty());
    }

    @Test
    void testGetOperatorConfigThrowsWhenOperatorNotFound() {
        assertThrows(McpException.class,
            () -> operatorService.getOperatorConfig("kafka-system", "missing-operator"));
    }

    private static Deployment operatorDeployment() {
        return new DeploymentBuilder()
            .withNewMetadata()
                .withName("strimzi-cluster-operator")
                .withNamespace("kafka-system")
            .endMetadata()
            .withNewSpec()
                .withReplicas(1)
                .withNewTemplate()
                    .withNewMetadata()
                        .withLabels(Map.of("name", "strimzi-cluster-operator", "strimzi.io/kind", "cluster-operator"))
                    .endMetadata()
                    .withNewSpec()
                        .addNewContainer()
                            .withName("strimzi-cluster-operator")
                            .withImage("quay.io/strimzi/operator:0.48.0")
                            .withEnv(
                                new EnvVarBuilder().withName("STRIMZI_FEATURE_GATES")
                                    .withValue("+UseKRaft").build(),
                                new EnvVarBuilder().withName("STRIMZI_NAMESPACE")
                                    .withValue("kafka,kafka-dev").build(),
                                new EnvVarBuilder().withName("STRIMZI_KAFKA_IMAGES")
                                    .withValue("4.2.0=quay.io/strimzi/kafka:0.48.0-kafka-4.2.0\n"
                                        + "4.3.0=quay.io/strimzi/kafka:0.48.0-kafka-4.3.0").build(),
                                new EnvVarBuilder().withName("STRIMZI_FULL_RECONCILIATION_INTERVAL_MS")
                                    .withValue("120000").build(),
                                new EnvVarBuilder().withName("STRIMZI_LEADER_ELECTION_ENABLED")
                                    .withValue("true").build(),
                                // Sourced from a Secret via valueFrom - encoded as reference string
                                new EnvVarBuilder().withName("STRIMZI_OPERATION_TIMEOUT_MS")
                                    .withNewValueFrom()
                                        .withNewSecretKeyRef("timeout", "operator-config", false)
                                    .endValueFrom().build(),
                                // Credential-shaped vars with literal values - redacted by name
                                new EnvVarBuilder().withName("STRIMZI_REGISTRY_PASSWORD")
                                    .withValue("hunter2").build(),
                                new EnvVarBuilder().withName("STRIMZI_WEBHOOK_TOKEN")
                                    .withValue("hunter2").build(),
                                new EnvVarBuilder().withName("STRIMZI_TLS_KEY")
                                    .withValue("hunter2").build(),
                                new EnvVarBuilder().withName("STRIMZI_CLIENT_SECRET")
                                    .withValue("hunter2").build(),
                                // Reference-style names hold a Secret name, not a secret - kept
                                new EnvVarBuilder().withName("STRIMZI_IMAGE_PULL_SECRETS")
                                    .withValue("regcred").build(),
                                new EnvVarBuilder().withName("STRIMZI_CLUSTER_CA_CERT_SECRET_NAME")
                                    .withValue("my-ca").build())
                        .endContainer()
                    .endSpec()
                .endTemplate()
            .endSpec()
            .build();
    }

    @SuppressWarnings("unchecked")
    private void setupEmptyPodResponses(final String namespace) {
        PodList emptyPodList = new PodList();
        emptyPodList.setItems(List.of());

        MixedOperation<Pod, PodList, PodResource> podOp = kubernetesClient.pods();
        NonNamespaceOperation<Pod, PodList, PodResource> namespacedPodOp =
            Mockito.mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Pod, PodList, PodResource> labeledPodOp =
            Mockito.mock(FilterWatchListDeletable.class);

        when(podOp.inNamespace(namespace)).thenReturn(namespacedPodOp);
        when(namespacedPodOp.withLabel(anyString(), anyString())).thenReturn(labeledPodOp);
        when(labeledPodOp.list()).thenReturn(emptyPodList);

        DeploymentList emptyDeploymentList = new DeploymentList();
        emptyDeploymentList.setItems(List.of());

        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deploymentOp =
            kubernetesClient.apps().deployments();
        NonNamespaceOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> namespacedDeploymentOp =
            Mockito.mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Deployment, DeploymentList, RollableScalableResource<Deployment>> labeledDeploymentOp =
            Mockito.mock(FilterWatchListDeletable.class);

        when(deploymentOp.inNamespace(namespace)).thenReturn(namespacedDeploymentOp);
        when(namespacedDeploymentOp.withLabel(anyString(), anyString())).thenReturn(labeledDeploymentOp);
        when(labeledDeploymentOp.list()).thenReturn(emptyDeploymentList);
    }
}
