/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.quarkiverse.mcp.server.CompleteContext;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.streamshub.mcp.strimzi.config.OperatorSelector;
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
import static org.mockito.ArgumentMatchers.any;

/**
 * Operator discovery with a custom {@code mcp.strimzi.operator.selector}: Deployments carrying only the
 * configured labels are found, and the default {@code app=strimzi} label is no longer used.
 */
@QuarkusTest
@TestProfile(StrimziOperatorCustomSelectorTest.CustomSelectorProfile.class)
class StrimziOperatorCustomSelectorTest {

    private static final Map<String, String> CUSTOM_LABELS = Map.of(
        "app.kubernetes.io/name", "my-strimzi", "team", "kafka");

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    StrimziOperatorService operatorService;

    @Inject
    CompletionService completionService;

    @Inject
    OperatorSelector operatorSelector;

    StrimziOperatorCustomSelectorTest() {
    }

    /**
     * Configures a two-label custom selector.
     */
    public static class CustomSelectorProfile implements QuarkusTestProfile {
        /**
         * Creates the profile.
         */
        public CustomSelectorProfile() {
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(OperatorSelector.PROPERTY, "app.kubernetes.io/name=my-strimzi,team=kafka");
        }
    }

    @BeforeEach
    void setUp() {
        List<Deployment> deployments = List.of(
            deployment("custom-operator", CUSTOM_LABELS),
            deployment("default-labelled", Map.of("app", "strimzi")),
            deployment("half-match", Map.of("app.kubernetes.io/name", "my-strimzi")),
            standaloneDeployment("standalone-topic-operator", CUSTOM_LABELS));
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, deployments);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);
        mockAppsDeployments(deployments);
    }

    @Test
    @DisplayName("Selector bean exposes the configured labels")
    void testCustomPropertyIsParsedIntoLabels() {
        assertEquals(CUSTOM_LABELS, operatorSelector.labels());
    }

    @Test
    @DisplayName("Only Cluster Operator Deployments carrying every custom label are listed")
    void testListOperatorsWithCustomSelectorListsOnlyMatchingDeployments() {
        List<StrimziOperatorResponse> inNamespace = operatorService.listOperators("strimzi");
        List<StrimziOperatorResponse> allNamespaces = operatorService.listOperators(null);

        assertEquals(List.of("custom-operator"), inNamespace.stream().map(StrimziOperatorResponse::name).toList());
        assertEquals(List.of("custom-operator"), allNamespaces.stream().map(StrimziOperatorResponse::name).toList());
    }

    @Test
    @DisplayName("Operator name completions use the custom selector and skip standalone operators")
    void testCompleteOperatorNameUsesCustomSelector() {
        CompleteContext context = Mockito.mock(CompleteContext.class);
        Mockito.when(context.arguments()).thenReturn(Map.of("name", ""));

        List<String> names = completionService.completeOperatorArgs("", context);

        assertEquals(List.of("custom-operator"), names);
    }

    @SuppressWarnings("unchecked")
    private void mockAppsDeployments(final List<Deployment> deployments) {
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deploymentOp =
            Mockito.mock(MixedOperation.class);
        AppsAPIGroupDSL appsApi = Mockito.mock(AppsAPIGroupDSL.class);
        Mockito.when(kubernetesClient.apps()).thenReturn(appsApi);
        Mockito.when(appsApi.deployments()).thenReturn(deploymentOp);
        Mockito.when(deploymentOp.inAnyNamespace()).thenReturn(deploymentOp);
        Mockito.when(deploymentOp.withLabels(any())).thenAnswer(invocation -> {
            Map<String, String> labels = invocation.getArgument(0);
            MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> filtered =
                Mockito.mock(MixedOperation.class);
            DeploymentList list = new DeploymentList();
            list.setItems(deployments.stream()
                .filter(d -> d.getMetadata().getLabels().entrySet().containsAll(labels.entrySet()))
                .toList());
            Mockito.when(filtered.list()).thenReturn(list);
            return filtered;
        });
    }

    private static Deployment standaloneDeployment(final String name, final Map<String, String> labels) {
        Deployment deployment = deployment(name, labels);
        deployment.getSpec().getTemplate().getMetadata().setLabels(Map.of("name", name));
        return deployment;
    }

    private static Deployment deployment(final String name, final Map<String, String> labels) {
        return new DeploymentBuilder()
            .withNewMetadata()
                .withName(name)
                .withNamespace("strimzi")
                .withLabels(labels)
            .endMetadata()
            .withNewSpec()
                .withReplicas(1)
                .withNewTemplate()
                    .withNewMetadata()
                        .withLabels(Map.of("strimzi.io/kind", "cluster-operator"))
                    .endMetadata()
                .endTemplate()
            .endSpec()
            .build();
    }
}
