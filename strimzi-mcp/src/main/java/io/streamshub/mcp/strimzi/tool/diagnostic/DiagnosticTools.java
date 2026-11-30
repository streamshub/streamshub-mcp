/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.tool.diagnostic;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.Cancellation;
import io.quarkiverse.mcp.server.Elicitation;
import io.quarkiverse.mcp.server.InputRequiredException;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.MetaField;
import io.quarkiverse.mcp.server.Progress;
import io.quarkiverse.mcp.server.Sampling;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkiverse.mcp.server.ToolGuardrails;
import io.quarkiverse.mcp.server.WrapBusinessError;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.streamshub.mcp.common.config.ToolMetaFields;
import io.streamshub.mcp.common.guardrail.ArgumentSanitizationGuardrail;
import io.streamshub.mcp.common.guardrail.GeneralRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRedactionGuardrail;
import io.streamshub.mcp.common.guardrail.ResponseSizeLimitGuardrail;
import io.streamshub.mcp.common.observability.MeasuredTool;
import io.streamshub.mcp.strimzi.config.StrimziToolResources;
import io.streamshub.mcp.strimzi.config.StrimziToolsPrompts;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaConfigComparisonReport;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaConnectivityDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaMetricsDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaSecurityAuditReport;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaStorageDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafka.UpgradeReadinessReport;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectorDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2DiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.operator.OperatorMetricsDiagnosticReport;
import io.streamshub.mcp.strimzi.service.kafka.KafkaClusterDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaConfigComparisonService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaConnectivityDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaMetricsDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaSecurityAuditDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafka.KafkaStorageDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafka.UpgradeReadinessDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectorDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2DiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceDiagnosticService;
import io.streamshub.mcp.strimzi.service.kafkatopic.KafkaTopicDiagnosticService;
import io.streamshub.mcp.strimzi.service.operator.OperatorMetricsDiagnosticService;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
/**
 * MCP tool for composite Kafka cluster diagnosis.
 *
 * <p>Runs a multi-step diagnostic workflow in a single tool call,
 * using Sampling for LLM analysis and Elicitation for user input.</p>
 */
@Singleton
@MeasuredTool
@WrapBusinessError(value = Exception.class,
    unless = {ToolCallException.class, McpException.class, InputRequiredException.class})
@SuppressWarnings("checkstyle:ClassFanOutComplexity")
public class DiagnosticTools {

    @Inject
    KafkaClusterDiagnosticService clusterDiagnosticService;

    @Inject
    KafkaConnectivityDiagnosticService connectivityDiagnosticService;

    @Inject
    KafkaMetricsDiagnosticService metricsDiagnosticService;

    @Inject
    KafkaStorageDiagnosticService storageDiagnosticService;

    @Inject
    KafkaConfigComparisonService configComparisonService;

    @Inject
    OperatorMetricsDiagnosticService operatorMetricsDiagnosticService;

    @Inject
    KafkaConnectDiagnosticService connectDiagnosticService;

    @Inject
    KafkaConnectorDiagnosticService connectorDiagnosticService;

    @Inject
    KafkaTopicDiagnosticService topicDiagnosticService;

    @Inject
    UpgradeReadinessDiagnosticService upgradeReadinessService;

    @Inject
    KafkaSecurityAuditDiagnosticService securityAuditService;

    @Inject
    KafkaMirrorMaker2DiagnosticService mirrorMakerDiagnosticService;

    @Inject
    KafkaBridgeDiagnosticService bridgeDiagnosticService;

    @Inject
    KafkaNodePoolDiagnosticService nodePoolDiagnosticService;

    @Inject
    KafkaRebalanceDiagnosticService rebalanceDiagnosticService;

    DiagnosticTools() {
    }

