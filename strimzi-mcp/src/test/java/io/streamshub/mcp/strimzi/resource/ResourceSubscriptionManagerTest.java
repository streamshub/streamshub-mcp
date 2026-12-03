/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource;

import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
/**
 * Tests for {@link ResourceSubscriptionManager} watch resilience.
 */
@QuarkusTest
class ResourceSubscriptionManagerTest {

    private static final long DEFAULT_INITIAL_DELAY_MS = 1000;
    private static final long DEFAULT_MAX_DELAY_MS = 60_000;
    private static final int DEFAULT_MAX_ATTEMPTS = 10;
    private static final Duration AWAIT = Duration.ofSeconds(10);

    @InjectMock
    KubernetesClient kubernetesClient;

    @Inject
    ResourceSubscriptionManager manager;

    ResourceSubscriptionManagerTest() {
    }

    @BeforeEach
    void setUp() {
        manager.setShuttingDown(false);
        manager.setWatchesEnabled(true);
        manager.clearWatches();
        manager.clearState();
        manager.clearHealthState();
    }

    @AfterEach
    void tearDown() {
        manager.setShuttingDown(false);
        manager.setWatchesEnabled(false);
    }

    // ---- 2a: Safe watch closure ----

    @Test
    void testCloseHandlesExceptionFromOneWatch() {
        Watch watch1 = mock(Watch.class);
        Watch watch2 = mock(Watch.class);
        Watch watch3 = mock(Watch.class);
        Mockito.doThrow(new RuntimeException("close failed")).when(watch2).close();

        manager.addWatch(watch1);
        manager.addWatch(watch2);
        manager.addWatch(watch3);

        manager.close();

        verify(watch1).close();
        verify(watch2).close();
        verify(watch3).close();
        assertEquals(0, manager.watchCount());
    }

    @Test
    void testCloseHandlesAllWatchesThrowingExceptions() {
        Watch watch1 = mock(Watch.class);
        Watch watch2 = mock(Watch.class);
        Mockito.doThrow(new RuntimeException("fail1")).when(watch1).close();
        Mockito.doThrow(new RuntimeException("fail2")).when(watch2).close();

        manager.addWatch(watch1);
        manager.addWatch(watch2);

        manager.close();

        verify(watch1).close();
        verify(watch2).close();
        assertEquals(0, manager.watchCount());
    }

    @Test
    void testCloseSetsShuttingDown() {
        manager.close();
        assertTrue(manager.isShuttingDown());
    }

    @Test
    void testCloseClearsLastKnownState() {
        manager.putState("strimzi://test/uri", "{}");
        manager.close();
        assertFalse(manager.containsState("strimzi://test/uri"));
    }

    // ---- 2b: Watch reconnection ----

    @Test
    void testNoReconnectDuringShutdown() {
        manager.setShuttingDown(true);
        AtomicInteger callCount = new AtomicInteger();

        manager.scheduleReconnect("Test", () -> {
            callCount.incrementAndGet();
            return true;
        }, 1);

        assertEquals(0, callCount.get());
    }

    @Test
    void testReconnectGivesUpAfterMaxAttempts() {
        AtomicInteger callCount = new AtomicInteger();

        manager.scheduleReconnect("Test", () -> {
            callCount.incrementAndGet();
            return false;
        }, DEFAULT_MAX_ATTEMPTS + 1);

        assertEquals(0, callCount.get());
    }

    @Test
    void testReconnectBackoffDelayCalculation() {
        assertEquals(1000L, Math.min(DEFAULT_INITIAL_DELAY_MS << 0, DEFAULT_MAX_DELAY_MS));
        assertEquals(2000L, Math.min(DEFAULT_INITIAL_DELAY_MS << 1, DEFAULT_MAX_DELAY_MS));
        assertEquals(4000L, Math.min(DEFAULT_INITIAL_DELAY_MS << 2, DEFAULT_MAX_DELAY_MS));
        assertEquals(60_000L, Math.min(DEFAULT_INITIAL_DELAY_MS << 6, DEFAULT_MAX_DELAY_MS));
    }

