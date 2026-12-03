/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkamirrormaker2;

import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response.ClusterInfo;
import io.streamshub.mcp.strimzi.service.KubernetesMockHelper;
import io.streamshub.mcp.strimzi.service.ReconciliationFixtures;
import io.strimzi.api.kafka.model.mirrormaker2.KafkaMirrorMaker2;
import io.strimzi.api.kafka.model.mirrormaker2.KafkaMirrorMaker2Builder;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
/**
 * Service-level tests for {@link KafkaMirrorMaker2Service} with mocked Kubernetes.
 */
@QuarkusTest
class KafkaMirrorMaker2ServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    KafkaMirrorMaker2Service mirrorMakerService;

    KafkaMirrorMaker2ServiceTest() {
    }

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, KafkaMirrorMaker2.class);
        KubernetesMockHelper.setupEmptyResourceQuery(kubernetesClient, Pod.class);

        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        Mockito.lenient().when(kubernetesClient.pods()).thenReturn(podOp);
    }

    /**
     * Verify list returns empty for various namespace combinations.
     *
     * @param namespace the namespace filter
     */
    @ParameterizedTest
    @CsvSource(value = {"kafka", ","})
    void testListMirrorMakersReturnsEmpty(final String namespace) {
        List<KafkaMirrorMaker2Response> result = mirrorMakerService.listMirrorMakers(namespace);

        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    /**
     * Verify list summaries carry each cluster with its bootstrap servers (target first, then the mirror sources),
     * which the overview tools use to link a MirrorMaker2 to Kafka clusters.
     */
    @Test
    void testListMirrorMakersIncludesClusterBootstrapServers() {
        KafkaMirrorMaker2 mm2 = new KafkaMirrorMaker2Builder()
            .withNewMetadata().withName("mcp-mirror-maker").withNamespace("strimzi-mirror-maker").endMetadata()
            .withNewSpec()
                .withNewTarget().withAlias("target").withBootstrapServers("target-kafka-bootstrap:9092").endTarget()
                .addNewMirror()
                    .withNewSource()
                        .withAlias("source")
                        .withBootstrapServers("mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9093")
                        .withNewTls().endTls()
                    .endSource()
                .endMirror()
            .endSpec()
            .build();
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaMirrorMaker2.class, List.of(mm2));

        List<ClusterInfo> clusters = mirrorMakerService.listMirrorMakers("strimzi-mirror-maker").getFirst().clusters();

        assertEquals(List.of(
            new ClusterInfo("target", "target-kafka-bootstrap:9092", null, null),
            new ClusterInfo("source", "mcp-cluster-kafka-bootstrap.strimzi-kafka.svc:9093", null, true)),
            clusters);
    }

    /**
     * Verify get throws when MM2 name is null.
     */
    @Test
    void testGetMirrorMakerThrowsWhenNameNull() {
        McpException ex = assertThrows(McpException.class,
            () -> mirrorMakerService.getMirrorMaker("kafka", null));

        assertTrue(ex.getMessage().contains("required"));
    }

    /**
     * Verify get throws when MM2 is not found in namespace.
     */
    @Test
    void testGetMirrorMakerThrowsWhenNotFoundInNamespace() {
        McpException ex = assertThrows(McpException.class,
            () -> mirrorMakerService.getMirrorMaker("kafka", "nonexistent"));

        assertTrue(ex.getMessage().contains("not found"));
        assertTrue(ex.getMessage().contains("namespace"));
    }

    /**
     * Verify get throws when MM2 is not found in any namespace.
     */
    @Test
    void testGetMirrorMakerThrowsWhenNotFoundInAnyNamespace() {
        McpException ex = assertThrows(McpException.class,
            () -> mirrorMakerService.getMirrorMaker(null, "nonexistent"));

        assertTrue(ex.getMessage().contains("not found"));
        assertTrue(ex.getMessage().contains("any namespace"));
    }

    /**
     * Verify get throws for invalid K8s name format.
     */
    @Test
    void testGetMirrorMakerThrowsForInvalidName() {
        assertThrows(McpException.class,
            () -> mirrorMakerService.getMirrorMaker("kafka", "INVALID_NAME"));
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
    @DisplayName("getMirrorMaker_reconciliationState_derivesStatus")
    void testGetMirrorMakerDerivesStatusFromReconciliationState(final long generation, final Long observed,
            final boolean pausedAnnotation, final boolean pausedCondition, final String expected) {
        KafkaMirrorMaker2 resource = Serialization.unmarshal(ReconciliationFixtures.json("KafkaMirrorMaker2", "my-mm2",
            null, generation, observed, pausedAnnotation, pausedCondition), KafkaMirrorMaker2.class);
        KubernetesMockHelper.setupResourceQuery(kubernetesClient, KafkaMirrorMaker2.class, List.of(resource));

        assertEquals(expected, mirrorMakerService.getMirrorMaker("kafka", "my-mm2").readiness());
    }
}
