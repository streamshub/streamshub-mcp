/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.systemtest.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.api.model.Namespace;
import io.qameta.allure.Epic;
import io.qameta.allure.Feature;
import io.qameta.allure.Story;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.skodjob.kubetest4j.annotations.ClassNamespace;
import io.skodjob.kubetest4j.annotations.InjectResourceManager;
import io.skodjob.kubetest4j.resources.KubeResourceManager;
import io.streamshub.mcp.systemtest.AbstractST;
import io.streamshub.mcp.systemtest.Constants;
import io.streamshub.mcp.systemtest.Environment;
import io.streamshub.mcp.systemtest.clients.McpClientFactory;
import io.streamshub.mcp.systemtest.setup.mcp.ConnectivitySetup;
import io.streamshub.mcp.systemtest.setup.mcp.McpServerSetup;
import io.streamshub.mcp.systemtest.setup.strimzi.StrimziSetup;
import io.streamshub.mcp.systemtest.templates.strimzi.KafkaBridgeTemplates;
import io.streamshub.mcp.systemtest.templates.strimzi.KafkaConnectTemplates;
import io.streamshub.mcp.systemtest.templates.strimzi.KafkaNodePoolTemplates;
import io.streamshub.mcp.systemtest.templates.strimzi.KafkaTemplates;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static io.streamshub.mcp.systemtest.TestTags.METRICS;
import static io.streamshub.mcp.systemtest.TestTags.REGRESSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * System tests for pod-scraping metrics MCP tools.
 * Deploys a Kafka cluster with Bridge and Connect, then verifies
 * that instant metrics retrieval tools return well-formed responses.
 */
@Epic("Strimzi MCP E2E")
@Feature("Metrics Tools")
@Tag(REGRESSION)
@Tag(METRICS)
class MetricsToolsST extends AbstractST {

    private static final Logger LOGGER = LoggerFactory.getLogger(MetricsToolsST.class);

    @InjectResourceManager
    KubeResourceManager krm;

    @ClassNamespace(name = Constants.MCP_NAMESPACE)
    static Namespace mcpNamespace;

    @ClassNamespace(name = Constants.STRIMZI_NAMESPACE, labels = {"app=strimzi"})
    static Namespace strimziNamespace;

    @ClassNamespace(name = Constants.KAFKA_NAMESPACE, labels = {"app=strimzi"})
    static Namespace kafkaNamespace;

    private static McpAssured.McpStreamableTestClient mcpClient;

    MetricsToolsST() {
    }

    @BeforeAll
    void setup() {
        if (!Environment.SKIP_STRIMZI_INSTALL) {
            String kafkaNs = kafkaNamespace.getMetadata().getName();
            StrimziSetup.deploy(strimziNamespace.getMetadata().getName());

            KafkaTemplates.deployMetricsConfigMap(kafkaNs);
            KafkaTemplates.deployPodMonitors(kafkaNs);
            KafkaBridgeTemplates.deployMetricsConfigMap(kafkaNs);
            KafkaConnectTemplates.deployMetricsConfigMap(kafkaNs);

            krm.createOrUpdateResourceWithoutWait(
                KafkaNodePoolTemplates.controllerPool(kafkaNs, "controller-np",
                    Constants.KAFKA_CLUSTER_NAME, 3).build(),
                KafkaNodePoolTemplates.brokerPool(kafkaNs, "broker-np",
                    Constants.KAFKA_CLUSTER_NAME, 3).build());

            krm.createOrUpdateResourceWithWait(
                KafkaTemplates.kafkaWithMetricsAndCruiseControl(kafkaNs, Constants.KAFKA_CLUSTER_NAME, 1).build());

            krm.createOrUpdateResourceWithWait(
                KafkaBridgeTemplates.kafkaBridge(
                    kafkaNs, Constants.BRIDGE_NAME, Constants.KAFKA_CLUSTER_NAME, 1).build());

            krm.createOrUpdateResourceWithWait(
                KafkaConnectTemplates.kafkaConnect(
                    kafkaNs, Constants.CONNECT_CLUSTER_NAME, Constants.KAFKA_CLUSTER_NAME, 1).build());
        }

        McpServerSetup.deploy(mcpNamespace.getMetadata().getName());
        McpServerSetup.deploySensitiveRbac(
            mcpNamespace.getMetadata().getName(),
            kafkaNamespace.getMetadata().getName());
        McpServerSetup.deploySensitiveRbac(
            mcpNamespace.getMetadata().getName(),
            strimziNamespace.getMetadata().getName());

        String mcpUrl = ConnectivitySetup.expose(mcpNamespace.getMetadata().getName());
        mcpClient = McpClientFactory.create(mcpUrl);
    }

    @AfterAll
    static void cleanup() {
        if (mcpClient != null) {
            mcpClient.disconnect();
        }
    }

    // ---- Kafka Cluster Metrics ----

