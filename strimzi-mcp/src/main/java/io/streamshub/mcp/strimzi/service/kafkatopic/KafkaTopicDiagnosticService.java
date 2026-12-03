/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkatopic;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.Cancellation;
import io.quarkiverse.mcp.server.Elicitation;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.Progress;
import io.quarkiverse.mcp.server.Sampling;
import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.PaginatedResponse;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.service.BaseDiagnosticService;
import io.streamshub.mcp.common.service.DiagnosticHelper;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.NamespaceElicitationHelper;
import io.streamshub.mcp.strimzi.config.metrics.KafkaExporterMetricCategories;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaExporterMetricsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziEventsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorLogsResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.streamshub.mcp.strimzi.service.metrics.KafkaExporterMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * Orchestrates a multistep diagnostic workflow for KafkaTopics.
 *
 * <p>Gathers data from the topic, related topics, parent Kafka cluster,
 * Entity Operator logs, events for the KafkaTopic and the Entity Operator, and the topic's
 * Kafka Exporter partition metrics and consumer group lag in a single operation.
 * Optionally uses MCP Sampling for LLM triage and analysis.</p>
 *
 * <p>Individual step failures do not abort the workflow. Failed steps are
 * recorded and the report includes all data that was successfully gathered.</p>
 */
@ApplicationScoped
public class KafkaTopicDiagnosticService extends BaseDiagnosticService {

    private static final Logger LOG = Logger.getLogger(KafkaTopicDiagnosticService.class);
    private static final int PHASE1_STEPS = 3;
    private static final int MAX_PHASE2_STEPS = 4;
    /** Window of the consumer lag query: long enough to tell a growing lag from a steady one. */
    static final int CONSUMER_LAG_RANGE_MINUTES = 15;
    private static final String TOPIC_LABEL = "topic";
    private static final String CONSUMER_GROUP_LAG = "kafka_consumergroup_lag";
    private static final String STEP_TOPIC_STATUS = "topic_status";
    private static final String STEP_RELATED_TOPICS = "related_topics";
    private static final String STEP_CLUSTER_STATUS = "cluster_status";
    private static final String STEP_OPERATOR_LOGS = "operator_logs";
    private static final String STEP_EVENTS = "events";
    private static final String STEP_EXPORTER_METRICS = "exporter_metrics";
    private static final String STEP_CONSUMER_LAG = "consumer_lag";
    static final String TRUNCATED_SUM_REASON =
        "truncated at mcp.metrics.max-samples, the per-group sum is partial";

    @Inject
    KafkaTopicService topicService;

    @Inject
    KafkaService kafkaService;

    @Inject
    StrimziEventsService eventsService;

    @Inject
    StrimziOperatorService operatorService;

    @Inject
    KafkaExporterMetricsService exporterMetricsService;

    @Override
    protected Logger getLogger() {
        return LOG;
    }

    KafkaTopicDiagnosticService() {
    }

