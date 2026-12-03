/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.ResourceResponse;
import io.quarkiverse.mcp.server.test.McpAssured;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.ConditionInfo;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.kafkauser.KafkaUserResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.kafkatopic.KafkaTopicService;
import io.streamshub.mcp.strimzi.service.kafkauser.KafkaUserService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Reads every resource template over MCP ({@code resources/read}) and checks the JSON body and its
 * redaction. Resource templates do not pass through the tool guardrails, so they redact through
 * {@code ResourceJson}.
 */
@QuarkusTest
class ResourceTemplateReadTest {

    private static final String NS = "kafka-ns";
    private static final String REDACTED = "[REDACTED]";

    @ConfigProperty(name = "quarkus.http.test-port")
    int testPort;

    @Inject
    ObjectMapper objectMapper;

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    KafkaNodePoolService nodePoolService;

    @InjectMock
    KafkaTopicService topicService;

    @InjectMock
    KafkaUserService userService;

    @InjectMock
    StrimziOperatorService operatorService;

    private McpAssured.McpSseTestClient client;
    private String secret;

    ResourceTemplateReadTest() {
    }

    @BeforeEach
    void setUp() {
        McpAssured.baseUri = URI.create("http://localhost:" + testPort);
        client = McpAssured.newConnectedSseClient();
        // Built at run time so no secret-looking literal sits in the source.
        secret = "pw-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.disconnect();
        }
    }

    private List<ConditionInfo> conditionsWithSecret() {
        return List.of(ConditionInfo.of("Ready", "False", "ConnectionError",
            "Connection failed with password=" + secret, null));
    }

    @Test
    @DisplayName("kafka-cluster-status returns the cluster and redacts secrets in condition messages")
    void testReadClusterStatusSecretInConditionRedacted() {
        when(kafkaService.getCluster(NS, "my-cluster")).thenReturn(KafkaClusterResponse.of(
            "my-cluster", NS, "Kafka", "4.2.0", null, null, null, null, "NotReady",
            conditionsWithSecret(), null, null, null, null, null, null, null, null, null, null,
            null, null, null, null));

        read(StrimziConstants.ResourceUris.kafkaStatus(NS, "my-cluster"), root -> {
            assertEquals("my-cluster", root.path("name").asText());
            assertEquals(NS, root.path("namespace").asText());
        });
    }

    @Test
    @DisplayName("kafka-cluster-topology returns the node pools and redacts secrets in condition messages")
    void testReadClusterTopologySecretInConditionRedacted() {
        when(nodePoolService.listNodePools(NS, "my-cluster")).thenReturn(List.of(
            nodePool("brokers")));

        read(StrimziConstants.ResourceUris.kafkaTopology(NS, "my-cluster"), root -> {
            assertTrue(root.isArray());
            assertEquals("brokers", root.path(0).path("name").asText());
        });
    }

    @Test
    @DisplayName("kafka-nodepool-status returns the node pool and redacts secrets in condition messages")
    void testReadNodePoolStatusSecretInConditionRedacted() {
        when(nodePoolService.getNodePool(NS, null, "brokers")).thenReturn(nodePool("brokers"));

        read(StrimziConstants.ResourceUris.nodePoolStatus(NS, "brokers"),
            root -> assertEquals("brokers", root.path("name").asText()));
    }

    @Test
    @DisplayName("kafka-topic-status returns the topic and redacts a secret-named config value")
    void testReadTopicStatusSecretNamedConfigRedacted() {
        when(topicService.getTopic(NS, null, "orders")).thenReturn(KafkaTopicResponse.of(
            "orders", NS, "my-cluster", 3, 3, "Ready", null, null, null, conditionsWithSecret(),
            Map.of("retention.ms", "604800000", "sasl.jaas.config", secret), null, Boolean.TRUE));

        read(StrimziConstants.ResourceUris.topicStatus(NS, "orders"), root -> {
            assertEquals("orders", root.path("name").asText());
            JsonNode config = root.path("configuration");
            assertEquals("604800000", config.path("retention.ms").asText());
            assertEquals(REDACTED, config.path("sasl.jaas.config").asText());
        });
    }

    @Test
    @DisplayName("kafka-user-status returns the user and redacts secrets in condition messages")
    void testReadUserStatusSecretInConditionRedacted() {
        when(userService.getUser(NS, "alice")).thenReturn(KafkaUserResponse.summary(
            "alice", NS, "my-cluster", "scram-sha-512", "simple", 2, "alice", "alice",
            "NotReady", conditionsWithSecret(), null));

        read(StrimziConstants.ResourceUris.userStatus(NS, "alice"),
            root -> assertEquals("alice", root.path("name").asText()));
    }

    @Test
    @DisplayName("strimzi-operator-status returns the operator and redacts secrets in text values")
    void testReadOperatorStatusSecretInTextRedacted() {
        when(operatorService.getOperator(NS, "strimzi-cluster-operator")).thenReturn(StrimziOperatorResponse.of(
            "strimzi-cluster-operator", NS, true, 1, 1, "1.3.1",
            "quay.io/strimzi/operator:1.3.1 password=" + secret, "2", "HEALTHY"));

        read(StrimziConstants.ResourceUris.operatorStatus(NS, "strimzi-cluster-operator"),
            root -> assertEquals("strimzi-cluster-operator", root.path("name").asText()));
    }

    @Test
    @DisplayName("resources/read carries a private 30-second cache hint")
    void testReadUserStatusCacheHintPrivateScope() {
        when(userService.getUser(NS, "bob")).thenReturn(KafkaUserResponse.summary(
            "bob", NS, "my-cluster", "tls", "simple", 0, "CN=bob", "bob", "Ready", null, null));

        client.when()
            .resourcesRead(StrimziConstants.ResourceUris.userStatus(NS, "bob"))
            .withRawAssert(raw -> {
                JsonObject result = raw.getJsonObject("result");
                assertEquals("private", result.getString("cacheScope"), raw.encode());
                assertEquals(30000L, result.getLong("ttlMs"), raw.encode());
            })
            .send()
            .thenAssertResults();
    }

    private KafkaNodePoolResponse nodePool(final String name) {
        return KafkaNodePoolResponse.of(name, NS, "my-cluster", List.of("broker"), 3, 3,
            List.of("broker"), List.of(0, 1, 2), "persistent-claim", "10Gi", null, Boolean.FALSE,
            conditionsWithSecret(), null);
    }

    private void read(final String uri, final Consumer<JsonNode> identity) {
        client.when()
            .resourcesRead(uri, (ResourceResponse response) -> {
                assertEquals(1, response.contents().size());
                String json = response.contents().getFirst().asText().text();
                assertFalse(json.contains(secret), "secret must be redacted: " + json);
                assertTrue(json.contains(REDACTED), json);
                try {
                    identity.accept(objectMapper.readTree(json));
                } catch (IOException e) {
                    throw new AssertionError("Resource body is not JSON: " + json, e);
                }
            })
            .thenAssertResults();
    }
}