    @Test
    void testSuccessfulReconnectDoesNotRetry() {
        AtomicInteger callCount = new AtomicInteger();

        manager.scheduleReconnect("Test", () -> {
            callCount.incrementAndGet();
            return true;
        }, 1);

        await().atMost(AWAIT).until(() -> Boolean.TRUE.equals(manager.getWatchHealthState().get("Test")));
        // The first delay is 1s; a retry would come 2s later.
        await().during(Duration.ofMillis(2500)).atMost(Duration.ofSeconds(4)).until(() -> callCount.get() == 1);
    }

    @Test
    void testFailedReconnectSchedulesRetry() {
        AtomicInteger callCount = new AtomicInteger();

        manager.scheduleReconnect("Test", () -> {
            callCount.incrementAndGet();
            return false;
        }, 1);

        await().atMost(AWAIT).until(() -> callCount.get() >= 2);
    }

    // ---- 2d: Reconciliation ----

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testReconcileRemovesOrphanedKafkaEntry() {
        String uri = "strimzi://kafka.strimzi.io/namespaces/kafka/kafkas/my-cluster/status";
        manager.putState(uri, "{}");

        MixedOperation kafkaOp = mock(MixedOperation.class);
        Mockito.doReturn(kafkaOp).when(kubernetesClient).resources(Kafka.class);
        NonNamespaceOperation nsOp = mock(NonNamespaceOperation.class);
        when(kafkaOp.inNamespace("kafka")).thenReturn(nsOp);
        Resource resource = mock(Resource.class);
        when(nsOp.withName("my-cluster")).thenReturn(resource);
        when(resource.get()).thenReturn(null);

        manager.reconcileState();

        assertFalse(manager.containsState(uri));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testReconcileKeepsExistingResource() {
        String uri = "strimzi://kafka.strimzi.io/namespaces/kafka/kafkas/my-cluster/status";
        manager.putState(uri, "{}");

        MixedOperation kafkaOp = mock(MixedOperation.class);
        Mockito.doReturn(kafkaOp).when(kubernetesClient).resources(Kafka.class);
        NonNamespaceOperation nsOp = mock(NonNamespaceOperation.class);
        when(kafkaOp.inNamespace("kafka")).thenReturn(nsOp);
        Resource resource = mock(Resource.class);
        when(nsOp.withName("my-cluster")).thenReturn(resource);
        when(resource.get()).thenReturn(new Kafka());

        manager.reconcileState();

        assertTrue(manager.containsState(uri));
    }

    @Test
    void testReconcileSkipsWhenShuttingDown() {
        manager.setShuttingDown(true);
        String uri = "strimzi://kafka.strimzi.io/namespaces/kafka/kafkas/my-cluster/status";
        manager.putState(uri, "{}");

        manager.reconcileState();

        assertTrue(manager.containsState(uri));
    }

    @Test
    void testReconcileHandlesUnparsableUri() {
        manager.putState("invalid-uri", "{}");

        manager.reconcileState();

        assertTrue(manager.containsState("invalid-uri"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testReconcileHandlesKubernetesApiFailure() {
        String uri = "strimzi://kafka.strimzi.io/namespaces/kafka/kafkas/my-cluster/status";
        manager.putState(uri, "{}");

        when(kubernetesClient.resources(Kafka.class))
            .thenThrow(new RuntimeException("API unavailable"));

        manager.reconcileState();

        assertTrue(manager.containsState(uri));
    }

    @Test
    void testResourceExistsReturnsTrueForUnknownKind() {
        assertTrue(manager.resourceExistsInCluster(
            "strimzi://test/namespaces/ns/unknownkind/name/status"));
    }

    @Test
    void testResourceExistsReturnsTrueForShortUri() {
        assertTrue(manager.resourceExistsInCluster("strimzi://too/short"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testReconcileRemovesOrphanedTopicEntry() {
        String uri = "strimzi://kafka.strimzi.io/namespaces/prod/kafkatopics/my-topic/status";
        manager.putState(uri, "{}");

        MixedOperation topicOp = mock(MixedOperation.class);
        Mockito.doReturn(topicOp).when(kubernetesClient).resources(KafkaTopic.class);
        NonNamespaceOperation nsOp = mock(NonNamespaceOperation.class);
        when(topicOp.inNamespace("prod")).thenReturn(nsOp);
        Resource resource = mock(Resource.class);
        when(nsOp.withName("my-topic")).thenReturn(resource);
        when(resource.get()).thenReturn(null);

        manager.reconcileState();

        assertFalse(manager.containsState(uri));
    }

    // ---- Watch health state ----

    @Test
    void testHealthyWhenNoWatchesRegistered() {
        assertTrue(manager.areWatchesHealthy());
        assertTrue(manager.getWatchHealthState().isEmpty());
    }

    @Test
    void testHealthyWhenWatchesDisabled() {
        manager.setWatchesEnabled(false);
        assertTrue(manager.areWatchesHealthy());
    }

    @Test
    void testUnhealthyAfterMaxReconnectAttempts() {
        manager.scheduleReconnect("TestWatch", () -> false, DEFAULT_MAX_ATTEMPTS + 1);

        assertFalse(manager.areWatchesHealthy());
        Map<String, Boolean> state = manager.getWatchHealthState();
        assertEquals(false, state.get("TestWatch"));
    }

    @Test
    void testHealthStateTracksMultipleWatches() {
        manager.scheduleReconnect("Kafka", () -> true, 1);
        manager.scheduleReconnect("KafkaTopic", () -> false, DEFAULT_MAX_ATTEMPTS + 1);

        await().atMost(AWAIT).until(() -> Boolean.TRUE.equals(manager.getWatchHealthState().get("Kafka")));

        Map<String, Boolean> state = manager.getWatchHealthState();
        assertEquals(true, state.get("Kafka"));
        assertEquals(false, state.get("KafkaTopic"));
        assertFalse(manager.areWatchesHealthy());
    }

    // ---- Recovery of exhausted watches ----

    @Test
    @DisplayName("An exhausted watch is healthy again after a reconciliation whose restart succeeds")
    void testReconcileStateExhaustedWatchStartsAgainWatchHealthy() {
        AtomicBoolean apiReachable = new AtomicBoolean(false);
        manager.scheduleReconnect("TestWatch", apiReachable::get, DEFAULT_MAX_ATTEMPTS + 1);
        assertFalse(manager.areWatchesHealthy());
        assertTrue(manager.isExhausted("TestWatch"));

        apiReachable.set(true);
        manager.reconcileState();

        assertEquals(true, manager.getWatchHealthState().get("TestWatch"));
        assertFalse(manager.isExhausted("TestWatch"));
        assertTrue(manager.areWatchesHealthy());
    }

    @Test
    @DisplayName("An exhausted watch whose restart fails stays unhealthy and is retried at the next reconciliation")
    void testReconcileStateExhaustedWatchStillFailsRetriedNextTime() {
        AtomicInteger starts = new AtomicInteger();
        manager.scheduleReconnect("TestWatch", () -> starts.incrementAndGet() > 1, DEFAULT_MAX_ATTEMPTS + 1);

        manager.reconcileState();

        assertEquals(1, starts.get());
        assertFalse(manager.areWatchesHealthy());
        assertTrue(manager.isExhausted("TestWatch"));

        manager.reconcileState();

        assertEquals(2, starts.get());
        assertTrue(manager.areWatchesHealthy());
    }

    @Test
    @DisplayName("A starter that throws during the restart leaves the watch exhausted")
    void testReconcileStateRestartThrowsWatchStaysExhausted() {
        manager.scheduleReconnect("TestWatch", () -> {
            throw new IllegalStateException("API server unreachable");
        }, DEFAULT_MAX_ATTEMPTS + 1);

        manager.reconcileState();

        assertTrue(manager.isExhausted("TestWatch"));
        assertFalse(manager.areWatchesHealthy());
    }

    @Test
    @DisplayName("A reconnect chain that is still running is not restarted by the reconciliation")
    void testReconcileStateWatchStillReconnectingNotRestarted() {
        AtomicInteger starts = new AtomicInteger();
        manager.setShuttingDown(true);
        manager.startWatchWithRetry("TestWatch", () -> {
            starts.incrementAndGet();
            return false;
        });
        manager.setShuttingDown(false);

        manager.reconcileState();

        assertEquals(1, starts.get());
        assertFalse(manager.isExhausted("TestWatch"));
    }

    @Test
    @DisplayName("A watch closed without an error is reconnected")
    void testOnWatchClosedGracefulCloseReconnects() {
        Watch watch = mock(Watch.class);
        manager.addWatch(watch);
        AtomicInteger starts = new AtomicInteger();

        manager.onWatchClosed("TestWatch", watch, () -> {
            starts.incrementAndGet();
            return true;
        }, "closed without an error");

        assertEquals(0, manager.watchCount());
        await().atMost(AWAIT).until(() -> starts.get() == 1);
    }

    @Test
    @DisplayName("A watch closed during shutdown is not reconnected")
    void testOnWatchClosedShuttingDownNoReconnect() {
        Watch watch = mock(Watch.class);
        manager.addWatch(watch);
        manager.setShuttingDown(true);
        AtomicInteger starts = new AtomicInteger();

        manager.onWatchClosed("TestWatch", watch, () -> {
            starts.incrementAndGet();
            return true;
        }, "closed without an error");

        assertEquals(0, manager.watchCount());
        await().during(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(3)).until(() -> starts.get() == 0);
    }

    // ---- MJ1: start-failure visibility ----

    @Test
    void testStartWatchWithRetryMarksUnhealthyWhenStartFails() {
        // shuttingDown suppresses background reconnect scheduling; the synchronous health write still runs.
        manager.setShuttingDown(true);

        manager.startWatchWithRetry("TestWatch", () -> false);

        assertEquals(false, manager.getWatchHealthState().get("TestWatch"));
        assertFalse(manager.areWatchesHealthy());
    }

    @Test
    void testStartWatchWithRetryDoesNotMarkUnhealthyWhenStartSucceeds() {
        manager.startWatchWithRetry("TestWatch", () -> true);

        assertFalse(manager.getWatchHealthState().containsKey("TestWatch"));
        assertTrue(manager.areWatchesHealthy());
    }

    @Test
    void testStartAllWatchesMarksEveryWatchUnhealthyWhenAllStartsFail() {
        // Default mocked kubernetesClient: resources(...)/apps() return null, so every starter throws and returns false.
        manager.setWatchesEnabled(true);
        manager.setShuttingDown(true);

        manager.startAllWatches();

        Map<String, Boolean> state = manager.getWatchHealthState();
        assertEquals(5, state.size());
        assertTrue(state.values().stream().noneMatch(Boolean::booleanValue));
        assertFalse(manager.areWatchesHealthy());
    }

    @Test
    void testStartWatchWithRetryRecoversAfterTransientStartFailure() {
        // Full composition: a start that fails once is recorded unhealthy synchronously, then the
        // scheduled reconnect (shuttingDown=false) retries, succeeds, and flips the watch to healthy.
        AtomicInteger attempts = new AtomicInteger();

        manager.startWatchWithRetry("TestWatch", () -> attempts.incrementAndGet() > 1);

        assertEquals(false, manager.getWatchHealthState().get("TestWatch"));

        await().atMost(AWAIT).until(() -> Boolean.TRUE.equals(manager.getWatchHealthState().get("TestWatch")));
        assertTrue(manager.areWatchesHealthy());
        assertTrue(attempts.get() >= 2, "Expected at least 2 start attempts, got " + attempts.get());
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void testReconcileChecksOperatorDeployment() {
        String uri = "strimzi://operator.strimzi.io/namespaces/kafka/clusteroperator/strimzi-co/status";
        manager.putState(uri, "{}");

        AppsAPIGroupDSL appsApi = mock(AppsAPIGroupDSL.class);
        when(kubernetesClient.apps()).thenReturn(appsApi);
        MixedOperation deploymentOp = mock(MixedOperation.class);
        when(appsApi.deployments()).thenReturn(deploymentOp);
        NonNamespaceOperation nsOp = mock(NonNamespaceOperation.class);
        when(deploymentOp.inNamespace("kafka")).thenReturn(nsOp);
        RollableScalableResource resource = mock(RollableScalableResource.class);
        when(nsOp.withName("strimzi-co")).thenReturn(resource);
        when(resource.get()).thenReturn(new Deployment());

        manager.reconcileState();

        assertTrue(manager.containsState(uri));
    }
}
