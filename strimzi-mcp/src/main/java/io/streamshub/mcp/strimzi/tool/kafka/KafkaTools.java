/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.tool.kafka;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.Cancellation;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.MetaField;
import io.quarkiverse.mcp.server.Progress;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkiverse.mcp.server.ToolGuardrails;
import io.quarkiverse.mcp.server.WrapBusinessError;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.streamshub.mcp.common.config.ToolMetaFields;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.guardrail.ArgumentSanitizationGuardrail;
import io.streamshub.mcp.common.guardrail.GeneralRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRedactionGuardrail;
import io.streamshub.mcp.common.guardrail.ResponseSizeLimitGuardrail;
import io.streamshub.mcp.common.observability.MeasuredTool;
import io.streamshub.mcp.common.util.TimeRangeValidator;
import io.streamshub.mcp.strimzi.config.StrimziToolResources;
import io.streamshub.mcp.strimzi.config.StrimziToolsPrompts;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaBootstrapResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaCertificateResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterListResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterLogsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPoliciesResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaCertificateService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaClusterOverviewService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaFleetOverviewService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
/**
 * MCP tools for Kafka cluster operations.
 */
@Singleton
@MeasuredTool
@WrapBusinessError(value = Exception.class, unless = {ToolCallException.class, McpException.class})
public class KafkaTools {

    private static final int SECONDS_PER_MINUTE = 60;

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaCertificateService kafkaCertificateService;

    @Inject
    KafkaClusterOverviewService overviewService;

    @Inject
    KafkaFleetOverviewService fleetOverviewService;

    @ConfigProperty(name = "mcp.log.tail-lines", defaultValue = "200")
    int defaultTailLines;

    KafkaTools() {
    }

