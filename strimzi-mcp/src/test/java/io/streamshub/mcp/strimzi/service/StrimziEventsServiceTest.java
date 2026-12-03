/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.EventList;
import io.fabric8.kubernetes.api.model.ObjectReferenceBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.V1APIGroupDSL;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.util.NamespaceElicitationHelper;
import io.streamshub.mcp.strimzi.dto.operator.StrimziEventsResponse;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import io.strimzi.api.kafka.model.bridge.KafkaBridge;
import io.strimzi.api.kafka.model.bridge.KafkaBridgeBuilder;
import io.strimzi.api.kafka.model.connect.KafkaConnect;
import io.strimzi.api.kafka.model.connect.KafkaConnectBuilder;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.kafka.KafkaBuilder;
import io.strimzi.api.kafka.model.mirrormaker2.KafkaMirrorMaker2;
import io.strimzi.api.kafka.model.mirrormaker2.KafkaMirrorMaker2Builder;
import io.strimzi.api.kafka.model.nodepool.KafkaNodePool;
import io.strimzi.api.kafka.model.rebalance.KafkaRebalance;
import io.strimzi.api.kafka.model.rebalance.KafkaRebalanceBuilder;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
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
 * Tests for {@link StrimziEventsService}.
 */
@QuarkusTest
class StrimziEventsServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    StrimziEventsService eventsService;

    StrimziEventsServiceTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // Mock pods (empty by default)
        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.pods()).thenReturn(podOp);

        // Mock events API (empty by default)
        setupEmptyEvents();

        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, PersistentVolumeClaim.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, KafkaNodePool.class);
    }

    @Test
    void testThrowsWhenResourceNameMissing() {
        assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", null, "Kafka", null));
    }

    @Test
    void testThrowsWhenResourceKindMissing() {
        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", "my-cluster", null, null));
        assertTrue(ex.getMessage().contains("Supported values"),
            "error message should list supported kinds");
    }

    @Test
    void testReturnsEventsForKafkaCR() {
        Kafka kafka = new KafkaBuilder()
            .withNewMetadata().withName("my-cluster").withNamespace("kafka").endMetadata()
            .build();
        setupKafkaCRLookup(kafka);

        Event event = new EventBuilder()
            .withNewMetadata().withName("event-1").withNamespace("kafka").endMetadata()
            .withType("Warning")
            .withReason("ReconciliationException")
            .withMessage("Failed to reconcile Kafka cluster")
            .withCount(3)
            .withFirstTimestamp(Instant.now().minusSeconds(600).toString())
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder()
                .withName("my-cluster").withKind("Kafka").build())
            .withNewSource().withComponent("strimzi-cluster-operator").endSource()
            .build();

        setupEventsResponse(List.of(event));

        StrimziEventsResponse result = eventsService.getEvents("kafka", "my-cluster", "Kafka", null);

        assertNotNull(result);
        assertEquals("my-cluster", result.resourceName());
        assertEquals("kafka", result.namespace());
        assertEquals(1, result.totalEvents());
        assertEquals(1, result.resources().size());
        assertEquals("Kafka", result.resources().getFirst().resourceKind());
        assertEquals("Warning", result.resources().getFirst().events().getFirst().type());
        assertEquals("ReconciliationException", result.resources().getFirst().events().getFirst().reason());
        assertEquals("strimzi-cluster-operator", result.resources().getFirst().events().getFirst().source());
    }

    @Test
    void testReturnsEmptyWhenNoEvents() {
        Kafka kafka = new KafkaBuilder()
            .withNewMetadata().withName("my-cluster").withNamespace("kafka").endMetadata()
            .build();
        setupKafkaCRLookup(kafka);
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents("kafka", "my-cluster", "Kafka", null);

        assertNotNull(result);
        assertEquals(0, result.totalEvents());
        assertTrue(result.resources().isEmpty());
        assertEquals("No events found for resource 'my-cluster' in the events the API server still keeps"
            + " (one hour by default)", result.message());
    }

    @Test
    @DisplayName("An empty result names the sinceMinutes window")
    void testGetEventsNoEventsInWindowMessageNamesWindow() {
        Kafka kafka = new KafkaBuilder()
            .withNewMetadata().withName("my-cluster").withNamespace("kafka").endMetadata()
            .build();
        setupKafkaCRLookup(kafka);
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents("kafka", "my-cluster", "Kafka", 15);

        assertEquals("No events found for resource 'my-cluster' in the last 15 minutes", result.message());
    }

    @SuppressWarnings("unchecked")
    private void setupKafkaCRLookup(final Kafka kafka) {
        // KafkaService uses KubernetesResourceService which uses client.resources(Kafka.class)
        // Mock the full chain
        MixedOperation kafkaOp = Mockito.mock(MixedOperation.class);
        when(kubernetesClient.resources(Kafka.class)).thenReturn(kafkaOp);

        NonNamespaceOperation nsKafkaOp = Mockito.mock(NonNamespaceOperation.class);
        when(kafkaOp.inNamespace(kafka.getMetadata().getNamespace())).thenReturn(nsKafkaOp);

        Resource kafkaResource = Mockito.mock(Resource.class);
        when(nsKafkaOp.withName(kafka.getMetadata().getName())).thenReturn(kafkaResource);
        when(kafkaResource.get()).thenReturn(kafka);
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

    @SuppressWarnings("unchecked")
    private FilterWatchListDeletable<Event, EventList, Resource<Event>> setupEventsResponse(
            final List<Event> events) {
        V1APIGroupDSL v1 = Mockito.mock(V1APIGroupDSL.class);
        when(kubernetesClient.v1()).thenReturn(v1);

        MixedOperation<Event, EventList, Resource<Event>> eventOp = Mockito.mock(MixedOperation.class);
        when(v1.events()).thenReturn(eventOp);

        NonNamespaceOperation<Event, EventList, Resource<Event>> nsEventOp =
            Mockito.mock(NonNamespaceOperation.class);
        when(eventOp.inNamespace(anyString())).thenReturn(nsEventOp);

        FilterWatchListDeletable<Event, EventList, Resource<Event>> fieldEventOp =
            Mockito.mock(FilterWatchListDeletable.class);
        when(nsEventOp.withField(anyString(), anyString())).thenReturn(fieldEventOp);
        when(fieldEventOp.withField(anyString(), anyString())).thenReturn(fieldEventOp);

        EventList eventList = new EventList();
        eventList.setItems(events);
        when(fieldEventOp.list()).thenReturn(eventList);
        return fieldEventOp;
    }

    // ---- Tests for getEvents() with resource kind ----

    @Test
    void testGetResourceEventsThrowsWhenNameMissing() {
        assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", null, "KafkaConnect", null));
    }

    @Test
    void testBridgeEventsWithoutNamespaceAutoDiscovers() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaBridge.class,
            List.of(new KafkaBridgeBuilder().withNewMetadata().withName("mcp-bridge")
                .withNamespace("strimzi-kafka").endMetadata().build()));
        setupEventsResponse(List.of(new EventBuilder()
            .withNewMetadata().withName("event-1").withNamespace("strimzi-kafka").endMetadata()
            .withType("Normal").withReason("Created").withMessage("Created KafkaBridge")
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder().withName("mcp-bridge").withKind("KafkaBridge").build())
            .build()));

        StrimziEventsResponse result = eventsService.getEvents(null, "mcp-bridge", "KafkaBridge", null);

        assertEquals("strimzi-kafka", result.namespace());
        assertEquals(1, result.totalEvents());
    }

    @Test
    void testRebalanceEventsWithoutNamespaceAutoDiscovers() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaRebalance.class,
            List.of(new KafkaRebalanceBuilder().withNewMetadata().withName("my-rebalance")
                .withNamespace("kafka").endMetadata().build()));
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(null, "my-rebalance", "KafkaRebalance", null);

        assertEquals("kafka", result.namespace());
    }

    @Test
    void testConnectEventsWithoutNamespaceAmbiguous() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaConnect.class, List.of(
            new KafkaConnectBuilder().withNewMetadata().withName("my-connect").withNamespace("kafka-b").endMetadata().build(),
            new KafkaConnectBuilder().withNewMetadata().withName("my-connect").withNamespace("kafka-a").endMetadata().build()));

        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents(null, "my-connect", "KafkaConnect", null));

        assertTrue(NamespaceElicitationHelper.isMultipleNamespacesError(ex), ex.getMessage());
        assertEquals(List.of("kafka-a", "kafka-b"), ((McpErrorData) ex.getData()).candidates());
    }

    @Test
    void testMirrorMakerEventsWithoutNamespaceNotFound() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaMirrorMaker2.class, List.of());

        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents(null, "missing-mm2", "KafkaMirrorMaker2", null));

        assertEquals("KafkaMirrorMaker2 'missing-mm2' not found in any namespace", ex.getMessage());
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) ex.getData()).category());
    }

    @Test
    void testLowercaseKindWithoutNamespaceResolves() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaMirrorMaker2.class,
            List.of(new KafkaMirrorMaker2Builder().withNewMetadata().withName("mcp-mirror-maker")
                .withNamespace("strimzi-kafka").endMetadata().build()));
        FilterWatchListDeletable<Event, EventList, Resource<Event>> fieldEventOp = setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(null, "mcp-mirror-maker", "kafkamirrormaker2", null);

        assertEquals("strimzi-kafka", result.namespace());
        Mockito.verify(fieldEventOp).withField("involvedObject.kind", "KafkaMirrorMaker2");
    }

    @Test
    void testOperatorEventsWithoutNamespaceAutoDiscovers() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(new DeploymentBuilder().withNewMetadata().withName("strimzi-cluster-operator")
                .withNamespace("strimzi-system").withLabels(Map.of("app", "strimzi")).endMetadata().build()));
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            null, "strimzi-cluster-operator", "StrimziOperator", null);

        assertEquals("strimzi-system", result.namespace());
    }

    @Test
    void testDrainCleanerEventsWithoutNamespaceAutoDiscovers() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class,
            List.of(new DeploymentBuilder().withNewMetadata().withName("strimzi-drain-cleaner")
                .withNamespace("drain-ns").withLabels(Map.of("app", "strimzi-drain-cleaner")).endMetadata().build()));
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            null, "strimzi-drain-cleaner", "DrainCleaner", null);

        assertEquals("drain-ns", result.namespace());
    }

    @Test
    void testOperatorEventsWithoutNamespaceNotDiscoveredThrowsInvalidParams() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, Deployment.class, List.of());

        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents(null, "strimzi-cluster-operator", "StrimziOperator", null));

        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) ex.getData()).category());
    }

    @Test
    void testExplicitNamespaceSkipsDiscovery() {
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaConnect.class, List.of());
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents("kafka", "my-connect", "KafkaConnect", null);

        assertEquals("kafka", result.namespace());
    }

    @Test
    void testGetResourceEventsThrowsWhenKindInvalid() {
        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", "my-cluster", "InvalidKind", null));
        assertTrue(ex.getMessage().contains("Supported values"),
            "error message should list supported kinds");
        assertTrue(ex.getMessage().contains("Unsupported resourceKind 'InvalidKind'"), ex.getMessage());
        assertFalse(ex.getMessage().contains("required"), ex.getMessage());
    }

    @Test
    void testThrowsWhenResourceKindBlank() {
        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", "my-cluster", "  ", null));
        assertTrue(ex.getMessage().startsWith("resourceKind is required"), ex.getMessage());
    }

    @Test
    void testSupportedKindsListedInStableOrder() {
        McpException ex = assertThrows(McpException.class, () ->
            eventsService.getEvents("kafka", "my-cluster", "Bogus", null));
        assertTrue(ex.getMessage().contains(
            "[Kafka, KafkaConnect, KafkaMirrorMaker2, KafkaBridge, StrimziOperator, DrainCleaner, KafkaRebalance]"),
            ex.getMessage());
    }

    @Test
    void testKindMatchIsCaseInsensitive() {
        Event event = new EventBuilder()
            .withNewMetadata().withName("event-1").withNamespace("kafka").endMetadata()
            .withType("Normal")
            .withReason("Created")
            .withMessage("Created KafkaBridge")
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder()
                .withName("my-bridge").withKind("KafkaBridge").build())
            .build();
        FilterWatchListDeletable<Event, EventList, Resource<Event>> fieldEventOp =
            setupEventsResponse(List.of(event));

        StrimziEventsResponse bridge = eventsService.getEvents("kafka", "my-bridge", " kafkabridge ", null);

        assertEquals("KafkaBridge", bridge.resources().getFirst().resourceKind());
        Mockito.verify(fieldEventOp).withField("involvedObject.kind", "KafkaBridge");

        setupDeploymentLookup("strimzi-cluster-operator", "strimzi-operator");
        StrimziEventsResponse operator = eventsService.getEvents(
            "strimzi-operator", "strimzi-cluster-operator", "strimzioperator", null);

        assertEquals("strimzi-cluster-operator", operator.resourceName());
    }

    @Test
    void testGetResourceEventsReturnsEventsForCR() {
        Event event = new EventBuilder()
            .withNewMetadata().withName("event-1").withNamespace("kafka").endMetadata()
            .withType("Warning")
            .withReason("ReconciliationException")
            .withMessage("Failed to reconcile KafkaConnect")
            .withCount(1)
            .withFirstTimestamp(Instant.now().minusSeconds(300).toString())
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder()
                .withName("my-connect").withKind("KafkaConnect").build())
            .withNewSource().withComponent("strimzi-cluster-operator").endSource()
            .build();

        setupEventsResponse(List.of(event));

        StrimziEventsResponse result = eventsService.getEvents(
            "kafka", "my-connect", "KafkaConnect", null);

        assertNotNull(result);
        assertEquals("my-connect", result.resourceName());
        assertEquals("kafka", result.namespace());
        assertEquals(1, result.totalEvents());
        assertEquals("KafkaConnect", result.resources().getFirst().resourceKind());
    }

    @Test
    void testGetResourceEventsReturnsEmptyWhenNoEvents() {
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            "kafka", "my-connect", "KafkaConnect", null);

        assertNotNull(result);
        assertEquals(0, result.totalEvents());
        assertTrue(result.resources().isEmpty());
    }

    @Test
    void testGetResourceEventsReturnsPodEvents() {
        Pod connectPod = new PodBuilder()
            .withNewMetadata()
                .withName("my-connect-connect-0")
                .withNamespace("kafka")
                .addToLabels("strimzi.io/cluster", "my-connect")
                .addToLabels("strimzi.io/kind", "KafkaConnect")
            .endMetadata()
            .build();

        setupPodsWithLabels(List.of(connectPod));

        Event crEvent = new EventBuilder()
            .withNewMetadata().withName("cr-event").withNamespace("kafka").endMetadata()
            .withType("Normal")
            .withReason("Reconciled")
            .withMessage("KafkaConnect reconciled")
            .withCount(1)
            .withFirstTimestamp(Instant.now().toString())
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder()
                .withName("my-connect").withKind("KafkaConnect").build())
            .build();

        Event podEvent = new EventBuilder()
            .withNewMetadata().withName("pod-event").withNamespace("kafka").endMetadata()
            .withType("Warning")
            .withReason("BackOff")
            .withMessage("Container restarting")
            .withCount(3)
            .withFirstTimestamp(Instant.now().minusSeconds(600).toString())
            .withLastTimestamp(Instant.now().toString())
            .withInvolvedObject(new ObjectReferenceBuilder()
                .withName("my-connect-connect-0").withKind("Pod").build())
            .build();

        setupEventsResponse(List.of(crEvent, podEvent));

        StrimziEventsResponse result = eventsService.getEvents(
            "kafka", "my-connect", "KafkaConnect", null);

        assertNotNull(result);
        assertEquals(2, result.resources().size());
    }

    @Test
    void testGetResourceEventsWorksForMirrorMaker2() {
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            "kafka", "my-mm2", "KafkaMirrorMaker2", null);

        assertNotNull(result);
        assertEquals("my-mm2", result.resourceName());
        assertEquals("kafka", result.namespace());
    }

    @Test
    void testGetResourceEventsWorksForBridge() {
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            "kafka", "my-bridge", "KafkaBridge", null);

        assertNotNull(result);
        assertEquals("my-bridge", result.resourceName());
        assertEquals("kafka", result.namespace());
    }

    @Test
    void testGetOperatorEvents() {
        setupDeploymentLookup("strimzi-cluster-operator", "strimzi-operator");
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            "strimzi-operator", "strimzi-cluster-operator", "StrimziOperator", null);

        assertNotNull(result);
        assertEquals("strimzi-cluster-operator", result.resourceName());
        assertEquals("strimzi-operator", result.namespace());
    }

    @Test
    void testGetDrainCleanerEvents() {
        setupDeploymentLookup("strimzi-drain-cleaner", "strimzi-drain-cleaner");
        setupEventsResponse(List.of());

        StrimziEventsResponse result = eventsService.getEvents(
            "strimzi-drain-cleaner", "strimzi-drain-cleaner", "DrainCleaner", null);

        assertNotNull(result);
        assertEquals("strimzi-drain-cleaner", result.resourceName());
        assertEquals("strimzi-drain-cleaner", result.namespace());
    }

    @SuppressWarnings("unchecked")
    private void setupDeploymentLookup(final String name, final String namespace) {
        Deployment deployment = new io.fabric8.kubernetes.api.model.apps.DeploymentBuilder()
            .withNewMetadata().withName(name).withNamespace(namespace).endMetadata()
            .build();

        MixedOperation depOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.resources(Deployment.class)).thenReturn(depOp);

        NonNamespaceOperation nsDepOp = Mockito.mock(NonNamespaceOperation.class);
        Mockito.lenient().when(depOp.inAnyNamespace()).thenReturn(nsDepOp);

        FilterWatchListDeletable labeledOp = Mockito.mock(FilterWatchListDeletable.class);
        Mockito.lenient().when(nsDepOp.withLabel(anyString(), anyString())).thenReturn(labeledOp);

        io.fabric8.kubernetes.api.model.apps.DeploymentList depList =
            new io.fabric8.kubernetes.api.model.apps.DeploymentList();
        depList.setItems(List.of(deployment));
        Mockito.lenient().when(labeledOp.list()).thenReturn(depList);
    }

    @SuppressWarnings("unchecked")
    private void setupPodsWithLabels(final List<Pod> pods) {
        MixedOperation podResourceOp = Mockito.mock(MixedOperation.class);
        when(kubernetesClient.resources(Pod.class)).thenReturn(podResourceOp);

        NonNamespaceOperation nsPodOp = Mockito.mock(NonNamespaceOperation.class);
        when(podResourceOp.inNamespace(anyString())).thenReturn(nsPodOp);

        FilterWatchListDeletable labeledOp = Mockito.mock(FilterWatchListDeletable.class);
        when(nsPodOp.withLabels(Mockito.anyMap())).thenReturn(labeledOp);

        PodList podList = new PodList();
        podList.setItems(pods);
        when(labeledOp.list()).thenReturn(podList);
    }
}
