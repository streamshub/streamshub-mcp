/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util;

import io.quarkiverse.mcp.server.JsonRpcErrorCodes;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link McpErrors} structured error factories.
 */
class McpErrorsTest {

    McpErrorsTest() {
    }

    @Test
    void testNotFoundWithNamespaceCarriesCodeAndData() {
        McpException ex = McpErrors.notFound("Kafka", "my-cluster", "prod");

        assertEquals(JsonRpcErrorCodes.RESOURCE_NOT_FOUND, ex.getJsonRpcErrorCode());
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, data.category());
        assertEquals("Kafka", data.resourceKind());
        assertEquals("my-cluster", data.resourceName());
        assertEquals("prod", data.namespace());
        assertTrue(ex.getMessage().contains("my-cluster"), ex.getMessage());
        assertTrue(ex.getMessage().contains("prod"), ex.getMessage());
        assertTrue(ex.getMessage().contains("not found"), ex.getMessage());
    }

    @Test
    void testNotFoundWithoutNamespace() {
        McpException ex = McpErrors.notFound("Kafka", "my-cluster", null);

        McpErrorData data = (McpErrorData) ex.getData();
        assertNull(data.namespace());
        assertTrue(ex.getMessage().contains("any namespace"), ex.getMessage());
    }

    @Test
    void testAmbiguousCarriesCandidates() {
        McpException ex = McpErrors.ambiguous("Kafka", "my-cluster", List.of("ns1", "ns2"));

        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.getJsonRpcErrorCode());
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals(List.of("ns1", "ns2"), data.candidates());
        assertTrue(ex.getMessage().contains("Multiple"), ex.getMessage());
        assertTrue(ex.getMessage().contains("ns1"), ex.getMessage());
    }

    @Test
    void testNotFoundWithoutNameOmitsNameFromMessage() {
        McpException ex = McpErrors.notFound("Strimzi operator pods", null, "prod");

        McpErrorData data = (McpErrorData) ex.getData();
        assertNull(data.resourceName());
        assertEquals("prod", data.namespace());
        assertTrue(ex.getMessage().contains("Strimzi operator pods not found in namespace prod"), ex.getMessage());
        assertFalse(ex.getMessage().contains("'"), ex.getMessage());
    }

    @Test
    void testAmbiguousWithoutNameOmitsNameFromMessage() {
        McpException ex = McpErrors.ambiguous("Strimzi operator", null, List.of("ns1", "ns2"));

        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.AMBIGUOUS, data.category());
        assertEquals(List.of("ns1", "ns2"), data.candidates());
        assertTrue(ex.getMessage().contains("Multiple Strimzi operator"), ex.getMessage());
        assertFalse(ex.getMessage().contains("named"), ex.getMessage());
    }

    @Test
    void testInvalidParams() {
        McpException ex = McpErrors.invalidParams("bad name");

        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.getJsonRpcErrorCode());
        McpErrorData data = (McpErrorData) ex.getData();
        assertEquals(McpErrorCategory.INVALID_PARAMS, data.category());
        assertEquals("bad name", ex.getMessage());
    }

    @Test
    void testNotFoundWithHintAppendsIt() {
        McpException e = McpErrors.notFound("Topic", "orders", "kafka", "It exists in cluster(s) 'a'");

        assertEquals("Topic 'orders' not found in namespace kafka. It exists in cluster(s) 'a'", e.getMessage());
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) e.getData()).category());
        assertNull(((McpErrorData) e.getData()).remediation());
    }

    @Test
    void testNotFoundWithRemediationCarriesItInData() {
        McpException e = McpErrors.notFound("Topic", "orders", "kafka",
            "It exists in cluster(s) 'a'", "Retry with that clusterName and namespace.");

        assertEquals("Topic 'orders' not found in namespace kafka. It exists in cluster(s) 'a'", e.getMessage());
        assertEquals("Retry with that clusterName and namespace.", ((McpErrorData) e.getData()).remediation());
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, ((McpErrorData) e.getData()).category());
    }

    @Test
    @DisplayName("A not-found error in a namespace names the list tool and the option to omit the namespace")
    void testNotFoundWithListToolNamespaceMessageAndRemediationNameListTool() {
        McpException e = McpErrors.notFoundWithListTool("KafkaUser", "alice", "kafka", "list_kafka_users");

        assertEquals("KafkaUser 'alice' not found in namespace kafka. Call list_kafka_users to see the available"
            + " names, or omit namespace to search all namespaces.", e.getMessage());
        McpErrorData data = (McpErrorData) e.getData();
        assertEquals("Call list_kafka_users to see the available names, or omit namespace to search all namespaces",
            data.remediation());
        assertEquals(McpErrorCategory.RESOURCE_NOT_FOUND, data.category());
        assertEquals(JsonRpcErrorCodes.RESOURCE_NOT_FOUND, e.getJsonRpcErrorCode());
    }

    @Test
    @DisplayName("A not-found error across all namespaces names only the list tool")
    void testNotFoundWithListToolAllNamespacesRemediationNamesListToolOnly() {
        McpException e = McpErrors.notFoundWithListTool("KafkaBridge", "b", null, "list_kafka_bridges");

        assertEquals("KafkaBridge 'b' not found in any namespace. Call list_kafka_bridges to see the available names.",
            e.getMessage());
        assertEquals("Call list_kafka_bridges to see the available names", ((McpErrorData) e.getData()).remediation());
    }
}
