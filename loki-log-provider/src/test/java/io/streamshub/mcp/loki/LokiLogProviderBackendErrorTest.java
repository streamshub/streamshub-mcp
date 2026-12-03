/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.loki;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.LogFetchRequest;
import io.streamshub.mcp.common.service.log.LogQueryException;
import io.streamshub.mcp.loki.config.LokiConfig;
import io.streamshub.mcp.loki.service.LokiClient;
import jakarta.enterprise.inject.Instance;
import org.eclipse.microprofile.rest.client.RestClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

/**
 * Tests that a Loki query rejected by Loki fails with Loki's own reason, read from the response
 * body through the real REST client, and without the pod name.
 */
@QuarkusTest
class LokiLogProviderBackendErrorTest {

    private static final String LIMIT_BODY = "max entries limit per query exceeded, limit > max_entries_limit"
        + " (5001 > 5000)\n";

    private HttpServer server;
    private volatile int statusCode;
    private volatile String body;
    private LokiLogProvider provider;

    LokiLogProviderBackendErrorTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
            exchange.sendResponseHeaders(statusCode, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        LokiClient client = RestClientBuilder.newBuilder()
            .baseUri(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
            .build(LokiClient.class);

        LokiConfig config = Mockito.mock(LokiConfig.class);
        LokiConfig.LabelConfig labels = Mockito.mock(LokiConfig.LabelConfig.class);
        when(config.label()).thenReturn(labels);
        when(labels.namespace()).thenReturn("namespace");
        when(labels.pod()).thenReturn("pod");
        when(labels.container()).thenReturn("container");
        when(config.maxLookback()).thenReturn(Duration.ofHours(720));
        when(config.filterLookback()).thenReturn(Duration.ofHours(1));
        Instance<LokiClient> clientInstance = Mockito.mock(Instance.class);
        when(clientInstance.get()).thenReturn(client);

        provider = new LokiLogProvider();
        provider.config = config;
        provider.lokiClient = clientInstance;
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("A query Loki rejects fails with Loki's reason from the response body")
    void testFetchLogsLokiRejectsQueryMessageCarriesResponseBody() {
        statusCode = 400;
        body = LIMIT_BODY;

        LogQueryException ex = assertThrows(LogQueryException.class, () -> provider.fetchLogs(request()));

        assertEquals("Loki query failed: Bad Request, status code 400: " + LIMIT_BODY.strip(), ex.getMessage());
    }

    @Test
    @DisplayName("A failure without a response body keeps the status message")
    void testFetchLogsErrorWithoutBodyMessageHasStatusOnly() {
        statusCode = 502;
        body = "";

        LogQueryException ex = assertThrows(LogQueryException.class, () -> provider.fetchLogs(request()));

        assertEquals("Loki query failed: Bad Gateway, status code 502", ex.getMessage());
    }

    private static LogFetchRequest request() {
        return LogFetchRequest.from("kafka", "my-cluster-kafka-0",
            LogCollectionParams.builder(100).sinceSeconds(600).build());
    }
}