    /**
     * List Kafka clusters.
     *
     * @param namespace optional namespace filter
     * @return list of cluster responses
     */
    @RunOnVirtualThread
    @WithSpan("tool.list_kafka_clusters")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.LIST)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "list_kafka_clusters",
        description = "List Kafka clusters with status"
            + " and configuration."
            + " Optionally filter by namespace.",
        structuredContent = true,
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
    public KafkaClusterListResponse listKafkaClusters(
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        List<KafkaClusterResponse> items = kafkaService.listClusters(namespace);
        return KafkaClusterListResponse.of(items);
    }

    /**
     * Get aggregated fleet overview across all Kafka clusters.
     *
     * @param namespace optional namespace filter
     * @return the fleet overview response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_fleet_overview")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.OVERVIEW)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "get_kafka_fleet_overview",
        structuredContent = true,
        description = "Get aggregated health overview across all Kafka clusters."
            + " Shows status distribution, total broker count, and clusters with warnings."
            + " Optionally filter clusters by namespace; KafkaConnect, KafkaBridge and KafkaMirrorMaker2"
            + " that use those clusters are counted from every namespace, or only from the filtered"
            + " namespace when listing all namespaces is forbidden (see namespace_local_resources).",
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
    public KafkaFleetOverviewResponse getKafkaFleetOverview(
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return fleetOverviewService.getFleetOverview(namespace);
    }

    /**
     * Get a specific Kafka cluster.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the cluster response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_cluster")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_cluster",
        structuredContent = true,
        description = "Get detailed information about"
            + " a specific Kafka cluster including"
            + " status, version, and configuration.",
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
    public KafkaClusterResponse getKafkaCluster(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return kafkaService.getCluster(namespace, clusterName);
    }

    /**
     * Get a full overview of a Kafka cluster and all related resources.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the cluster overview response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_strimzi_kafka_cluster_overview")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.OVERVIEW)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "get_strimzi_kafka_cluster_overview",
        structuredContent = true,
        description = "Get a full overview of a Kafka cluster and all related resources."
            + " Shows operator, node pools, topic/user counts, connected KafkaConnect/Bridge, and rebalances.",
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
    public KafkaClusterOverviewResponse getKafkaClusterOverview(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return overviewService.getOverview(namespace, clusterName);
    }

    /**
     * Get pods for a Kafka cluster.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the cluster pods response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_cluster_pods")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_cluster_pods",
        structuredContent = true,
        description = "Get pod summaries for a Kafka"
            + " cluster with component type, phase,"
            + " readiness, restarts, and age.",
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
    public KafkaClusterPodsResponse getKafkaClusterPods(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return kafkaService.getClusterPods(
            namespace, clusterName
        );
    }

    /**
     * Get bootstrap server addresses for a Kafka cluster.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the bootstrap response with listener addresses
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_bootstrap_servers")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_bootstrap_servers",
        structuredContent = true,
        description = "Get bootstrap server addresses for a Kafka cluster"
            + " with listener names, types, hosts, and ports.",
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
    public KafkaBootstrapResponse getKafkaBootstrapServers(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return kafkaService.getBootstrapServers(namespace, clusterName);
    }

    /**
     * Get TLS certificate metadata and listener authentication for a Kafka cluster.
     *
     * @param clusterName  the cluster name
     * @param namespace    optional namespace
     * @param listenerName optional listener name filter
     * @return the certificate and authentication response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_cluster_certificates")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_cluster_certificates",
        structuredContent = true,
        description = "Returns TLS certificate metadata and listener authentication"
            + " configuration for a Kafka cluster."
            + " Includes certificate expiry dates, issuers, and SANs from"
            + " Strimzi-managed secrets. Requires opt-in sensitive RBAC Role.",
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
    public KafkaCertificateResponse getKafkaClusterCertificates(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.LISTENER_DESC,
            required = false
        ) final String listenerName
    ) {
        return kafkaCertificateService.getCertificates(namespace, clusterName, listenerName);
    }

    /**
     * Get PodDisruptionBudgets and NetworkPolicies for a Kafka cluster.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the policies response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_cluster_policies")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_cluster_policies",
        structuredContent = true,
        description = "Get PodDisruptionBudgets and NetworkPolicies associated with a Kafka cluster.",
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
    public KafkaClusterPoliciesResponse getKafkaClusterPolicies(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return kafkaService.getClusterPolicies(namespace, clusterName);
    }

    /**
     * Get PersistentVolumeClaims for a Kafka cluster.
     *
     * @param clusterName the cluster name
     * @param namespace   optional namespace
     * @return the PVC response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_pvcs")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_pvcs",
        structuredContent = true,
        description = "Get PersistentVolumeClaims backing a Kafka cluster including capacity and storage class expansion.",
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
    public KafkaPvcResponse getKafkaPvcs(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return kafkaService.getClusterPvcs(namespace, clusterName);
    }

    /**
     * Get logs from Kafka cluster pods.
     *
     * @param clusterName  the cluster name
     * @param namespace    optional namespace
     * @param filter       optional log filter
     * @param keywords     optional keyword list for filtering
     * @param sinceMinutes optional time range in minutes
     * @param startTime    optional absolute start time (ISO 8601)
     * @param endTime      optional absolute end time (ISO 8601)
     * @param tailLines    optional number of lines to tail
     * @param previous     optional flag for previous container logs
     * @param container    optional container name to narrow log collection
     * @param podNames     optional list of specific pod names to collect logs from
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return the cluster logs response with error analysis
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_cluster_logs")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.LOGS)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @Tool(
        name = "get_kafka_cluster_logs",
        structuredContent = true,
        description = "Get logs from Kafka cluster pods with error analysis."
            + " Returns logs from all pods belonging to the cluster,"
            + " or from specific pods when podNames is provided.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @SuppressWarnings("checkstyle:ParameterNumber")
    @ToolGuardrails(
        input  = { LogRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaClusterLogsResponse getKafkaClusterLogs(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.LOG_FILTER_DESC,
            required = false
        ) final String filter,
        @ToolArg(
            description = StrimziToolsPrompts.KEYWORDS_DESC,
            required = false
        ) final List<String> keywords,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.SINCE_MINUTES_DESC,
            required = false
        ) final Integer sinceMinutes,
        @ToolArg(
            description = StrimziToolsPrompts.START_TIME_DESC,
            required = false
        ) final String startTime,
        @ToolArg(
            description = StrimziToolsPrompts.END_TIME_DESC,
            required = false
        ) final String endTime,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.TAIL_LINES_DESC,
            required = false
        ) final Integer tailLines,
        @ToolArg(
            description = StrimziToolsPrompts.PREVIOUS_DESC,
            required = false
        ) final Boolean previous,
        @ToolArg(
            description = StrimziToolsPrompts.CONTAINER_DESC,
            required = false
        ) final String container,
        @ToolArg(
            description = StrimziToolsPrompts.POD_NAMES_DESC,
            required = false
        ) final List<String> podNames,
        final Progress progress,
        final Cancellation cancellation
    ) {
        TimeRangeValidator.validateTimeRangeParameters(sinceMinutes, startTime, endTime);
        LogCollectionParams options = LogCollectionParams.builder(
                tailLines != null ? tailLines : defaultTailLines)
            .filter(filter)
            .keywords(keywords)
            .sinceSeconds(sinceMinutes != null ? sinceMinutes * SECONDS_PER_MINUTE : null)
            .startTime(startTime)
            .endTime(endTime)
            .previous(previous)
            .container(container)
            .cancelCheck(cancellation::skipProcessingIfCancelled)
            // Only send progress if the client provided a progress token
            .progressCallback(progress.token().isPresent()
                ? (podName, completed, total) -> progress.notificationBuilder()
                    .setProgress(completed).setTotal(total)
                    .setMessage(String.format("Collecting logs from pod %s (%d/%d)", podName, completed, total))
                    .build().sendAndForget()
                : null)
            .build();
        Set<String> podNameFilter = podNames != null && !podNames.isEmpty()
            ? new LinkedHashSet<>(podNames) : null;
        return kafkaService.getClusterLogs(namespace, clusterName, options, podNameFilter);
    }
}