    @Test
    @Story("get_kafka_metrics returns metrics for cluster")
    void testGetKafkaMetrics() {
        Map<String, Object> args = Map.of("clusterName", Constants.KAFKA_CLUSTER_NAME);
        mcpClient.when()
            .toolsCall("get_kafka_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_metrics response (length={})", text.length());
                LOGGER.debug("get_kafka_metrics response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals(Environment.KAFKA_NAMESPACE, root.path("namespace").asText(), "namespace should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
                assertFalse(root.path("timestamp").isMissingNode(), "Should have timestamp");
            })
            .thenAssertResults();
    }

    @Test
    @Story("get_kafka_metrics with replication category")
    void testGetKafkaMetricsReplication() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "category", "replication");
        mcpClient.when()
            .toolsCall("get_kafka_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_metrics replication response (length={})", text.length());
                LOGGER.debug("get_kafka_metrics replication response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertTrue(root.path("categories").isArray(), "categories should be an array");
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
                boolean hasReplication = false;
                for (JsonNode cat : root.path("categories")) {
                    if ("replication".equals(cat.asText())) {
                        hasReplication = true;
                        break;
                    }
                }
                assertTrue(hasReplication, "categories should contain 'replication'");

                // Every name the replication catalog advertises must actually come back —
                // this is what catches a metric name that no longer exists on the broker.
                assertAllMetricsPresent(root, root.path("provider").asText(), CatalogNames.KAFKA_REPLICATION);
                assertFalse(root.path("message").asText().contains("No samples from"),
                    "Every Kafka node pod was scraped, so no pod should be reported without samples");
            })
            .thenAssertResults();
    }

    @Test
    @Story("get_kafka_metrics with rangeMinutes says the pod-scraping provider returned current values")
    void testGetKafkaMetricsRangeIgnoredByPodScraping() {
        // Controller-only pods lack most throughput metrics; they are compared with each other, not with brokers.
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "category", "throughput",
            "rangeMinutes", 5);
        mcpClient.when()
            .toolsCall("get_kafka_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                LOGGER.info("get_kafka_metrics throughput range response (length={})",
                    response.content().getFirst().asText().text().length());

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                String message = root.path("message").asText();
                assertTrue(message.contains("returns current values only: the requested time range was ignored"),
                    "message should say the range was ignored: " + message);
                assertFalse(message.contains("No samples from"),
                    "no Kafka node pod should be reported without samples: " + message);
            })
            .thenAssertResults();
    }

    @Test
    @Story("get_kafka_metrics returns error for non-existent cluster")
    void testGetKafkaMetricsNotFound() {
        Map<String, Object> args = Map.of("clusterName", "nonexistent-cluster-xyz");
        mcpClient.when()
            .toolsCall("get_kafka_metrics")
            .withArguments(args)
            .withErrorAssert(error -> {
                LOGGER.info("get_kafka_metrics error response: {}", error.message());
                assertToolProtocolError(error, -32002, "RESOURCE_NOT_FOUND", "not found");
            })
            .send()
            .thenAssertResults();
    }

    // ---- Kafka Exporter Metrics ----

    @Test
    @Story("get_kafka_exporter_metrics returns exporter metrics")
    void testGetKafkaExporterMetrics() {
        Map<String, Object> args = Map.of("clusterName", Constants.KAFKA_CLUSTER_NAME);
        mcpClient.when()
            .toolsCall("get_kafka_exporter_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_exporter_metrics response (length={})", text.length());
                LOGGER.debug("get_kafka_exporter_metrics response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals(Environment.KAFKA_NAMESPACE, root.path("namespace").asText());
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("timestamp").isMissingNode(), "Should have timestamp");
            })
            .thenAssertResults();
    }

    // ---- KafkaBridge Metrics ----

    @Test
    @Story("get_kafka_bridge_metrics returns metrics for Bridge")
    void testGetKafkaBridgeMetrics() {
        Map<String, Object> args = Map.of(
            "bridgeName", Constants.BRIDGE_NAME,
            "category", "resources");
        mcpClient.when()
            .toolsCall("get_kafka_bridge_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_bridge_metrics response (length={})", text.length());
                LOGGER.debug("get_kafka_bridge_metrics response:\n{}", text);

                assertEquals(Environment.KAFKA_NAMESPACE, root.path("namespace").asText());
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
                // Non-empty, and every advertised name really comes back. A bridge scrape that
                // reaches the wrong port answers with zero samples and would otherwise pass.
                assertMetricsResponse(root, "bridge_name", Constants.BRIDGE_NAME);
                assertAllMetricsPresent(root, root.path("provider").asText(), CatalogNames.BRIDGE_RESOURCES);
            })
            .thenAssertResults();
    }

    // ---- KafkaConnect Metrics ----

    @Test
    @Story("get_kafka_connect_metrics returns metrics for Connect cluster")
    void testGetKafkaConnectMetrics() {
        Map<String, Object> args = Map.of(
            "connectName", Constants.CONNECT_CLUSTER_NAME,
            "category", "worker");
        mcpClient.when()
            .toolsCall("get_kafka_connect_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_connect_metrics response (length={})", text.length());
                LOGGER.debug("get_kafka_connect_metrics response:\n{}", text);

                assertEquals(Environment.KAFKA_NAMESPACE, root.path("namespace").asText());
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
                assertMetricsResponse(root, "connect_name", Constants.CONNECT_CLUSTER_NAME);
                assertAllMetricsPresent(root, root.path("provider").asText(), CatalogNames.CONNECT_WORKER);
            })
            .thenAssertResults();
    }

    // ---- Strimzi Operator Metrics ----

    @Test
    @Story("get_strimzi_operator_metrics returns operator metrics")
    void testGetStrimziOperatorMetrics() {
        Map<String, Object> args = Map.of("category", "reconciliation");
        mcpClient.when()
            .toolsCall("get_strimzi_operator_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_strimzi_operator_metrics response (length={})", text.length());
                LOGGER.debug("get_strimzi_operator_metrics response:\n{}", text);

                assertFalse(root.path("operator_name").asText("").isEmpty(),
                    "operator_name should be present and non-empty");
                // Operator name is auto-discovered, so it is echoed back rather than asserted;
                // the value of this call is the envelope and non-empty checks it carries.
                assertMetricsResponse(root, "operator_name", root.path("operator_name").asText());
                assertAllMetricsPresent(root, root.path("provider").asText(), CatalogNames.OPERATOR_RECONCILIATION);
            })
            .thenAssertResults();
    }

    // ---- Cruise Control Metrics ----

    @Test
    @Story("get_cruise_control_metrics returns sampling metrics")
    void testGetCruiseControlMetrics() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "category", "sampling");
        mcpClient.when()
            .toolsCall("get_cruise_control_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_cruise_control_metrics response (length={})", text.length());
                LOGGER.debug("get_cruise_control_metrics response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(),
                    "cluster_name should match");
                assertEquals(Environment.KAFKA_NAMESPACE, root.path("namespace").asText(),
                    "namespace should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
                assertMetricsResponse(root, "cluster_name", Constants.KAFKA_CLUSTER_NAME);
                assertAllMetricsPresent(root, root.path("provider").asText(), CatalogNames.CC_SAMPLING);
            })
            .thenAssertResults();
    }

    // ---- Aggregation Levels ----

    @Test
    @Story("get_kafka_metrics with broker aggregation returns per-broker breakdown")
    void testGetKafkaMetricsBrokerAggregation() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "aggregation", "BROKER");
        mcpClient.when()
            .toolsCall("get_kafka_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_metrics broker aggregation response (length={})", text.length());
                LOGGER.debug("get_kafka_metrics broker aggregation response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals("broker", root.path("aggregation").asText(), "aggregation should be broker");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
            })
            .thenAssertResults();
    }

    @Test
    @Story("get_kafka_exporter_metrics with topic aggregation returns per-topic data")
    void testGetExporterMetricsTopicAggregation() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "category", "consumer_lag",
            "aggregation", "TOPIC");
        mcpClient.when()
            .toolsCall("get_kafka_exporter_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_exporter_metrics topic aggregation response (length={})",
                    text.length());
                LOGGER.debug("get_kafka_exporter_metrics topic aggregation response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertTrue(root.path("categories").isArray(), "categories should be an array");
                assertFalse(root.path("timestamp").isMissingNode(), "Should have timestamp");
            })
            .thenAssertResults();
    }

    @Test
    @Story("get_kafka_metrics with performance category and requestTypes filter")
    void testGetKafkaMetricsPerformanceWithRequestTypes() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "category", "performance",
            "requestTypes", "Produce,Fetch");
        mcpClient.when()
            .toolsCall("get_kafka_metrics", args, response -> {
                JsonNode root = assertToolSuccess(response);
                String text = response.content().getFirst().asText().text();

                LOGGER.info("get_kafka_metrics performance+requestTypes response (length={})",
                    text.length());
                LOGGER.debug("get_kafka_metrics performance+requestTypes response:\n{}", text);

                assertEquals(Constants.KAFKA_CLUSTER_NAME, root.path("cluster_name").asText(), "cluster_name should match");
                assertEquals("streamshub-pod-scraping", root.path("provider").asText());
                assertTrue(root.path("categories").isArray(), "categories should be an array");
                assertFalse(root.path("interpretation").isMissingNode(), "Should have interpretation text");
            })
            .thenAssertResults();
    }

    // ---- Time Range Validation ----

    @Test
    @Story("get_kafka_metrics rejects conflicting rangeMinutes and startTime")
    void testGetKafkaMetricsConflictingTimeParams() {
        Map<String, Object> args = Map.of(
            "clusterName", Constants.KAFKA_CLUSTER_NAME,
            "rangeMinutes", 30,
            "startTime", "2025-01-01T00:00:00Z");
        mcpClient.when()
            .toolsCall("get_kafka_metrics")
            .withArguments(args)
            .withErrorAssert(error -> assertToolProtocolError(error, -32602, "INVALID_PARAMS",
                "Cannot specify both"))
            .send()
            .thenAssertResults();
    }

    // ---- Helpers ----
    private static boolean hasLabelWithKey(JsonNode timeSeries, String key) {
        for (JsonNode series : timeSeries) {
            JsonNode labels = series.path("labels");
            if (labels.isObject() && !labels.path(key).isMissingNode()) {
                return true;
            }
        }
        return false;
    }
}
