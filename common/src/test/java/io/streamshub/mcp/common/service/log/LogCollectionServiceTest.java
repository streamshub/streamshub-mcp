/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.log;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.PrettyLoggable;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.PodLogsResult;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link LogCollectionService} log orchestration,
 * callbacks, and cancellation.
 */
@QuarkusTest
class LogCollectionServiceTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    LogCollectionService logCollectionService;

    LogCollectionServiceTest() {
    }

    @Test
    void testCollectLogsCancellationStopsProcessing() {
        Pod pod = createSimplePod("pod-1");

        Runnable cancelCheck = () -> {
            throw new RuntimeException("Cancelled");
        };

        LogCollectionParams options = LogCollectionParams.builder(100)
            .cancelCheck(cancelCheck)
            .build();

        assertThrows(RuntimeException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(pod), options));
    }

    @Test
    void testCollectLogsProgressCallbackCalledPerPod() {
        Pod pod1 = createSimplePod("pod-1");
        Pod pod2 = createSimplePod("pod-2");
        Pod pod3 = createSimplePod("pod-3");

        List<int[]> progressCalls = new ArrayList<>();

        LogCollectionParams options = LogCollectionParams.builder(100)
            .progressCallback((podName, completed, total) -> progressCalls.add(new int[]{completed, total}))
            .build();

        assertThrows(LogQueryException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(pod1, pod2, pod3), options));

        assertEquals(3, progressCalls.size());
        assertEquals(1, progressCalls.get(0)[0]);
        assertEquals(3, progressCalls.get(0)[1]);
        assertEquals(3, progressCalls.get(2)[0]);
        assertEquals(3, progressCalls.get(2)[1]);
    }

    @Test
    void testCollectLogsProgressCallbackReceivesPodName() {
        Pod pod1 = createSimplePod("broker-0");
        Pod pod2 = createSimplePod("broker-1");

        List<String> receivedPodNames = new ArrayList<>();

        LogCollectionParams options = LogCollectionParams.builder(100)
            .progressCallback((podName, completed, total) -> receivedPodNames.add(podName))
            .build();

        assertThrows(LogQueryException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(pod1, pod2), options));

        assertEquals(2, receivedPodNames.size());
        assertTrue(receivedPodNames.contains("broker-0"));
        assertTrue(receivedPodNames.contains("broker-1"));
    }

    @Test
    void testCollectLogsRejectsZeroTailLines() {
        LogCollectionParams options = LogCollectionParams.of(null, null, 0, null);
        assertThrows(IllegalArgumentException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")), options));
    }

    @Test
    void testCollectLogsRejectsNegativeTailLines() {
        LogCollectionParams options = LogCollectionParams.of(null, null, -5, null);
        assertThrows(IllegalArgumentException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")), options));
    }

    @Test
    void testCollectLogsEmptyPodList() {
        LogCollectionParams options = LogCollectionParams.of(null, null, 100, null);
        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(), options);

        assertNotNull(result);
        assertTrue(result.podNames().isEmpty());
        assertEquals(0, result.totalLines());
        assertEquals(0, result.failedPods());
        assertTrue(result.warnings().isEmpty());
    }

    @Test
    void testCollectLogsAllPodsFailThrowsLogQueryException() {
        Pod pod1 = createSimplePod("pod-1");
        Pod pod2 = createSimplePod("pod-2");

        LogCollectionParams options = LogCollectionParams.builder(100).build();

        LogQueryException ex = assertThrows(LogQueryException.class, () ->
            logCollectionService.collectLogs("kafka", List.of(pod1, pod2), options));

        assertTrue(ex.getMessage().startsWith("Failed to retrieve logs from all 2 pods (pod-1, pod-2): "),
            ex.getMessage());
    }

    @Test
    @DisplayName("testCollectLogsSameFailureOnEveryPodThrowsOneReasonNamingAllPods")
    void testCollectLogsSameFailureOnEveryPodThrowsOneReasonNamingAllPods() {
        String reason = "Loki query failed: Bad Request, status code 400: max entries limit per query exceeded";
        when(kubernetesClient.pods()).thenThrow(new IllegalStateException(reason));
        List<Pod> pods = List.of(createSimplePod("pod-1"), createSimplePod("pod-2"), createSimplePod("pod-3"));

        LogQueryException ex = assertThrows(LogQueryException.class, () ->
            logCollectionService.collectLogs("kafka", pods, LogCollectionParams.builder(100).build()));

        assertEquals("Failed to retrieve logs from all 3 pods (pod-1, pod-2, pod-3): " + reason, ex.getMessage());
    }

    @Test
    @DisplayName("testCollectLogsSameFailureOnSomePodsReportsOneWarningForThesePods")
    void testCollectLogsSameFailureOnSomePodsReportsOneWarningForThesePods() {
        String reason = "OpenSearch query failed: Service Unavailable, status code 503";
        PodResource healthy = stubPodResource("pod-1");
        when(healthy.get()).thenReturn(null);
        PrettyLoggable prettyLoggable = Mockito.mock(PrettyLoggable.class);
        Mockito.doReturn(prettyLoggable).when(healthy).tailingLines(101);
        when(prettyLoggable.getLog()).thenReturn("INFO started\n");
        MixedOperation<Pod, PodList, PodResource> podOp = kubernetesClient.pods();
        when(podOp.withName("pod-2")).thenThrow(new IllegalStateException(reason));
        when(podOp.withName("pod-3")).thenThrow(new IllegalStateException(reason));

        PodLogsResult result = logCollectionService.collectLogs("kafka",
            List.of(createSimplePod("pod-1"), createSimplePod("pod-2"), createSimplePod("pod-3")),
            LogCollectionParams.builder(100).build());

        assertEquals(2, result.failedPods());
        assertEquals(List.of("Failed to retrieve logs from 2 pods (pod-2, pod-3): " + reason), result.warnings());
        assertEquals("=== Pod: pod-1 ===\nINFO started\n"
            + "=== Pod: pod-2 === (logs unavailable: " + reason + ")\n"
            + "=== Pod: pod-3 === (logs unavailable: same error as pod pod-2)\n", result.logs());
    }

    @Test
    void testHasErrorsTrueWhenFailedPodsOnly() {
        PodLogsResult result = new PodLogsResult(
            List.of("pod-1"), "logs", 0, 5, 5, false, 1,
            List.of("Failed to retrieve logs from pod pod-1: connection refused"));

        assertTrue(result.hasErrors());
        assertEquals(0, result.errorCount());
        assertEquals(1, result.failedPods());
    }

    @Test
    void testHasErrorsFalseWhenNoFailuresAndNoErrors() {
        PodLogsResult result = new PodLogsResult(
            List.of("pod-1"), "logs", 0, 5, 5, false, 0, List.of());

        assertFalse(result.hasErrors());
    }

    @Test
    void testHasErrorsTrueWhenBothContentErrorsAndFailedPods() {
        PodLogsResult result = new PodLogsResult(
            List.of("pod-1", "pod-2"), "logs with ERROR", 2, 10, 10, false, 1,
            List.of("Failed to retrieve logs from pod pod-2: timeout"));

        assertTrue(result.hasErrors());
        assertEquals(2, result.errorCount());
        assertEquals(1, result.failedPods());
    }

    // ---- 4a: tailLines tests ----

    @Test
    void testTailLinesReturnsLastNLines() {
        String log = "line1\nline2\nline3\nline4\nline5\n";
        String result = LogCollectionService.tailLines(log, 2);
        assertEquals("line4\nline5\n", result);
    }

    @Test
    void testTailLinesReturnsFullLogWhenFewerLines() {
        String log = "line1\nline2\n";
        String result = LogCollectionService.tailLines(log, 10);
        assertEquals(log, result);
    }

    @Test
    void testTailLinesHandlesSingleLine() {
        String log = "only-line";
        String result = LogCollectionService.tailLines(log, 5);
        assertEquals("only-line", result);
    }

    // ---- 4c: deduplication tests ----

    @Test
    void testDeduplicateConsecutiveDuplicates() {
        String result = logCollectionService.deduplicateLines(List.of("A", "A", "B"));
        assertEquals("A [repeated 2 times]\nB\n", result);
    }

    @Test
    void testDeduplicatePreservesNonConsecutive() {
        String result = logCollectionService.deduplicateLines(List.of("A", "B", "A"));
        assertEquals("A\nB\nA\n", result);
    }

    @Test
    void testDeduplicateSingleLines() {
        String result = logCollectionService.deduplicateLines(List.of("A", "B", "C"));
        assertEquals("A\nB\nC\n", result);
    }

    @Test
    void testDeduplicateAllIdentical() {
        String result = logCollectionService.deduplicateLines(List.of("A", "A", "A"));
        assertEquals("A [repeated 3 times]\n", result);
    }

    @Test
    void testDeduplicateEmptyList() {
        String result = logCollectionService.deduplicateLines(List.of());
        assertEquals("", result);
    }

    // ---- error counting ----

    @Test
    void testErrorCountIgnoresConfigDumpAndStackFrames() {
        PodResource podResource = stubPodResource("pod-1");
        when(podResource.get()).thenReturn(null);
        PrettyLoggable prettyLoggable = Mockito.mock(PrettyLoggable.class);
        Mockito.doReturn(prettyLoggable).when(podResource).tailingLines(101);
        when(prettyLoggable.getLog()).thenReturn(LogLineFixtures.CONNECT_CONFIG_DUMP
            + LogLineFixtures.ERROR_LINE + "\n" + LogLineFixtures.EXCEPTION_LINE + "\n"
            + LogLineFixtures.STACK_FRAME + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).build());

        assertEquals(2, result.errorCount());
        assertEquals(9, result.totalLines());
        assertTrue(result.hasErrors());
    }

    @Test
    @DisplayName("testCollectLogsHealthyBrokerLogHasNoErrors")
    void testCollectLogsHealthyBrokerLogHasNoErrors() {
        stubSinglePodLog(LogLineFixtures.JVM_START_LINE + "\n" + LogLineFixtures.INFO_EXCEPTION_LINE + "\n"
            + LogLineFixtures.WARN_LINE + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).build());

        assertEquals(0, result.errorCount());
        assertEquals(3, result.totalLines());
        assertFalse(result.hasErrors());
    }

    @Test
    @DisplayName("testCollectLogsIgnoresInvalidFilter")
    void testCollectLogsIgnoresInvalidFilter() {
        stubSinglePodLog(LogLineFixtures.WARN_LINE + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).filter("(?<=a)b").build());

        assertEquals(1, result.filteredLines());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().getFirst().startsWith("Filter ignored:"), result.warnings().toString());
        assertTrue(result.warnings().getFirst().contains("RE2"), result.warnings().toString());
    }

    @Test
    @DisplayName("testCollectLogsIgnoresOverLengthFilter")
    void testCollectLogsIgnoresOverLengthFilter() {
        stubSinglePodLog(LogLineFixtures.WARN_LINE + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).filter("a".repeat(250)).build());

        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().getFirst().contains("250 characters"), result.warnings().toString());
    }

    @Test
    @DisplayName("testCollectLogsValidFilterHasNoWarning")
    void testCollectLogsValidFilterHasNoWarning() {
        stubSinglePodLog(LogLineFixtures.WARN_LINE + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).filter("WARN|timeout").build());

        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
    }

    @Test
    @DisplayName("testCollectLogsIgnoresFilterThatExceedsMatchingBudget")
    void testCollectLogsIgnoresFilterThatExceedsMatchingBudget() {
        // 200 lines x 400 characters, as in the acceptance criteria; the first filter is rejected by size
        // before matching, the second compiles but must not run unbounded
        String line = "ab".repeat(200);
        String log = (line + "\n").repeat(200);
        for (String filter : List.of("(?:.{0,400}){0,400}x",
            "(?:(?:(?:(?:.{0,9}){0,9}){0,9}){0,9}){0,9}x")) {
            stubSinglePodLog(log, 200);

            PodLogsResult result = assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
                    LogCollectionParams.builder(200).filter(filter).build()));

            assertEquals(200, result.filteredLines(), filter);
            assertEquals(1, result.warnings().size(), result.warnings().toString());
            assertTrue(result.warnings().getFirst().startsWith("Filter ignored:"), result.warnings().toString());
        }
    }

    @Test
    @DisplayName("testCollectLogsIgnoresFilterThatTimesOut")
    void testCollectLogsIgnoresFilterThatTimesOut() {
        // compiles within the size limit, but matching 2000 lines of 400 characters takes tens of seconds
        stubSinglePodLog(("ab".repeat(200) + "\n").repeat(2000), 2000);

        PodLogsResult result = assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
            logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
                LogCollectionParams.builder(2000).filter("(?:.{0,200}){0,10}x").build()));

        assertEquals(2000, result.filteredLines());
        assertEquals(1, result.warnings().size(), result.warnings().toString());
        assertTrue(result.warnings().getFirst().startsWith("Filter ignored: matching the filter took longer"),
            result.warnings().toString());
    }

    // ---- container filter hint ----

    @Test
    void testContainerFilterWithNoLinesHasNoHintOnKubernetesProvider() {
        // The Kubernetes provider has no label mapping to get wrong: an unknown container is an
        // API error (a failed pod), so an empty result is a genuinely empty result.
        stubContainerLog("pod-1", "kafka", null);

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).container("kafka").filter("errors").build());

        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
        assertEquals(0, result.failedPods());
        assertEquals(0, result.errorCount());
    }

    @Test
    void testContainerFilterWithLinesHasNoHint() {
        stubContainerLog("pod-1", "kafka", LogLineFixtures.WARN_LINE + "\n");

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).container("kafka").build());

        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
    }

    @Test
    void testNoContainerAndNoLinesHasNoHint() {
        PodResource podResource = stubPodResource("pod-1");
        when(podResource.get()).thenReturn(null);
        PrettyLoggable prettyLoggable = Mockito.mock(PrettyLoggable.class);
        Mockito.doReturn(prettyLoggable).when(podResource).tailingLines(101);
        when(prettyLoggable.getLog()).thenReturn(null);

        PodLogsResult result = logCollectionService.collectLogs("kafka", List.of(createSimplePod("pod-1")),
            LogCollectionParams.builder(100).build());

        assertTrue(result.warnings().isEmpty(), result.warnings().toString());
    }

    private void stubSinglePodLog(final String log) {
        stubSinglePodLog(log, 100);
    }

    private void stubSinglePodLog(final String log, final int tailLines) {
        PodResource podResource = stubPodResource("pod-1");
        when(podResource.get()).thenReturn(null);
        PrettyLoggable prettyLoggable = Mockito.mock(PrettyLoggable.class);
        Mockito.doReturn(prettyLoggable).when(podResource).tailingLines(tailLines + 1);
        when(prettyLoggable.getLog()).thenReturn(log);
    }

    private void stubContainerLog(final String podName, final String container, final String log) {
        PodResource podResource = stubPodResource(podName);
        ContainerResource containerResource = Mockito.mock(ContainerResource.class);
        PrettyLoggable prettyLoggable = Mockito.mock(PrettyLoggable.class);
        Mockito.doReturn(containerResource).when(podResource).inContainer(container);
        Mockito.doReturn(prettyLoggable).when(containerResource).tailingLines(101);
        when(prettyLoggable.getLog()).thenReturn(log);
    }

    @SuppressWarnings("unchecked")
    private PodResource stubPodResource(final String podName) {
        MixedOperation<Pod, PodList, PodResource> podOp = Mockito.mock(MixedOperation.class);
        PodResource podResource = Mockito.mock(PodResource.class);
        when(kubernetesClient.pods()).thenReturn(podOp);
        when(podOp.inNamespace("kafka")).thenReturn(podOp);
        when(podOp.withName(podName)).thenReturn(podResource);
        return podResource;
    }

    private Pod createSimplePod(final String name) {
        Pod pod = new Pod();
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setNamespace("kafka");
        pod.setMetadata(metadata);
        return pod;
    }
}
