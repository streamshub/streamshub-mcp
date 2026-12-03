/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.streamshub.mcp.strimzi.config.OperatorSelector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests {@link ResourceSubscriptionManager} against a mock API server whose watch requests all fail.
 * fabric8 reports a failed handshake to the watcher's {@code onClose()} from inside {@code watch()};
 * that must not start reconnect chains of its own.
 */
@EnableKubernetesMockClient
class ResourceSubscriptionManagerMockServerTest {

    private static final int WATCHES = 5;
    private static final int MAX_ATTEMPTS = 3;

    KubernetesClient client;
    KubernetesMockServer server;

    private ResourceSubscriptionManager manager;

    ResourceSubscriptionManagerMockServerTest() {
    }

    @BeforeEach
    void setUp() {
        manager = new ResourceSubscriptionManager();
        manager.kubernetesClient = client;
        manager.operatorSelector = Mockito.mock(OperatorSelector.class);
        Mockito.when(manager.operatorSelector.labels()).thenReturn(Map.of("app", "strimzi"));
        manager.reconnectInitialDelayMs = 10;
        manager.reconnectMaxDelayMs = 20;
        manager.reconnectMaxAttempts = MAX_ATTEMPTS;
    }

    @AfterEach
    void tearDown() {
        manager.close();
    }

    @Test
    @DisplayName("Watches whose handshake fails are tried once plus the reconnect attempts, then stay down")
    void testFailedWatchStartsDoNotMultiplyReconnects() throws InterruptedException {
        manager.startAllWatches();

        await().atMost(Duration.ofSeconds(10)).until(() -> manager.isExhausted("Kafka") && manager.isExhausted("KafkaNodePool")
            && manager.isExhausted("KafkaTopic") && manager.isExhausted("KafkaUser") && manager.isExhausted("Operator"));
        Thread.sleep(500);
        int handshakes = server.getRequestCount();

        assertEquals(WATCHES * (1 + MAX_ATTEMPTS), handshakes);
        Thread.sleep(500);
        assertEquals(handshakes, server.getRequestCount(), "no further handshakes after the attempts ran out");
        assertEquals(0, manager.watchCount());
    }
}
