/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.tool;

import io.quarkiverse.mcp.server.JsonRpcErrorCodes;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Time-range validation at every log tool. The log tools validate {@code sinceMinutes},
 * {@code startTime} and {@code endTime} themselves before they call a service, so each tool is
 * called over MCP with every invalid combination. A non-positive {@code sinceMinutes} is rejected
 * by its {@code @Min(1)} constraint and is not repeated here.
 */
@QuarkusTest
class LogToolsTimeRangeValidationTest {

    private static final String START = "2026-01-01T10:00:00Z";
    private static final String END = "2026-01-01T11:00:00Z";

    /**
     * Each log tool with the arguments it requires.
     */
    private static final Map<String, Map<String, Object>> LOG_TOOLS = Map.of(
        "get_kafka_cluster_logs", Map.of("clusterName", "my-cluster"),
        "get_kafka_bridge_logs", Map.of("bridgeName", "my-bridge"),
        "get_kafka_connect_logs", Map.of("connectName", "my-connect"),
        "get_kafka_mirror_maker_logs", Map.of("mirrorMakerName", "my-mm2"),
        "get_strimzi_operator_logs", Map.of(),
        "get_drain_cleaner_logs", Map.of()
    );

    /**
     * Invalid time-range arguments and a fragment of the error each must produce.
     */
    private static final List<InvalidRange> INVALID_RANGES = List.of(
        new InvalidRange(Map.of("sinceMinutes", 30, "startTime", START, "endTime", END),
            "Cannot specify both sinceMinutes"),
        new InvalidRange(Map.of("startTime", START), "Both startTime and endTime must be specified"),
        new InvalidRange(Map.of("endTime", END), "Both startTime and endTime must be specified"),
        new InvalidRange(Map.of("startTime", END, "endTime", START), "startTime must be before endTime")
    );

    @ConfigProperty(name = "quarkus.http.test-port")
    int testPort;

    private McpAssured.McpSseTestClient client;

    LogToolsTimeRangeValidationTest() {
    }

    @BeforeEach
    void setUp() {
        McpAssured.baseUri = URI.create("http://localhost:" + testPort);
        client = McpAssured.newConnectedSseClient();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.disconnect();
        }
    }

    @Test
    @DisplayName("Every log tool rejects an invalid time range with INVALID_PARAMS")
    void testLogToolsInvalidTimeRangeReturnInvalidParams() {
        McpAssured.McpSseAssert calls = client.when();
        for (Map.Entry<String, Map<String, Object>> tool : LOG_TOOLS.entrySet()) {
            for (InvalidRange range : INVALID_RANGES) {
                Map<String, Object> args = new HashMap<>(tool.getValue());
                args.putAll(range.arguments());
                calls = calls.toolsCall(tool.getKey())
                    .withArguments(args)
                    .withErrorAssert(error -> {
                        String context = tool.getKey() + " " + range.arguments() + ": " + error.message();
                        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, error.code(), context);
                        assertTrue(error.message().contains(range.expectedMessage()), context);
                        assertNotNull(error.data(), context);
                        assertEquals("INVALID_PARAMS", error.data().getString("category"), context);
                    })
                    .send();
            }
        }
        calls.thenAssertResults();
    }

    /**
     * Time-range arguments that a log tool must reject.
     *
     * @param arguments       the time-range arguments
     * @param expectedMessage a fragment of the expected error message
     */
    private record InvalidRange(Map<String, Object> arguments, String expectedMessage) {
    }
}
