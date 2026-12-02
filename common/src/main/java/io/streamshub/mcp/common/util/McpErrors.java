/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util;

import io.quarkiverse.mcp.server.JsonRpcErrorCodes;
import io.quarkiverse.mcp.server.McpException;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;

import java.util.List;

/**
 * Factories for {@link McpException}s carrying structured {@code error.data}
 * (an {@link io.streamshub.mcp.common.dto.error.McpErrorData}) so LLM clients receive
 * machine-readable error context in addition to the human-readable message.
 */
public final class McpErrors {

    private McpErrors() {
    }

    /**
     * Build a resource-not-found error.
     *
     * @param resourceKind the resource kind (e.g. {@code Kafka})
     * @param resourceName the resource name
     * @param namespace    the namespace searched, or {@code null} if all namespaces were searched
     * @return an McpException with the RESOURCE_NOT_FOUND code and structured data
     */
    public static McpException notFound(final String resourceKind, final String resourceName,
                                        final String namespace) {
        return notFound(resourceKind, resourceName, namespace, null);
    }

    /**
     * Build a resource-not-found error with a hint on what to do next.
     *
     * @param resourceKind the resource kind (e.g. {@code Kafka})
     * @param resourceName the resource name
     * @param namespace    the namespace searched, or {@code null} if all namespaces were searched
     * @param hint         a sentence appended to the message, or {@code null} for none
     * @return an McpException with the RESOURCE_NOT_FOUND code and structured data
     */
    public static McpException notFound(final String resourceKind, final String resourceName,
                                        final String namespace, final String hint) {
        return notFound(resourceKind, resourceName, namespace, hint, null);
    }

    /**
     * Build a resource-not-found error with a hint and a machine-readable remediation.
     *
     * @param resourceKind the resource kind (e.g. {@code Kafka})
     * @param resourceName the resource name
     * @param namespace    the namespace searched, or {@code null} if all namespaces were searched
     * @param hint         a sentence appended to the message, or {@code null} for none
     * @param remediation  a short action that resolves the error, carried in {@code error.data};
     *                     {@code null} for none
     * @return an McpException with the RESOURCE_NOT_FOUND code and structured data
     */
    public static McpException notFound(final String resourceKind, final String resourceName,
                                        final String namespace, final String hint,
                                        final String remediation) {
        String location = namespace != null ? "namespace " + namespace : "any namespace";
        String named = resourceName != null ? " '" + resourceName + "'" : "";
        String message = resourceKind + named + " not found in " + location;
        if (hint != null) {
            message += ". " + hint;
        }
        McpErrorData data = new McpErrorData(
            McpErrorCategory.RESOURCE_NOT_FOUND, resourceKind, resourceName, namespace, null, remediation);
        return new McpException(message, JsonRpcErrorCodes.RESOURCE_NOT_FOUND, data);
    }

    /**
     * Build a resource-not-found error that points at the tool listing the existing resources of
     * this kind. The message ends with the hint and {@code error.data.remediation} carries it.
     *
     * @param resourceKind the resource kind (e.g. {@code KafkaTopic})
     * @param resourceName the resource name
     * @param namespace    the namespace searched, or {@code null} if all namespaces were searched
     * @param listTool     the MCP tool that lists resources of this kind (e.g. {@code list_kafka_topics})
     * @return an McpException with the RESOURCE_NOT_FOUND code and structured data
     */
    public static McpException notFoundWithListTool(final String resourceKind, final String resourceName,
                                                    final String namespace, final String listTool) {
        String remediation = listToolRemediation(namespace, listTool);
        return notFound(resourceKind, resourceName, namespace, remediation + ".", remediation);
    }

    /**
     * The remediation of a not-found error for a resource kind that has a list tool.
     *
     * @param namespace the namespace searched, or {@code null} if all namespaces were searched
     * @param listTool  the MCP tool that lists resources of the kind
     * @return the remediation sentence, without a final period
     */
    public static String listToolRemediation(final String namespace, final String listTool) {
        String remediation = "Call " + listTool + " to see the available names";
        if (namespace != null) {
            remediation += ", or omit namespace to search all namespaces";
        }
        return remediation;
    }

    /**
     * Build an ambiguity error for a resource found in multiple namespaces.
     *
     * @param resourceKind the resource kind
     * @param resourceName the resource name
     * @param candidates   the candidate namespaces
     * @return an McpException with the INVALID_PARAMS code and structured data
     */
    public static McpException ambiguous(final String resourceKind, final String resourceName,
                                         final List<String> candidates) {
        return ambiguous(resourceKind, resourceName, candidates, null);
    }

    /**
     * Build an ambiguous-resource error with a hint appended to the message.
     *
     * @param resourceKind the resource kind (e.g. {@code Kafka cluster})
     * @param resourceName the resource name
     * @param candidates   the candidate namespaces
     * @param hint         a sentence appended to the message, or {@code null} for none
     * @return an McpException with the INVALID_PARAMS code and structured data
     */
    public static McpException ambiguous(final String resourceKind, final String resourceName,
                                         final List<String> candidates, final String hint) {
        String named = resourceName != null ? " resources named '" + resourceName + "'" : " resources";
        String message = "Multiple " + resourceKind + named
            + " found in namespaces: " + String.join(", ", candidates) + ". Please specify namespace."
            + (hint != null ? " " + hint : "");
        McpErrorData data = new McpErrorData(
            McpErrorCategory.AMBIGUOUS, resourceKind, resourceName, null, List.copyOf(candidates), null);
        return new McpException(message, JsonRpcErrorCodes.INVALID_PARAMS, data);
    }

    /**
     * Build an invalid-parameters error.
     *
     * @param message the human-readable message
     * @return an McpException with the INVALID_PARAMS code and structured data
     */
    public static McpException invalidParams(final String message) {
        McpErrorData data = new McpErrorData(
            McpErrorCategory.INVALID_PARAMS, null, null, null, null, null);
        return new McpException(message, JsonRpcErrorCodes.INVALID_PARAMS, data);
    }
}
