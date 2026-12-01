/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventList;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.client.dsl.V1APIGroupDSL;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterDiagnosticReport;
import io.streamshub.mcp.strimzi.service.kafka.KafkaClusterDiagnosticService;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.kafka.KafkaBuilder;
import io.strimzi.api.kafka.model.kafka.KafkaStatusBuilder;
import io.strimzi.api.kafka.model.nodepool.KafkaNodePool;
import io.strimzi.api.kafka.model.nodepool.KafkaNodePoolList;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
/**
 * Tests for {@link KafkaClusterDiagnosticService}.
 */
@QuarkusTest
class KafkaClusterDiagnosticServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    KafkaClusterDiagnosticService diagnosticService;

    KafkaClusterDiagnosticServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // Mock pods (empty by default)
        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.pods()).thenReturn(podOp);

        // Mock deployments (for operator lookups)
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deploymentOp =
            Mockito.mock(MixedOperation.class);
        AppsAPIGroupDSL appsApi = Mockito.mock(AppsAPIGroupDSL.class);
        Mockito.lenient().when(kubernetesClient.apps()).thenReturn(appsApi);
        Mockito.lenient().when(appsApi.deployments()).thenReturn(deploymentOp);

        // Mock events (empty by default)
        setupEmptyEvents();

        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Kafka.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, KafkaNodePool.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Deployment.class);
    }

    @Test
    void testThrowsWhenClusterNameMissing() {
        assertThrows(McpException.class, () ->
            diagnosticService.diagnose("kafka", null, null, null,
                null, null, null, null));
    }

    @Test
    void testThrowsWhenClusterNotFound() {
        assertThrows(McpException.class, () ->
            diagnosticService.diagnose("kafka", "missing-cluster", null, null,
                null, null, null, null));
    }

    @Test
    void testFullWorkflowWithHealthyCluster() {
        setupKafkaCluster("my-cluster", "kafka", true);
        setupNodePools("kafka");

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", null, null,
            null, null, null, null);

        assertNotNull(report);
        assertEquals("my-cluster", report.cluster().name());
        assertEquals("kafka", report.cluster().namespace());
        assertNotNull(report.stepsCompleted());
        assertTrue(report.stepsCompleted().contains("cluster_status"));
        assertTrue(report.stepsCompleted().contains("node_pools"));
        assertTrue(report.stepsCompleted().contains("pod_health"));
        assertTrue(report.stepsCompleted().contains("drain_cleaner"));
        assertNotNull(report.drainCleaner());
        assertNotNull(report.timestamp());
        assertNotNull(report.message());
        // No sampling → analysis should be null
        assertNull(report.analysis());
    }

    @Test
    void testStepFailureDoesNotAbortWorkflow() {
        setupKafkaCluster("my-cluster", "kafka", false);
        // Node pools will return empty (no mock), events/metrics will fail
        // But the workflow should still complete

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", "NotReady", 15,
            null, null, null, null);

        assertNotNull(report);
        assertNotNull(report.cluster());
        assertEquals("Error", report.cluster().readiness());
        assertStepFailed(report.stepsFailed(), report.stepsCompleted(), "users");
        // Some steps should have failed (metrics at least, since no provider is mocked)
        assertTrue(report.stepsCompleted().contains("cluster_status"));
    }

    @Test
    @DisplayName("diagnose_drainCleanerLookupForbidden_omitsSectionAndRecordsStepFailed")
    void diagnose_drainCleanerLookupForbidden_omitsSectionAndRecordsStepFailed() {
        setupKafkaCluster("my-cluster", "kafka", true);
        setupNodePools("kafka");
        // Namespace-scoped RBAC: the cluster-wide Deployment lookup is forbidden
        when(kubernetesClient.resources(Deployment.class))
            .thenThrow(new KubernetesClientException("Forbidden: deployments.apps is forbidden (403)"));

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", null, null,
            null, null, null, null);

        assertNull(report.drainCleaner(), "A failed lookup must not be reported as 'not deployed'");
        assertNotNull(report.stepsFailed());
        assertTrue(report.stepsFailed().stream()
                .anyMatch(f -> f.startsWith("drain_cleaner: ") && f.contains("Drain Cleaner")),
            "Failed steps: " + report.stepsFailed());
        assertFalse(report.stepsCompleted().contains("drain_cleaner"));
    }

    @Test
    @DisplayName("diagnose_drainCleanerAbsent_reportsNotDeployedWithoutFailedStep")
    void diagnose_drainCleanerAbsent_reportsNotDeployedWithoutFailedStep() {
        setupKafkaCluster("my-cluster", "kafka", true);
        setupNodePools("kafka");

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", null, null,
            null, null, null, null);

        assertNotNull(report.drainCleaner());
        assertFalse(report.drainCleaner().deployed());
        assertTrue(report.stepsCompleted().contains("drain_cleaner"));
        assertTrue(report.stepsFailed() == null
            || report.stepsFailed().stream().noneMatch(f -> f.startsWith("drain_cleaner")));
    }

    @Test
    @DisplayName("diagnose_nodePoolListFails_reportsNullNotEmptyAndRecordsStepFailed")
    void diagnose_nodePoolListFails_reportsNullNotEmptyAndRecordsStepFailed() {
        setupKafkaCluster("my-cluster", "kafka", true);
        when(kubernetesClient.resources(KafkaNodePool.class))
            .thenThrow(new KubernetesClientException("Forbidden: kafkanodepools is forbidden (403)"));

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", null, null,
            null, null, null, null);

        assertNull(report.nodePools(), "A failed lookup must not look like zero node pools");
        assertNotNull(report.stepsFailed());
        assertTrue(report.stepsFailed().stream().anyMatch(f -> f.startsWith("node_pools: ")),
            "Failed steps: " + report.stepsFailed());
        assertFalse(report.stepsCompleted().contains("node_pools"));
    }

    @Test
    void testReportIncludesSymptomContext() {
        setupKafkaCluster("my-cluster", "kafka", true);

        KafkaClusterDiagnosticReport report = diagnosticService.diagnose(
            "kafka", "my-cluster", "pods restarting", null,
            null, null, null, null);

        assertNotNull(report);
        assertNotNull(report.message());
        assertTrue(report.message().contains("my-cluster"));
    }

    // ---- Test helpers ----

    @SuppressWarnings("unchecked")
    private void setupKafkaCluster(final String name, final String namespace, final boolean ready) {
        KafkaStatusBuilder statusBuilder = new KafkaStatusBuilder();
        if (ready) {
            statusBuilder.addNewCondition()
                .withType("Ready")
                .withStatus("True")
                .endCondition();
        } else {
            statusBuilder.addNewCondition()
                .withType("Ready")
                .withStatus("False")
                .withReason("PodNotReady")
                .withMessage("1 out of 3 brokers not ready")
                .endCondition();
        }

        Kafka kafka = new KafkaBuilder()
            .withNewMetadata().withName(name).withNamespace(namespace).endMetadata()
            .withStatus(statusBuilder.build())
            .build();

        MixedOperation kafkaOp = Mockito.mock(MixedOperation.class);
        when(kubernetesClient.resources(Kafka.class)).thenReturn(kafkaOp);

        NonNamespaceOperation nsKafkaOp = Mockito.mock(NonNamespaceOperation.class);
        when(kafkaOp.inNamespace(namespace)).thenReturn(nsKafkaOp);

        Resource kafkaResource = Mockito.mock(Resource.class);
        when(nsKafkaOp.withName(name)).thenReturn(kafkaResource);
        when(kafkaResource.get()).thenReturn(kafka);
    }

    @SuppressWarnings("unchecked")
    private void setupNodePools(final String namespace) {
        MixedOperation nodePoolOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.resources(KafkaNodePool.class)).thenReturn(nodePoolOp);

        NonNamespaceOperation nsNodePoolOp = Mockito.mock(NonNamespaceOperation.class);
        Mockito.lenient().when(nodePoolOp.inNamespace(namespace)).thenReturn(nsNodePoolOp);

        FilterWatchListDeletable filteredNodePools = Mockito.mock(FilterWatchListDeletable.class);
        Mockito.lenient().when(nsNodePoolOp.withLabel(anyString(), anyString())).thenReturn(filteredNodePools);

        KafkaNodePoolList emptyList = new KafkaNodePoolList();
        emptyList.setItems(List.of());
        Mockito.lenient().when(filteredNodePools.list()).thenReturn(emptyList);
    }

    @SuppressWarnings("unchecked")
    private void setupEmptyEvents() {
        V1APIGroupDSL v1 = Mockito.mock(V1APIGroupDSL.class);
        Mockito.lenient().when(kubernetesClient.v1()).thenReturn(v1);

        MixedOperation<Event, EventList, Resource<Event>> eventOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(v1.events()).thenReturn(eventOp);

        NonNamespaceOperation<Event, EventList, Resource<Event>> nsEventOp =
            Mockito.mock(NonNamespaceOperation.class);
        Mockito.lenient().when(eventOp.inNamespace(anyString())).thenReturn(nsEventOp);

        FilterWatchListDeletable<Event, EventList, Resource<Event>> fieldEventOp =
            Mockito.mock(FilterWatchListDeletable.class);
        Mockito.lenient().when(nsEventOp.withField(anyString(), anyString())).thenReturn(fieldEventOp);
        Mockito.lenient().when(fieldEventOp.withField(anyString(), anyString())).thenReturn(fieldEventOp);

        EventList emptyEventList = new EventList();
        emptyEventList.setItems(List.of());
        Mockito.lenient().when(fieldEventOp.list()).thenReturn(emptyEventList);
    }

    private static void assertStepFailed(final java.util.List<String> failed, final java.util.List<String> completed,
                                         final String step) {
        assertNotNull(failed, "A failing step must be reported in steps_failed");
        assertTrue(failed.stream().anyMatch(f -> f.startsWith(step + ": ")),
            "Expected a failed '" + step + "' step with its reason, got: " + failed);
        assertFalse(completed.contains(step), "A failed step must not be reported as completed");
    }
}
