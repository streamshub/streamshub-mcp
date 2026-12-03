/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.tool.kafkatopic;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.MetaField;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkiverse.mcp.server.ToolGuardrails;
import io.quarkiverse.mcp.server.WrapBusinessError;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.streamshub.mcp.common.config.ToolMetaFields;
import io.streamshub.mcp.common.dto.PaginatedResponse;
import io.streamshub.mcp.common.guardrail.ArgumentSanitizationGuardrail;
import io.streamshub.mcp.common.guardrail.GeneralRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRedactionGuardrail;
import io.streamshub.mcp.common.guardrail.ResponseSizeLimitGuardrail;
import io.streamshub.mcp.common.observability.MeasuredTool;
import io.streamshub.mcp.strimzi.config.StrimziToolResources;
import io.streamshub.mcp.strimzi.config.StrimziToolsPrompts;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.TopicStatusFilter;
import io.streamshub.mcp.strimzi.service.kafkatopic.KafkaTopicService;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
/**
 * MCP tools for Kafka topic operations.
 */
@Singleton
@MeasuredTool
@WrapBusinessError(value = Exception.class, unless = {ToolCallException.class, McpException.class})
public class KafkaTopicTools {

    @Inject
    KafkaTopicService topicService;

    KafkaTopicTools() {
    }

    /**
     * List Kafka topics for a cluster with pagination.
     *
     * @param clusterName  the cluster name
     * @param namespace    optional namespace
     * @param limit        optional max topics per page
     * @param offset       optional zero-based offset
     * @param nameFilter   optional prefix/glob name filter
     * @param statusFilter optional status filter
     * @return paginated topic list response
     */
    @RunOnVirtualThread
    @WithSpan("tool.list_kafka_topics")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.LIST)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_TOPIC)
    @Tool(
        name = "list_kafka_topics",
        structuredContent = true,
        description = "List Kafka topics for a cluster with configuration, partitions, replicas, and status."
            + " Returns paginated results (default 100 per page). Use offset to get more.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { GeneralRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public PaginatedResponse<KafkaTopicResponse> listKafkaTopics(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @Min(1) @ToolArg(
            description = "Maximum number of topics to return per page.",
            required = false
        ) final Integer limit,
        @Min(0) @ToolArg(
            description = "Zero-based offset for pagination (default: 0).",
            required = false
        ) final Integer offset,
        @ToolArg(
            description = "Optional name filter. A value with no wildcard matches topics whose name"
                + " starts with it; '*' matches any sequence and '?' any single character"
                + " (e.g. 'orders-*'). Case-sensitive.",
            required = false
        ) final String nameFilter,
        @ToolArg(
            description = "Optional status filter. One of READY, NOT_READY, ERROR, PAUSED, RECONCILING,"
                + " UNKNOWN (exact readiness state) or UNMANAGED (strimzi.io/managed=false).",
            required = false
        ) final TopicStatusFilter statusFilter
    ) {
        return topicService.listTopics(namespace, clusterName, offset, limit, nameFilter, statusFilter);
    }

    /**
     * Get details for a specific Kafka topic.
     *
     * @param clusterName the cluster name
     * @param topicName   the topic name
     * @param namespace   optional namespace
     * @return the topic response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_topic")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_TOPIC)
    @Tool(
        name = "get_kafka_topic",
        structuredContent = true,
        description = "Get detailed information for a specific Kafka topic including"
            + " configuration, partitions, replicas, and status.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { GeneralRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaTopicResponse getKafkaTopic(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @NotBlank @ToolArg(
            description = "Name of the topic (e.g., 'user-events'). The Kafka topic name or the KafkaTopic"
                + " resource name; case-sensitive."
        ) final String topicName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return topicService.getTopic(namespace, clusterName, topicName);
    }
}
