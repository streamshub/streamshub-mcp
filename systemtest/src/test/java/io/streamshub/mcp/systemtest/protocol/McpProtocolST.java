/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.systemtest.protocol;

import io.fabric8.kubernetes.api.model.Namespace;
import io.qameta.allure.Epic;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.skodjob.kubetest4j.annotations.ClassNamespace;
import io.streamshub.mcp.systemtest.AbstractST;
import io.streamshub.mcp.systemtest.Constants;
import io.streamshub.mcp.systemtest.clients.McpClientFactory;
import io.streamshub.mcp.systemtest.setup.mcp.ConnectivitySetup;
import io.streamshub.mcp.systemtest.setup.mcp.McpServerSetup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static io.streamshub.mcp.systemtest.TestTags.REGRESSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * System tests for MCP protocol-level behavior. Deploys only the MCP server
 * (no Strimzi or Kafka) and verifies tool discovery, prompt template
 * registration, and concurrent session handling.
 */
@Epic("Strimzi MCP E2E")
@Feature("MCP Protocol discovery")
@Tag(REGRESSION)
class McpProtocolST extends AbstractST {

    private static final Logger LOGGER = LoggerFactory.getLogger(McpProtocolST.class);
    private static final int MIN_EXPECTED_TOOLS = 50;
    private static final int MIN_EXPECTED_PROMPTS = 8;
    private static final int EXPECTED_RESOURCE_TEMPLATES = 6;
    private static final int RESOURCE_NOT_FOUND = -32002;
    private static final int CONCURRENT_CALLS = 4;

    @ClassNamespace(name = Constants.MCP_NAMESPACE)
    static Namespace mcpNamespace;

    private static McpAssured.McpStreamableTestClient mcpClient;

    McpProtocolST() {
    }

    @BeforeAll
    void setup() {
        McpServerSetup.deploy(mcpNamespace.getMetadata().getName());

        String mcpUrl = ConnectivitySetup.expose(mcpNamespace.getMetadata().getName());
        mcpClient = McpClientFactory.create(mcpUrl);
    }

    @AfterAll
    static void cleanup() {
        if (mcpClient != null) {
            mcpClient.disconnect();
        }
    }

    // ---- Tool Discovery ----

    @Test
    @Story("MCP server registers all expected tools with schemas")
    void testToolDiscovery() {
        mcpClient.when()
            .toolsList(page -> {
                LOGGER.info("tools/list returned {} tools", page.size());
                assertTrue(page.size() >= MIN_EXPECTED_TOOLS,
                    "Server should register at least " + MIN_EXPECTED_TOOLS
                        + " tools, got " + page.size());
                // Spot-check critical tools exist
                assertNotNull(page.findByName("list_kafka_clusters"),
                    "Should register list_kafka_clusters");
                assertNotNull(page.findByName("get_kafka_cluster"),
                    "Should register get_kafka_cluster");
                assertNotNull(page.findByName("diagnose_kafka_cluster"),
                    "Should register diagnose_kafka_cluster");
                assertNotNull(page.findByName("get_kafka_metrics"),
                    "Should register get_kafka_metrics");
                assertNotNull(page.findByName("get_kafka_fleet_overview"),
                    "Should register get_kafka_fleet_overview");
                // Verify each tool has a description and input schema
                page.tools().forEach(tool -> {
                    assertFalse(tool.description() == null || tool.description().isBlank(),
                        "Tool '" + tool.name() + "' should have a non-empty description");
                    assertNotNull(tool.inputSchema(),
                        "Tool '" + tool.name() + "' should have an inputSchema");
                });
            })
            .thenAssertResults();
    }

    // ---- Prompt Template Discovery ----

    @Test
    @Story("MCP server registers all expected prompt templates")
    void testPromptTemplatesDiscovery() {
        mcpClient.when()
            .promptsList(page -> {
                LOGGER.info("prompts/list returned {} prompts", page.size());
                assertTrue(page.size() >= MIN_EXPECTED_PROMPTS,
                    "Server should register at least " + MIN_EXPECTED_PROMPTS
                        + " prompts, got " + page.size());
                // Verify each prompt has a description
                page.prompts().forEach(prompt -> {
                    assertFalse(prompt.description() == null || prompt.description().isBlank(),
                        "Prompt '" + prompt.name() + "' should have a non-empty description");
                    LOGGER.debug("Prompt: {} — {}", prompt.name(), prompt.description());
                });
            })
            .thenAssertResults();
    }

    // ---- Resources ----

    @Test
    @Story("Resource templates are listed and resources/read reaches the template over the wire")
    void testResourceTemplatesAndRead() {
        mcpClient.when()
            .resourcesTemplatesList(page -> {
                LOGGER.info("resources/templates/list returned {} templates", page.size());
                assertEquals(EXPECTED_RESOURCE_TEMPLATES, page.size(), "Server should register 6 resource templates");
                assertNotNull(page.findByUriTemplate(
                    "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkas/{name}/status"),
                    "Should register the kafka-cluster-status template");
            })
            .resourcesRead("strimzi://kafka.strimzi.io/namespaces/" + mcpNamespace.getMetadata().getName()
                + "/kafkas/no-such-cluster/status")
            .withErrorAssert(error -> {
                LOGGER.info("resources/read error: {} {}", error.code(), error.message());
                assertEquals(RESOURCE_NOT_FOUND, error.code(), "Missing cluster should be RESOURCE_NOT_FOUND");
                assertTrue(error.message().contains("no-such-cluster"), "Error should name the cluster");
                assertTrue(error.message().contains("not found"), "Error should say not found");
            })
            .send()
            .thenAssertResults();
    }

    // ---- Concurrent Sessions ----

    @Test
    @Story("Concurrent MCP tool calls do not crash or leak data")
    void testConcurrentToolCalls() throws InterruptedException {
        String namespace = mcpNamespace.getMetadata().getName();
        List<String> clusterNames = IntStream.range(0, CONCURRENT_CALLS)
            .mapToObj(i -> "concurrent-cluster-" + i)
            .toList();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(clusterNames.size());
        for (String clusterName : clusterNames) {
            Thread worker = new Thread(() -> {
                try {
                    mcpClient.when()
                        .toolsCall("get_kafka_cluster")
                        .withArguments(Map.of("clusterName", clusterName, "namespace", namespace))
                        .withErrorAssert(error -> {
                            LOGGER.info("Concurrent get_kafka_cluster {}: {} {}", clusterName, error.code(),
                                error.message());
                            assertToolProtocolError(error, RESOURCE_NOT_FOUND, "RESOURCE_NOT_FOUND",
                                "not found", clusterName);
                            assertEquals(clusterName, error.data().getString("resource_name"),
                                "Each response must name the cluster its own call asked for");
                            clusterNames.stream()
                                .filter(other -> !other.equals(clusterName))
                                .forEach(other -> assertFalse(error.message().contains(other),
                                    "Response for " + clusterName + " leaked " + other + ": " + error.message()));
                        })
                        .send()
                        .thenAssertResults();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    latch.countDown();
                }
            });
            worker.start();
        }
        assertTrue(latch.await(60, TimeUnit.SECONDS),
            "All concurrent calls should complete within 60 seconds");
        if (failure.get() != null) {
            throw new AssertionError("A concurrent call failed", failure.get());
        }
    }
}
