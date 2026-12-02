/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStateRunning;
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkiverse.mcp.server.McpException;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.PodSummaryResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link PodsService} pod summary extraction and input validation.
 */
@QuarkusTest
class PodsServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    PodsService podsService;

    PodsServiceTest() {
    }

    @Test
    void testExtractPodSummaryRunningPod() {
        Pod pod = createPod("my-pod", "Running", true, 0);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info);
        assertEquals("my-pod", info.name());
        assertEquals("Running", info.phase());
        assertTrue(info.ready());
        assertEquals(0, info.restarts());
    }

    @Test
    void testExtractPodSummaryNotReadyPod() {
        Pod pod = createPod("failing-pod", "Running", false, 5);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info);
        assertEquals("failing-pod", info.name());
        assertFalse(info.ready());
        assertEquals(5, info.restarts());
    }

    @Test
    void testExtractPodSummaryPendingPod() {
        Pod pod = createPod("pending-pod", "Pending", false, 0);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info);
        assertEquals("Pending", info.phase());
        assertFalse(info.ready());
    }

    @Test
    void testExtractPodSummaryNullStatus() {
        Pod pod = createPodWithoutStatus("no-status-pod");

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info);
        assertEquals("no-status-pod", info.name());
        assertFalse(info.ready());
    }

    @Test
    void testExtractPodSummaryNullSpec() {
        Pod pod = new Pod();
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName("no-spec-pod");
        metadata.setNamespace("kafka");
        metadata.setLabels(Map.of());
        pod.setMetadata(metadata);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info);
        assertEquals("no-spec-pod", info.name());
        assertFalse(info.ready());
    }

    @Test
    void testDescribePodNullNamespaceThrows() {
        assertThrows(IllegalArgumentException.class, () ->
            podsService.describePod(null, "my-pod"));
    }

    @Test
    void testDescribePodInvalidNamesThrowInvalidParams() {
        assertThrows(McpException.class, () -> podsService.describePod("Bad_NS", "my-pod"));
        assertThrows(McpException.class, () -> podsService.describePod("kafka", "Bad_Pod"));
    }

    @Test
    void testDescribePodBlankNameThrows() {
        assertThrows(IllegalArgumentException.class, () ->
            podsService.describePod("kafka", "  "));
    }

    @Test
    @DisplayName("parseSections normalizes case, spaces and empty parts; blank means summary only")
    void parseSections_variousInputs_normalizedSet() {
        assertEquals(Set.of(), PodsService.parseSections(null));
        assertEquals(Set.of(), PodsService.parseSections("  "));
        assertEquals(Set.of("env", "volumes"), PodsService.parseSections(" ENV, volumes ,,"));
        assertEquals(Set.of("full"), PodsService.parseSections("Full"));
    }

    @Test
    @DisplayName("env section redacts secret-named literal values and keeps reference-style names and valueFrom")
    void extractPodDescribeResult_envSection_redactsSecretNamedValues() {
        Pod pod = podWithEnv(
            new EnvVarBuilder().withName("DB_PASSWORD").withValue("hunter" + 2).build(),
            new EnvVarBuilder().withName("LOG_LEVEL").withValue("INFO").build(),
            new EnvVarBuilder().withName("CLUSTER_CA_SECRET_NAME").withValue("my-ca").build(),
            new EnvVarBuilder().withName("STRIMZI_IMAGE_PULL_SECRETS").withValue("regcred").build(),
            new EnvVarBuilder().withName("ADMIN_PASSWORD").withNewValueFrom()
                .withNewSecretKeyRef("password", "admin-secret", false).endValueFrom().build());

        PodSummaryResponse result = podsService.extractPodDescribeResult("kafka", pod, PodsService.parseSections("env"));

        Map<String, PodSummaryResponse.EnvVarInfo> env = result.pods().getFirst().containers().getFirst().envVars()
            .stream().collect(Collectors.toMap(PodSummaryResponse.EnvVarInfo::name, e -> e));
        assertEquals("[REDACTED]", env.get("DB_PASSWORD").value());
        assertEquals("INFO", env.get("LOG_LEVEL").value());
        assertEquals("my-ca", env.get("CLUSTER_CA_SECRET_NAME").value());
        assertEquals("regcred", env.get("STRIMZI_IMAGE_PULL_SECRETS").value());
        assertNull(env.get("ADMIN_PASSWORD").value());
        assertEquals("secretKeyRef:admin-secret/password", env.get("ADMIN_PASSWORD").valueFrom());
    }

    @Test
    @DisplayName("Only the requested sections are returned")
    void extractPodDescribeResult_sections_onlyRequestedSectionsIncluded() {
        Pod pod = podWithEnv(new EnvVarBuilder().withName("LOG_LEVEL").withValue("INFO").build());

        PodSummaryResponse.PodInfo summary = podsService.extractPodDescribeResult(
            "kafka", pod, PodsService.parseSections(null)).pods().getFirst();
        PodSummaryResponse.PodInfo envOnly = podsService.extractPodDescribeResult(
            "kafka", pod, PodsService.parseSections("env")).pods().getFirst();
        PodSummaryResponse.PodInfo volumesOnly = podsService.extractPodDescribeResult(
            "kafka", pod, PodsService.parseSections("volumes")).pods().getFirst();

        assertNull(summary.containers());
        assertEquals(1, envOnly.containers().getFirst().envVars().size());
        assertNull(volumesOnly.containers().getFirst().envVars());
    }

    private static Pod podWithEnv(final EnvVar... env) {
        return new PodBuilder()
            .withNewMetadata().withName("env-pod").withNamespace("kafka").withLabels(Map.of()).endMetadata()
            .withNewSpec()
                .addNewContainer().withName("main").withImage("quay.io/example/app:1").withEnv(env).endContainer()
            .endSpec()
            .build();
    }

    @Test
    void testExtractPodSummaryWithStrimziAnnotationsPopulatesAnnotationsMap() {
        Map<String, String> annotations = Map.of(
            "strimzi.io/revision", "3",
            "strimzi.io/cluster-ca-cert-generation", "5",
            "strimzi.io/clients-ca-cert-generation", "2",
            "strimzi.io/server-cert-hash", "abc123hash"
        );
        Pod pod = createPod("my-pod", "Running", true, 0, annotations);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info.annotations(), "annotations map should be present");
        assertEquals("3", info.annotations().get("strimzi.io/revision"));
        assertEquals("5", info.annotations().get("strimzi.io/cluster-ca-cert-generation"));
        assertEquals("2", info.annotations().get("strimzi.io/clients-ca-cert-generation"));
        assertEquals("abc123hash", info.annotations().get("strimzi.io/server-cert-hash"));
    }

    @Test
    void testExtractPodInfoFullDetailWithStrimziAnnotationsPopulatesAnnotationsMap() {
        Map<String, String> annotations = Map.of(
            "strimzi.io/revision", "3",
            "strimzi.io/cluster-ca-cert-generation", "5",
            "strimzi.io/clients-ca-cert-generation", "2",
            "strimzi.io/server-cert-hash", "abc123hash"
        );
        Pod pod = createPod("my-pod", "Running", true, 0, annotations);

        PodSummaryResponse.PodInfo info = podsService.extractPodInfo("kafka", pod);

        assertNotNull(info.annotations(), "annotations map should be present");
        assertEquals("3", info.annotations().get("strimzi.io/revision"));
        assertEquals("5", info.annotations().get("strimzi.io/cluster-ca-cert-generation"));
        assertEquals("2", info.annotations().get("strimzi.io/clients-ca-cert-generation"));
        assertEquals("abc123hash", info.annotations().get("strimzi.io/server-cert-hash"));
    }

    @Test
    void testExtractPodSummaryNoAnnotationsMapReturnsNullAnnotations() {
        Pod pod = createPod("my-pod", "Running", true, 0, null);

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNull(info.annotations());
    }

    @Test
    void testExtractPodSummaryAnnotationsWithNoStrimziKeysReturnsOriginalMap() {
        Pod pod = createPod("my-pod", "Running", true, 0, Map.of("some.other/key", "value"));

        PodSummaryResponse.PodInfo info = podsService.extractPodSummary("kafka", pod);

        assertNotNull(info.annotations(), "annotations map should be present");
        assertNull(info.annotations().get("strimzi.io/revision"));
        assertNull(info.annotations().get("strimzi.io/server-cert-hash"));
    }

    @Test
    void testCurrentContainerStateReasonNullState() {
        assertNull(PodsService.currentContainerStateReason(null));
    }

    @Test
    void testCurrentContainerStateReasonWaiting() {
        ContainerStateWaiting waiting = new ContainerStateWaiting();
        waiting.setReason("ImagePullBackOff");
        ContainerState state = new ContainerState();
        state.setWaiting(waiting);

        assertEquals("ImagePullBackOff", PodsService.currentContainerStateReason(state));
    }

    @Test
    void testCurrentContainerStateReasonWaitingNoReason() {
        ContainerState state = new ContainerState();
        state.setWaiting(new ContainerStateWaiting());

        assertNull(PodsService.currentContainerStateReason(state));
    }

    @Test
    void testCurrentContainerStateReasonTerminated() {
        ContainerStateTerminated terminated = new ContainerStateTerminated();
        terminated.setReason("Error");
        ContainerState state = new ContainerState();
        state.setTerminated(terminated);

        assertEquals("Error", PodsService.currentContainerStateReason(state));
    }

    @Test
    void testCurrentContainerStateReasonRunningReturnsNull() {
        ContainerState state = new ContainerState();
        state.setRunning(new ContainerStateRunning());

        assertNull(PodsService.currentContainerStateReason(state));
    }

    private Pod createPod(final String name, final String phase,
                          final boolean ready, final int restarts) {
        return createPod(name, phase, ready, restarts, null);
    }

    private Pod createPod(final String name, final String phase,
                          final boolean ready, final int restarts,
                          final Map<String, String> annotations) {
        Pod pod = new Pod();

        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setNamespace("kafka");
        metadata.setLabels(Map.of());
        metadata.setAnnotations(annotations);
        metadata.setCreationTimestamp(Instant.now().minus(60, ChronoUnit.MINUTES).toString());
        pod.setMetadata(metadata);

        PodStatus status = new PodStatus();
        status.setPhase(phase);
        status.setStartTime(Instant.now().minus(60, ChronoUnit.MINUTES).toString());

        PodCondition condition = new PodCondition();
        condition.setType("Ready");
        condition.setStatus(ready ? "True" : "False");
        status.setConditions(List.of(condition));

        ContainerStatus containerStatus = new ContainerStatus();
        containerStatus.setName("main");
        containerStatus.setRestartCount(restarts);
        containerStatus.setReady(ready);
        status.setContainerStatuses(List.of(containerStatus));

        pod.setStatus(status);

        Container container = new Container();
        container.setName("main");
        container.setResources(new ResourceRequirements());
        PodSpec spec = new PodSpec();
        spec.setContainers(List.of(container));
        pod.setSpec(spec);

        return pod;
    }

    private Pod createPodWithoutStatus(final String name) {
        Pod pod = new Pod();

        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setNamespace("kafka");
        metadata.setLabels(Map.of());
        metadata.setCreationTimestamp(Instant.now().toString());
        pod.setMetadata(metadata);

        Container container = new Container();
        container.setName("main");
        container.setResources(new ResourceRequirements());
        PodSpec spec = new PodSpec();
        spec.setContainers(List.of(container));
        pod.setSpec(spec);

        return pod;
    }
}