    /**
     * Run a multistep diagnostic workflow for a KafkaTopic.
     *
     * <p>Phase 1 gathers topic status, related topics, and parent cluster status.
     * Phase 2 uses Sampling (if supported) to decide which areas need deeper
     * investigation, then gathers operator logs, events, and exporter metrics.
     * Phase 3 uses Sampling to produce a root cause analysis.</p>
     *
     * @param namespace    optional namespace (elicited if ambiguous)
     * @param topicName    the KafkaTopic name
     * @param clusterName  optional Kafka cluster name
     * @param symptom      optional symptom description for context
     * @param sampling     MCP Sampling for LLM analysis (may be unsupported)
     * @param elicitation  MCP Elicitation for user input (may be unsupported)
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated diagnostic report
     */
    @SuppressWarnings({"checkstyle:ParameterNumber", "checkstyle:NPathComplexity"})
    public KafkaTopicDiagnosticReport diagnose(final String namespace,
                                                final String topicName,
                                                final String clusterName,
                                                final String symptom,
                                                final Sampling sampling,
                                                final Elicitation elicitation,
                                                final Progress progress,
                                                final Cancellation cancellation) {
        String ns = InputUtils.normalizeInput(namespace);
        ns = DiagnosticHelper.effectiveNamespace(sampling, ns);
        String name = InputUtils.normalizeName(topicName);
        String cluster = InputUtils.normalizeInput(clusterName);

        if (name == null) {
            throw McpErrors.invalidParams("Topic name is required");
        }

        LOG.infof("Starting diagnostic for KafkaTopic=%s (namespace=%s, cluster=%s, symptom=%s)",
            name, ns != null ? ns : "auto", cluster != null ? cluster : "auto", symptom);

        // Register push-based cancellation callback for async operations
        AtomicBoolean cancelled = new AtomicBoolean(false);
        DiagnosticHelper.registerCancellationCallback(cancellation, cancelled);

        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int stepIndex = 0;

        // === Phase 1: Initial data gathering ===
        int maxSteps = PHASE1_STEPS + MAX_PHASE2_STEPS;
        TopicStatusResult topicResult = gatherTopicStatus(
            ns, cluster, name, elicitation, completed);
        KafkaTopicResponse topic = topicResult.topic();
        String resolvedTopicNs = topicResult.resolvedNamespace();
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Checked KafkaTopic status: " + topic.status() + " (partitions: " + topic.partitions() + ", replicas: " + topic.replicas() + ")");
        DiagnosticHelper.checkCancellation(cancellation);

        String resolvedCluster = cluster != null ? cluster : topic.cluster();

        // The topic's own namespace scopes the list: without it, a cluster name that exists in several
        // namespaces would make the related-topics lookup AMBIGUOUS although the topic is resolved.
        PaginatedResponse<KafkaTopicResponse> relatedTopics = gatherRelatedTopics(
            topic.namespace() != null ? topic.namespace() : ns, resolvedCluster, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            relatedTopics != null ? String.format("Found %d related topics for cluster '%s'", relatedTopics.total(), resolvedCluster) : "Failed to gather related topics");
        DiagnosticHelper.checkCancellation(cancellation);

        KafkaClusterResponse clusterStatus = gatherClusterStatus(
            ns, resolvedCluster, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            clusterStatus != null ? "Checked Kafka cluster '" + resolvedCluster + "' status: " + clusterStatus.readiness() : "Failed to check cluster status");
        DiagnosticHelper.checkCancellation(cancellation);

        String resolvedNs = clusterStatus != null ? clusterStatus.namespace() : ns;
        // The Kafka topic name (status.topicName), which the exporter's topic label and the operator
        // logs use; it can differ from the KafkaTopic resource name. Before the first reconciliation
        // there is no status, and the topic does not exist in Kafka yet, so the resource name is used.
        String kafkaTopicName = topic.topicName() != null ? topic.topicName() : topic.name();
        String topicNs = topic.namespace() != null ? topic.namespace() : resolvedNs;

        // === Phase 2: Deep investigation ===
        InvestigationAreas areas = investigateAreas(
            sampling, topic, relatedTopics, clusterStatus, symptom, cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        int totalSteps = PHASE1_STEPS + areas.enabledCount();

        StrimziOperatorLogsResponse operatorLogs = null;
        if (areas.operatorLogs) {
            operatorLogs = gatherOperatorLogs(
                resolvedNs, resolvedCluster, kafkaTopicName, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                operatorLogs != null ? "Collected Strimzi Entity Operator logs" : "Failed to collect operator logs");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        StrimziEventsResponse events = null;
        if (areas.events) {
            events = gatherEvents(
                topicNs, topic.name(), resolvedNs, resolvedCluster, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                events != null ? String.format("Found %d KafkaTopic related events", events.totalEvents()) : "Failed to gather events");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        KafkaExporterMetricsResponse exporterMetrics = null;
        KafkaExporterMetricsResponse consumerLag = null;
        if (areas.exporterMetrics) {
            exporterMetrics = gatherExporterMetrics(
                resolvedNs, resolvedCluster, kafkaTopicName, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                exporterMetrics != null ? "Collected Kafka Exporter partition metrics for the topic" : "Failed to gather exporter metrics");
            DiagnosticHelper.checkCancellation(cancellation);

            consumerLag = gatherConsumerLag(
                resolvedNs, resolvedCluster, kafkaTopicName, completed, degraded, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                consumerLag != null ? "Collected consumer group lag for the topic" : "Failed to gather consumer group lag");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        // === Phase 3: Final analysis ===
        String analysis = produceAnalysis(sampling, topic, relatedTopics, clusterStatus,
            operatorLogs, events, exporterMetrics, consumerLag, symptom, resolvedTopicNs, cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        return KafkaTopicDiagnosticReport.of(topic, relatedTopics, clusterStatus, operatorLogs,
            events, exporterMetrics, consumerLag, analysis, completed, degraded, failed);
    }

    // ---- Phase 1: Initial data gathering ----

    @WithSpan("diagnose.topic.status")
    TopicStatusResult gatherTopicStatus(final String namespace,
                                         final String clusterName,
                                         final String topicName,
                                         final Elicitation elicitation,
                                         final List<String> completed) {
        try {
            KafkaTopicResponse result = topicService.getTopic(namespace, clusterName, topicName);
            completed.add(STEP_TOPIC_STATUS);
            return new TopicStatusResult(result, namespace);
        } catch (McpException e) {
            if (NamespaceElicitationHelper.isMultipleNamespacesError(e)
                    && elicitation != null && elicitation.isFormModeSupported()) {
                String resolved = NamespaceElicitationHelper.elicitNamespaceMrtr(
                    e, elicitation, "diagnosed", "namespace");
                return gatherTopicStatus(resolved, clusterName, topicName, null, completed);
            }
            throw e;
        }
    }

    /**
     * Holds the gathered topic status together with the namespace that resolved it.
     *
     * <p>{@code KafkaTopicResponse} carries no namespace accessor, so the namespace used to
     * successfully fetch the topic is threaded out here. It is used as the MRTR
     * {@code requestState} for the analysis round-trip so a stateless client does not
     * re-elicit the namespace when the parent cluster is unknown.</p>
     *
     * @param topic             the gathered KafkaTopic status
     * @param resolvedNamespace the namespace used to fetch the topic (may be null when auto-detected)
     */
    record TopicStatusResult(KafkaTopicResponse topic, String resolvedNamespace) {
    }

    @WithSpan("diagnose.topic.related_topics")
    PaginatedResponse<KafkaTopicResponse> gatherRelatedTopics(final String namespace,
                                                final String clusterName,
                                                final List<String> completed,
                                                final List<String> failed) {
        if (clusterName == null) {
            failed.add(STEP_RELATED_TOPICS + ": no cluster name available");
            return null;
        }
        try {
            PaginatedResponse<KafkaTopicResponse> result = topicService.listTopics(namespace, clusterName, null, null, null, null);
            completed.add(STEP_RELATED_TOPICS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather related topics: %s", e.getMessage());
            failed.add(STEP_RELATED_TOPICS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.topic.cluster_status")
    KafkaClusterResponse gatherClusterStatus(final String namespace,
                                              final String clusterName,
                                              final List<String> completed,
                                              final List<String> failed) {
        if (clusterName == null) {
            failed.add(STEP_CLUSTER_STATUS + ": no strimzi.io/cluster label on topic");
            return null;
        }
        try {
            KafkaClusterResponse result = kafkaService.getCluster(namespace, clusterName);
            completed.add(STEP_CLUSTER_STATUS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka cluster status: %s", e.getMessage());
            failed.add(STEP_CLUSTER_STATUS + ": " + e.getMessage());
            return null;
        }
    }

    // ---- Phase 2: Deep investigation ----

    @WithSpan("diagnose.topic.operator_logs")
    StrimziOperatorLogsResponse gatherOperatorLogs(final String namespace,
                                                    final String clusterName,
                                                    final String topicName,
                                                    final List<String> completed,
                                                    final List<String> failed) {
        try {
            LogCollectionParams params = LogCollectionParams.builder(defaultTailLines)
                .filter("errors")
                .keywords(List.of(topicName))
                .build();

            StrimziOperatorLogsResponse result = operatorService.getEntityOperatorLogs(
                namespace, clusterName, params);
            completed.add(STEP_OPERATOR_LOGS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Strimzi Entity Operator logs: %s", e.getMessage());
            failed.add(STEP_OPERATOR_LOGS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.topic.events")
    StrimziEventsResponse gatherEvents(final String topicNamespace,
                                        final String topicResourceName,
                                        final String clusterNamespace,
                                        final String clusterName,
                                        final List<String> completed,
                                        final List<String> failed) {
        try {
            // The KafkaTopic and the Entity Operator that reconciles it, not the whole cluster.
            StrimziEventsResponse result = eventsService.getKafkaTopicEvents(
                topicNamespace, topicResourceName, clusterNamespace, clusterName, null);
            completed.add(STEP_EVENTS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather KafkaTopic related events: %s", e.getMessage());
            failed.add(STEP_EVENTS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.topic.exporter_metrics")
    KafkaExporterMetricsResponse gatherExporterMetrics(final String namespace,
                                                        final String clusterName,
                                                        final String kafkaTopicName,
                                                        final List<String> completed,
                                                        final List<String> failed) {
        try {
            KafkaExporterMetricsResponse result = exporterMetricsService.getKafkaExporterMetrics(
                namespace, clusterName, KafkaExporterMetricCategories.PARTITIONS, null, null, null, null, null, null,
                Map.of(TOPIC_LABEL, kafkaTopicName));
            completed.add(STEP_EXPORTER_METRICS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka Exporter metrics: %s", e.getMessage());
            failed.add(STEP_EXPORTER_METRICS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.topic.consumer_lag")
    KafkaExporterMetricsResponse gatherConsumerLag(final String namespace,
                                                    final String clusterName,
                                                    final String kafkaTopicName,
                                                    final List<String> completed,
                                                    final List<String> degraded,
                                                    final List<String> failed) {
        try {
            // Per consumer group, summed across the topic's partitions, over a window that shows the trend.
            // Only the lag: the group's committed offset averaged over partitions means nothing.
            KafkaExporterMetricsResponse result = exporterMetricsService.getKafkaExporterMetrics(
                namespace, clusterName, null, CONSUMER_GROUP_LAG,
                CONSUMER_LAG_RANGE_MINUTES, null, null, null, AggregationLevel.TOPIC.name(),
                Map.of(TOPIC_LABEL, kafkaTopicName));
            if (result != null && Boolean.TRUE.equals(result.truncated())) {
                // The per-group sum is computed from the samples that fit under the cap, so it is too low.
                degraded.add(STEP_CONSUMER_LAG + ": " + TRUNCATED_SUM_REASON);
            } else {
                completed.add(STEP_CONSUMER_LAG);
            }
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather consumer group lag: %s", e.getMessage());
            failed.add(STEP_CONSUMER_LAG + ": " + e.getMessage());
            return null;
        }
    }

    // ---- Sampling: triage and analysis ----

    @WithSpan("diagnose.topic.investigation")
    InvestigationAreas investigateAreas(final Sampling sampling,
                                         final KafkaTopicResponse topic,
                                         final PaginatedResponse<KafkaTopicResponse> relatedTopics,
                                         final KafkaClusterResponse cluster,
                                         final String symptom,
                                         final AtomicBoolean cancelled) {
        InvestigationAreas mandatory = new InvestigationAreas(false, false, false)
            .withFloor(topic, cluster, symptom);
        if (mandatory.enabledCount() == InvestigationAreas.all().enabledCount()) {
            // The floor already enables every area, so a triage round-trip could not narrow anything.
            return mandatory;
        }
        Map<String, Object> parsed = performTriage(sampling, TRIAGE_SYSTEM_PROMPT,
            buildPhase1Summary(topic, relatedTopics, cluster, symptom), cancelled);
        InvestigationAreas areas = parsed != null ? parseInvestigationAreas(parsed) : InvestigationAreas.all();
        return areas.withFloor(topic, cluster, symptom);
    }

    @WithSpan("diagnose.topic.analysis")
    @SuppressWarnings("checkstyle:ParameterNumber")
    String produceAnalysis(final Sampling sampling,
                           final KafkaTopicResponse topic,
                           final PaginatedResponse<KafkaTopicResponse> relatedTopics,
                           final KafkaClusterResponse cluster,
                           final StrimziOperatorLogsResponse operatorLogs,
                           final StrimziEventsResponse events,
                           final KafkaExporterMetricsResponse exporterMetrics,
                           final KafkaExporterMetricsResponse consumerLag,
                           final String symptom,
                           final String resolvedNamespace,
                           final AtomicBoolean cancelled) {
        return performAnalysisMrtr(sampling, ANALYSIS_SYSTEM_PROMPT,
            buildFullSummary(topic, relatedTopics, cluster, operatorLogs, events, exporterMetrics, consumerLag,
                symptom),
            "analysis", resolvedNamespace, cancelled);
    }

    // ---- Helpers ----

    private Map<String, Object> buildPhase1Summary(final KafkaTopicResponse topic,
                                                    final PaginatedResponse<KafkaTopicResponse> relatedTopics,
                                                    final KafkaClusterResponse cluster,
                                                    final String symptom) {
        Map<String, Object> summary = new LinkedHashMap<>();
        if (symptom != null) {
            summary.put("symptom", symptom);
        }
        summary.put("topic_name", topic.name());
        summary.put("topic_status", topic.status());
        summary.put("topic_cluster", topic.cluster());
        summary.put("topic_partitions", topic.partitions());
        summary.put("topic_replicas", topic.replicas());
        if (relatedTopics != null) {
            summary.put("related_topics_count", relatedTopics.total());
        }
        if (cluster != null) {
            summary.put("cluster_readiness", cluster.readiness());
            if (cluster.brokerReplicas() != null) {
                summary.put("cluster_expected_broker_replicas", cluster.brokerReplicas().expected());
                summary.put("cluster_ready_broker_replicas", cluster.brokerReplicas().ready());
            }
            if (cluster.controllerReplicas() != null) {
                summary.put("cluster_expected_controller_replicas", cluster.controllerReplicas().expected());
                summary.put("cluster_ready_controller_replicas", cluster.controllerReplicas().ready());
            }
        }
        return summary;
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private Map<String, Object> buildFullSummary(final KafkaTopicResponse topic,
                                                  final PaginatedResponse<KafkaTopicResponse> relatedTopics,
                                                  final KafkaClusterResponse cluster,
                                                  final StrimziOperatorLogsResponse operatorLogs,
                                                  final StrimziEventsResponse events,
                                                  final KafkaExporterMetricsResponse exporterMetrics,
                                                  final KafkaExporterMetricsResponse consumerLag,
                                                  final String symptom) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (symptom != null) {
            data.put("symptom", symptom);
        }
        DiagnosticHelper.putIfNotNull(data, STEP_TOPIC_STATUS, topic);
        DiagnosticHelper.putIfNotNull(data, STEP_RELATED_TOPICS, relatedTopics);
        DiagnosticHelper.putIfNotNull(data, STEP_CLUSTER_STATUS, cluster);
        DiagnosticHelper.putIfNotNull(data, STEP_OPERATOR_LOGS, operatorLogs);
        DiagnosticHelper.putIfNotNull(data, STEP_EVENTS, events);
        DiagnosticHelper.putIfNotNull(data, STEP_EXPORTER_METRICS, exporterMetrics);
        DiagnosticHelper.putIfNotNull(data, STEP_CONSUMER_LAG, consumerLag);
        return data;
    }

    private InvestigationAreas parseInvestigationAreas(final Map<String, Object> parsed) {
        return new InvestigationAreas(
            Boolean.TRUE.equals(parsed.get(STEP_OPERATOR_LOGS)),
            Boolean.TRUE.equals(parsed.get(STEP_EVENTS)),
            Boolean.TRUE.equals(parsed.get(STEP_EXPORTER_METRICS))
        );
    }

    /**
     * Flags indicating which investigation areas the LLM recommended.
     *
     * @param operatorLogs    whether to gather Strimzi operator logs
     * @param events          whether to gather Kubernetes events
     * @param exporterMetrics whether to gather the topic's Kafka Exporter partition metrics and
     *                        consumer group lag (two steps)
     */
    record InvestigationAreas(boolean operatorLogs, boolean events, boolean exporterMetrics) {

        /**
         * Returns areas with all flags set to true (fallback when Sampling is unavailable).
         *
         * @return investigation areas with all flags enabled
         */
        static InvestigationAreas all() {
            return new InvestigationAreas(true, true, true);
        }

        /**
         * Apply the areas that are always investigated, whatever the triage answered.
         *
         * <p>A Ready topic on a Ready cluster does not mean there is nothing to find: replication
         * and partition problems, an unfinished replication-factor change and any user-reported
         * symptom are invisible in the Phase 1 status. Operator logs and events are therefore
         * gathered when the topic or cluster is not Ready, a replication change is in flight, or the
         * user described a symptom; exporter metrics are gathered whenever a symptom was described or
         * a replication change is in flight.</p>
         *
         * @param topic   the topic status from Phase 1
         * @param cluster the cluster status from Phase 1, may be null when unavailable
         * @param symptom the user-described symptom, may be null
         * @return the areas with the mandatory ones enabled
         */
        InvestigationAreas withFloor(final KafkaTopicResponse topic,
                                     final KafkaClusterResponse cluster,
                                     final String symptom) {
            boolean topicReady = KubernetesConstants.ResourceStatus.READY.equals(topic.status());
            boolean clusterReady = cluster != null
                && KubernetesConstants.ResourceStatus.READY.equals(cluster.readiness());
            boolean hasSymptom = symptom != null && !symptom.isBlank();
            boolean changing = topic.replicasChange() != null;
            boolean problem = !topicReady || !clusterReady || hasSymptom || changing;
            return new InvestigationAreas(operatorLogs || problem, events || problem,
                exporterMetrics || hasSymptom || changing);
        }

        /**
         * Count how many investigation areas are enabled.
         *
         * @return the number of enabled investigation areas
         */
        private int enabledCount() {
            int c = 0;
            if (operatorLogs) c++;
            if (events) c++;
            if (exporterMetrics) c += 2; // partition metrics and consumer lag
            return c;
        }
    }

    // ---- Sampling system prompts ----

    static final String TRIAGE_SYSTEM_PROMPT = """
        You are a Kafka topic diagnostics assistant. \
        Analyze the initial topic, related topics, and cluster findings and decide which areas \
        need deeper investigation. \
        Return ONLY a JSON object with these boolean fields: \
        operator_logs, events, exporter_metrics. \
        Set true only for areas likely to reveal the root cause. \
        A Ready topic on a Ready cluster can still have replication or partition problems, so do not \
        skip investigation only because both are Ready: if a symptom was reported, set all to true. \
        Set all to false only when there is no symptom, the topic and cluster are Ready, and nothing \
        else in the findings looks abnormal. \
        If the topic is in Error state, set operator_logs and events to true. \
        If there may be replication or partition issues, or consumers may be lagging, \
        set exporter_metrics to true (it covers this topic's partitions and consumer group lag). \
        If the cluster is NotReady, set operator_logs and events to true.\
        """;

    static final String ANALYSIS_SYSTEM_PROMPT = """
        You are diagnosing a KafkaTopic issue. Analyze all the gathered diagnostic data \
        and produce a concise root cause analysis.

        Distinguish between:
        1. Topic configuration issues (HIGH): wrong partitions, invalid replicas, bad config overrides
        2. Topic Operator issues (CRITICAL): operator crash-looping, reconciliation stuck, RBAC errors
        3. Cluster-wide issues (CRITICAL): cluster NotReady, insufficient brokers, storage exhausted
        4. Replication issues (HIGH): under-replicated partitions, offline replicas, ISR shrinkage
        5. Consumer issues (MEDIUM): consumer group lag on this topic that grows over the \
        15-minute consumer_lag window (steady lag is often normal; without a Prometheus backend \
        only a point-in-time sample is returned, so a single value shows the current lag, not a trend)

        Structure your response as:
        - Root cause (single most likely cause)
        - Severity (CRITICAL/HIGH/MEDIUM/LOW)
        - Impact (what is affected)
        - Evidence (specific findings that support the diagnosis)
        - Recommendations (prioritized, actionable steps)

        Remember: check the topic status and partition/replica configuration carefully. \
        Cross-reference with cluster readiness and operator logs for the full picture.\
        """;
}