    /**
     * Run a composite diagnostic workflow for a KafkaConnect cluster.
     *
     * @param connectName  the KafkaConnect cluster name
     * @param namespace    optional namespace
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for logs and events
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for namespace disambiguation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated Connect cluster diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_connect")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_CONNECT)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_connect",
        description = "Multi-step diagnostic workflow for a KafkaConnect cluster."
            + " Gathers cluster status, connector inventory, pod health, logs, and events.",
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
    public KafkaConnectDiagnosticReport diagnoseKafkaConnect(
        @NotBlank @ToolArg(description = StrimziToolsPrompts.CONNECT_CLUSTER_DESC) final String connectName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.SYMPTOM_DESC, required = false) final String symptom,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return connectDiagnosticService.diagnose(
            namespace, connectName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaConnector.
     *
     * @param connectorName the KafkaConnector name
     * @param namespace     optional namespace
     * @param symptom       optional symptom description
     * @param sinceMinutes  optional time window for logs and events
     * @param sampling      MCP Sampling for LLM analysis
     * @param elicitation   MCP Elicitation for user input
     * @param progress      MCP progress tracking
     * @param cancellation  MCP cancellation checking
     * @return a consolidated connector diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_connector")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_CONNECTOR)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_connector",
        description = "Runs a multi-step diagnostic workflow for a KafkaConnector."
            + " Gathers connector status, parent KafkaConnect cluster health,"
            + " Connect pod status, logs, and events in a single call."
            + " Uses Sampling for LLM analysis and Elicitation for disambiguation."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaConnectorDiagnosticReport diagnoseKafkaConnector(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CONNECTOR_NAME_DESC
        ) final String connectorName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.SYMPTOM_DESC,
            required = false
        ) final String symptom,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false
        ) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return connectorDiagnosticService.diagnose(
            namespace, connectorName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a Kafka cluster.
     *
     * @param clusterName  the Kafka cluster name
     * @param namespace    optional namespace
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for logs and events
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for user input
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_cluster")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_cluster",
        description = "Runs a multi-step diagnostic workflow for a Kafka cluster."
            + " Gathers cluster status, node pools, pods, operator logs, cluster logs,"
            + " events, and metrics in a single call."
            + " Uses Sampling to get LLM analysis of intermediate results"
            + " and Elicitation to resolve ambiguity (e.g., multiple namespaces)."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaClusterDiagnosticReport diagnoseKafkaCluster(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.SYMPTOM_DESC,
            required = false
        ) final String symptom,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.SINCE_MINUTES_CLUSTER_DIAGNOSTIC_DESC,
            required = false
        ) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return clusterDiagnosticService.diagnose(
            namespace, clusterName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Compare the effective configuration of two Kafka clusters.
     *
     * @param clusterName1 the first Kafka cluster name
     * @param namespace1   optional namespace for the first cluster
     * @param clusterName2 the second Kafka cluster name
     * @param namespace2   optional namespace for the second cluster
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for namespace disambiguation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a configuration comparison report
     */
    @RunOnVirtualThread
    @WithSpan("tool.compare_kafka_clusters")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.COMPARE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "compare_kafka_clusters",
        description = "Compares the effective configuration of two Kafka clusters."
            + " Gathers broker config, resources, JVM options, listeners,"
            + " and component settings for both clusters."
            + " Uses Sampling to analyze differences by impact."
            + " Returns both configs side-by-side when Sampling is not supported.",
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
    public KafkaConfigComparisonReport compareKafkaClusters(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName1,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace1,
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER2_DESC
        ) final String clusterName2,
        @ToolArg(
            description = StrimziToolsPrompts.NS2_DESC,
            required = false
        ) final String namespace2,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return configComparisonService.compare(
            namespace1, clusterName1, namespace2, clusterName2,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite connectivity diagnostic for a Kafka cluster.
     *
     * @param clusterName  the Kafka cluster name
     * @param namespace    optional namespace
     * @param listenerName optional listener to focus on
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for user input
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated connectivity diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_connectivity")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_connectivity",
        description = "Runs a multi-step connectivity diagnostic for a Kafka cluster."
            + " Checks listeners, bootstrap addresses, TLS certificates,"
            + " authentication, pod health, and connection-related logs."
            + " Uses Sampling for analysis and Elicitation for disambiguation."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaConnectivityDiagnosticReport diagnoseKafkaConnectivity(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.CONNECTIVITY_LISTENER_DESC,
            required = false
        ) final String listenerName,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return connectivityDiagnosticService.diagnose(
            namespace, clusterName, listenerName,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite storage diagnostic workflow for a Kafka cluster.
     *
     * @param clusterName  the Kafka cluster name
     * @param namespace    optional namespace
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for events/metrics
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for user input
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated storage diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_storage")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_storage",
        description = "Runs a multi-step storage diagnostic for a Kafka cluster."
            + " Cross-checks PersistentVolumeClaims, storage capacity, volume expansion capability,"
            + " node pool storage specifications, pod health, disk metrics (log size per broker),"
            + " PVC usage against capacity (kubelet volume stats; Prometheus provider only),"
            + " and Kubernetes events."
            + " Uses Sampling for analysis and Elicitation for disambiguation."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaStorageDiagnosticReport diagnoseKafkaStorage(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.SYMPTOM_DESC,
            required = false
        ) final String symptom,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.SINCE_MINUTES_STORAGE_DESC,
            required = false
        ) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return storageDiagnosticService.diagnose(
            namespace, clusterName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite metrics diagnostic workflow for a Kafka cluster.
     *
     * @param clusterName  the Kafka cluster name
     * @param namespace    optional namespace
     * @param concern      optional concern description
     * @param rangeMinutes optional relative time range in minutes
     * @param startTime    optional absolute start time (ISO 8601)
     * @param endTime      optional absolute end time (ISO 8601)
     * @param stepSeconds  optional range query step interval in seconds
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for user input
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated metrics diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_metrics")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_metrics",
        description = "Runs a multi-step metrics diagnostic for a Kafka cluster."
            + " Gathers cluster status and pod health, then selectively queries"
            + " replication, performance, resource, and throughput metrics."
            + " Uses Sampling for analysis and Elicitation for disambiguation."
            + " Falls back to gathering all metric categories when Sampling is not supported.",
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
    public KafkaMetricsDiagnosticReport diagnoseKafkaMetrics(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.CONCERN_DESC,
            required = false
        ) final String concern,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.RANGE_MINUTES_DESC,
            required = false
        ) final Integer rangeMinutes,
        @ToolArg(
            description = StrimziToolsPrompts.START_TIME_DESC,
            required = false
        ) final String startTime,
        @ToolArg(
            description = StrimziToolsPrompts.END_TIME_DESC,
            required = false
        ) final String endTime,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.STEP_SECONDS_DESC,
            required = false
        ) final Integer stepSeconds,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return metricsDiagnosticService.diagnose(
            namespace, clusterName, concern,
            rangeMinutes, startTime, endTime, stepSeconds,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite metrics diagnostic workflow for a Strimzi operator.
     *
     * @param namespace    optional namespace
     * @param operatorName optional operator deployment name
     * @param clusterName  optional Kafka cluster name for entity operator metrics
     * @param concern      optional concern description
     * @param rangeMinutes optional relative time range in minutes
     * @param startTime    optional absolute start time (ISO 8601)
     * @param endTime      optional absolute end time (ISO 8601)
     * @param stepSeconds  optional range query step interval in seconds
     * @param sampling     MCP Sampling for LLM analysis
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated operator metrics diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_operator_metrics")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.STRIMZI_OPERATOR)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_operator_metrics",
        description = "Runs a multi-step metrics diagnostic for a Strimzi operator."
            + " Gathers operator status, then selectively queries reconciliation,"
            + " resource, and JVM metrics along with operator logs."
            + " Uses Sampling for analysis."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public OperatorMetricsDiagnosticReport diagnoseOperatorMetrics(
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.OPERATOR_NAME_DESC,
            required = false
        ) final String operatorName,
        @ToolArg(
            description = StrimziToolsPrompts.OPERATOR_CLUSTER_DESC,
            required = false
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.CONCERN_DESC,
            required = false
        ) final String concern,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.RANGE_MINUTES_DESC,
            required = false
        ) final Integer rangeMinutes,
        @ToolArg(
            description = StrimziToolsPrompts.START_TIME_DESC,
            required = false
        ) final String startTime,
        @ToolArg(
            description = StrimziToolsPrompts.END_TIME_DESC,
            required = false
        ) final String endTime,
        @Min(1) @ToolArg(
            description = StrimziToolsPrompts.STEP_SECONDS_DESC,
            required = false
        ) final Integer stepSeconds,
        final Sampling sampling,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return operatorMetricsDiagnosticService.diagnose(
            namespace, operatorName, clusterName, concern,
            rangeMinutes, startTime, endTime, stepSeconds,
            sampling, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaTopic.
     *
     * @param topicName    the Kafka topic name or KafkaTopic resource name
     * @param clusterName  optional Kafka cluster name
     * @param namespace    optional namespace
     * @param symptom      optional symptom description
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for user input
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated topic diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_topic")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_TOPIC)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_topic",
        description = "Runs a multi-step diagnostic workflow for a KafkaTopic."
            + " Gathers topic status, related topics, cluster health,"
            + " operator logs, events for the topic and its Entity Operator,"
            + " the topic's Kafka Exporter partition metrics and its consumer group lag"
            + " (last 15 minutes; without a Prometheus backend only a point-in-time sample is returned) in a single call."
            + " Uses Sampling for LLM analysis and Elicitation for disambiguation."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaTopicDiagnosticReport diagnoseKafkaTopic(
        @NotBlank @ToolArg(
            description = "Kafka topic name or KafkaTopic resource name (e.g., 'my-topic')."
        ) final String topicName,
        @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC,
            required = false
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = StrimziToolsPrompts.SYMPTOM_DESC,
            required = false
        ) final String symptom,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return topicDiagnosticService.diagnose(
            namespace, topicName, clusterName, symptom,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Assess whether a Kafka cluster is ready for a version upgrade.
     *
     * @param clusterName   the Kafka cluster name
     * @param namespace     optional namespace
     * @param targetVersion optional target version
     * @param sampling      MCP Sampling for LLM analysis
     * @param elicitation   MCP Elicitation for user input
     * @param progress      MCP progress tracking
     * @param cancellation  MCP cancellation checking
     * @return an upgrade readiness report with GO/NO-GO verdict
     */
    @RunOnVirtualThread
    @WithSpan("tool.assess_upgrade_readiness")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.ASSESS)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "assess_upgrade_readiness",
        description = "Assesses whether a Kafka cluster is ready for a Strimzi or Kafka upgrade."
            + " Checks cluster health, operator status, pod health, replication,"
            + " resource headroom, Drain Cleaner, and certificates."
            + " Uses Sampling for GO/NO-GO verdict and Elicitation for disambiguation."
            + " Falls back to gathering all data when Sampling is not supported.",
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
    public UpgradeReadinessReport assessUpgradeReadiness(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.CLUSTER_DESC
        ) final String clusterName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace,
        @ToolArg(
            description = "Target Kafka or Strimzi version for the upgrade,"
                + " e.g. 'Kafka 4.2.0' or 'Strimzi 1.3.0'."
                + " A bare version below 2.0 is read as a Strimzi version; prefix it with 'Kafka' to override.",
            required = false
        ) final String targetVersion,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return upgradeReadinessService.diagnose(
            namespace, clusterName, targetVersion,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a server-driven security audit of a Kafka cluster.
     *
     * @param clusterName  the Kafka cluster name
     * @param namespace    optional namespace (elicited if ambiguous)
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for namespace disambiguation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return the security audit report
     */
    @RunOnVirtualThread
    @WithSpan("tool.audit_kafka_security")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.AUDIT)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "audit_kafka_security",
        description = "Runs a multi-step security audit of a Kafka cluster."
            + " Gathers listener authentication/TLS configuration, authorization type,"
            + " certificate expiry, the KafkaUser inventory, and the ACL matrix with"
            + " over-broad grants pre-flagged, in a single call."
            + " Uses Sampling to produce an LLM security analysis and Elicitation to resolve"
            + " namespace ambiguity. Falls back to gathering all data when Sampling is not supported.",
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
    public KafkaSecurityAuditReport auditKafkaSecurity(
        @NotBlank @ToolArg(description = StrimziToolsPrompts.CLUSTER_DESC) final String clusterName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return securityAuditService.audit(
            namespace, clusterName, sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaMirrorMaker2 instance.
     *
     * @param mirrorMakerName the KafkaMirrorMaker2 name
     * @param namespace       optional namespace
     * @param symptom         optional symptom description
     * @param sinceMinutes    optional time window for logs and events
     * @param sampling        MCP Sampling for LLM analysis
     * @param elicitation     MCP Elicitation for namespace disambiguation
     * @param progress        MCP progress tracking
     * @param cancellation    MCP cancellation checking
     * @return a consolidated MM2 diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_mirror_maker")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_MIRROR_MAKER_2)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_mirror_maker",
        description = "Multi-step diagnostic workflow for KafkaMirrorMaker2."
            + " Gathers MM2 status, connector health, pod status, logs, and events.",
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
    public KafkaMirrorMaker2DiagnosticReport diagnoseKafkaMirrorMaker(
        @NotBlank @ToolArg(description = StrimziToolsPrompts.MIRROR_MAKER_NAME_DESC) final String mirrorMakerName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.SYMPTOM_DESC, required = false) final String symptom,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return mirrorMakerDiagnosticService.diagnose(
            namespace, mirrorMakerName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaBridge instance.
     *
     * @param bridgeName   the KafkaBridge name
     * @param namespace    optional namespace
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for logs and events
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for namespace disambiguation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated KafkaBridge diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_bridge")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_BRIDGE)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_bridge",
        description = "Multi-step diagnostic workflow for KafkaBridge."
            + " Gathers bridge status, HTTP listener and client configuration, pod health,"
            + " logs, events, and kafka_bridge_* HTTP metrics.",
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
    public KafkaBridgeDiagnosticReport diagnoseKafkaBridge(
        @NotBlank @ToolArg(description = StrimziToolsPrompts.BRIDGE_NAME_DESC) final String bridgeName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.SYMPTOM_DESC, required = false) final String symptom,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return bridgeDiagnosticService.diagnose(
            namespace, bridgeName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaNodePool.
     *
     * @param nodePoolName the KafkaNodePool name
     * @param namespace    optional namespace
     * @param clusterName  optional parent Kafka cluster name
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for events and logs
     * @param sampling     MCP Sampling for LLM analysis
     * @param elicitation  MCP Elicitation for namespace disambiguation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated KafkaNodePool diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_node_pool")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_NODE_POOL)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_node_pool",
        description = "Multi-step diagnostic workflow for a KafkaNodePool."
            + " Gathers node pool status (roles, replicas, node IDs, storage, conditions), pod health,"
            + " PVC storage binding, Kubernetes events, and pod logs to diagnose scaling stuck,"
            + " node IDs not assigned, storage not bound, and pods not scheduling.",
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
    public KafkaNodePoolDiagnosticReport diagnoseKafkaNodePool(
        @NotBlank @ToolArg(
            description = "Name of the node pool (e.g., 'kafka', 'controller')."
        ) final String nodePoolName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.CLUSTER_DESC, required = false) final String clusterName,
        @ToolArg(description = StrimziToolsPrompts.SYMPTOM_DESC, required = false) final String symptom,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return nodePoolDiagnosticService.diagnose(
            namespace, nodePoolName, clusterName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }

    /**
     * Run a composite diagnostic workflow for a KafkaRebalance.
     *
     * @param rebalanceName the KafkaRebalance name
     * @param namespace     optional namespace
     * @param symptom       optional symptom description
     * @param sinceMinutes  optional time window for events and Cruise Control logs
     * @param sampling      MCP Sampling for LLM analysis
     * @param elicitation   MCP Elicitation for namespace disambiguation
     * @param progress      MCP progress tracking
     * @param cancellation  MCP cancellation checking
     * @return a consolidated KafkaRebalance diagnostic report
     */
    @RunOnVirtualThread
    @WithSpan("tool.diagnose_kafka_rebalance")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.DIAGNOSE)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_REBALANCE)
    @MetaField(name = ToolMetaFields.COMPOSITE, value = "true", type = MetaField.Type.BOOLEAN)
    @Tool(
        name = "diagnose_kafka_rebalance",
        description = "Multi-step diagnostic workflow for KafkaRebalance."
            + " Gathers rebalance status and conditions, optimization metrics, progress ConfigMap,"
            + " Cruise Control pod logs, and Kubernetes events to diagnose stuck rebalances"
            + " (PendingProposal, ProposalReady, Rebalancing, NotReady).",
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
    public KafkaRebalanceDiagnosticReport diagnoseKafkaRebalance(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.REBALANCE_NAME_DESC
        ) final String rebalanceName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.SYMPTOM_DESC, required = false) final String symptom,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DIAGNOSTIC_DESC,
            required = false) final Integer sinceMinutes,
        final Sampling sampling,
        final Elicitation elicitation,
        final Progress progress,
        final Cancellation cancellation
    ) {
        return rebalanceDiagnosticService.diagnose(
            namespace, rebalanceName, symptom, sinceMinutes,
            sampling, elicitation, progress, cancellation);
    }
}
