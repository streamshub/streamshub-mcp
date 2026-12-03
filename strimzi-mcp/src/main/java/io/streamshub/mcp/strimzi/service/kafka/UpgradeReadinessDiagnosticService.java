/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.Cancellation;
import io.quarkiverse.mcp.server.Elicitation;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.Progress;
import io.quarkiverse.mcp.server.Sampling;
import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.dto.PaginatedResponse;
import io.streamshub.mcp.common.service.BaseDiagnosticService;
import io.streamshub.mcp.common.service.DiagnosticHelper;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.NamespaceElicitationHelper;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.config.metrics.KafkaMetricCategories;
import io.streamshub.mcp.strimzi.dto.draincleaner.DrainCleanerReadinessResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaCertificateResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.UpgradePreflightFinding;
import io.streamshub.mcp.strimzi.dto.kafka.UpgradeReadinessReport;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaMetricsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziEventsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorConfigResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorResponse;
import io.streamshub.mcp.strimzi.service.draincleaner.DrainCleanerService;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.streamshub.mcp.strimzi.service.kafkatopic.KafkaTopicService;
import io.streamshub.mcp.strimzi.service.metrics.KafkaMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.strimzi.api.kafka.model.kafka.Kafka;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * Orchestrates a multistep upgrade readiness diagnostic workflow for Kafka clusters.
 *
 * <p>Gathers data from the Kafka cluster, Strimzi operator, node pools, pods,
 * metrics, drain cleaner, certificates, and events. Optionally uses MCP Sampling
 * for LLM triage and GO/NO-GO analysis.</p>
 *
 * <p>Individual step failures do not abort the workflow. Failed steps are
 * recorded and the report includes all data that was successfully gathered.</p>
 */
@ApplicationScoped
public class UpgradeReadinessDiagnosticService extends BaseDiagnosticService {

    private static final Logger LOG = Logger.getLogger(UpgradeReadinessDiagnosticService.class);
    private static final int PHASE1_STEPS = 6;
    private static final int MAX_PHASE2_STEPS = 5;
    /** Replication metrics window, matching the prompts' {@code rangeMinutes=15}, so lag can be judged as a trend. */
    static final int REPLICATION_RANGE_MINUTES = 15;
    private static final String STEP_CLUSTER_STATUS = "cluster_status";
    private static final String STEP_OPERATOR_STATUS = "operator_status";
    private static final String STEP_NODE_POOLS_AND_PODS = "node_pools_and_pods";
    private static final String STEP_REPLICATION_METRICS = "replication_metrics";
    private static final String STEP_PERFORMANCE_METRICS = "performance_metrics";
    private static final String STEP_RESOURCE_METRICS = "resource_metrics";
    private static final String STEP_DRAIN_CLEANER = "drain_cleaner";
    private static final String STEP_CERTIFICATES = "certificates";
    private static final String STEP_EVENTS = "events";
    private static final String STEP_ACTIVE_REBALANCES = "active_rebalances";
    private static final String STEP_PREFLIGHT = "preflight_checks";

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaNodePoolService nodePoolService;

    @Inject
    StrimziOperatorService operatorService;

    @Inject
    StrimziEventsService eventsService;

    @Inject
    DrainCleanerService drainCleanerService;

    @Inject
    KafkaCertificateService certificateService;

    @Inject
    KafkaMetricsService metricsService;

    @Inject
    KafkaRebalanceService rebalanceService;

    @Inject
    KafkaTopicService topicService;

    @Override
    protected Logger getLogger() {
        return LOG;
    }

    UpgradeReadinessDiagnosticService() {
    }

    /**
     * Run a multistep upgrade readiness diagnostic workflow for a Kafka cluster.
     *
     * <p>Phase 1 gathers cluster status, operator status, node pools with pods, and
     * replication metrics. Phase 2 uses Sampling (if supported) to decide which areas
     * need deeper investigation, then gathers performance metrics, resource metrics,
     * drain cleaner status, certificates, and events. Phase 3 uses Sampling to produce
     * a GO/NO-GO upgrade verdict.</p>
     *
     * @param namespace     optional namespace (elicited if ambiguous)
     * @param clusterName   the Kafka cluster name
     * @param targetVersion optional target Kafka version for context
     * @param sampling      MCP Sampling for LLM analysis (may be unsupported)
     * @param elicitation   MCP Elicitation for user input (may be unsupported)
     * @param progress      MCP progress tracking
     * @param cancellation  MCP cancellation checking
     * @return a consolidated upgrade readiness report
     */
    @SuppressWarnings({"checkstyle:ParameterNumber", "checkstyle:NPathComplexity", "checkstyle:CyclomaticComplexity"})
    public UpgradeReadinessReport diagnose(final String namespace,
                                            final String clusterName,
                                            final String targetVersion,
                                            final Sampling sampling,
                                            final Elicitation elicitation,
                                            final Progress progress,
                                            final Cancellation cancellation) {
        String ns = InputUtils.normalizeInput(namespace);
        String name = InputUtils.normalizeInput(clusterName);
        String version = InputUtils.normalizeInput(targetVersion);

        ns = DiagnosticHelper.effectiveNamespace(sampling, ns);

        if (name == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        LOG.infof("Starting upgrade readiness check for cluster=%s (namespace=%s, targetVersion=%s)",
            name, ns != null ? ns : "auto", version != null ? version : "not specified");

        // Register push-based cancellation callback for async operations
        AtomicBoolean cancelled = new AtomicBoolean(false);
        DiagnosticHelper.registerCancellationCallback(cancellation, cancelled);

        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int stepIndex = 0;

        // === Phase 1: Initial data gathering ===
        int maxSteps = PHASE1_STEPS + MAX_PHASE2_STEPS;
        KafkaClusterResponse cluster = gatherClusterStatus(
            ns, name, elicitation, completed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Checked Kafka cluster status: " + cluster.readiness() + " (version: " + cluster.kafkaVersion() + ")");
        DiagnosticHelper.checkCancellation(cancellation);

        String resolvedNs = cluster.namespace();

        StrimziOperatorResponse operator = gatherOperatorStatus(
            null, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            operator != null
                ? "Checked Strimzi operator '" + operator.name() + "' status: " + operator.status()
                    + " (version: " + operator.version() + ")"
                : "No Strimzi operator found");
        DiagnosticHelper.checkCancellation(cancellation);

        List<String> nodePoolsAndPodsReasons = new ArrayList<>();
        List<KafkaNodePoolResponse> nodePools = gatherNodePoolsData(
            resolvedNs, name, nodePoolsAndPodsReasons);
        KafkaClusterPodsResponse pods = gatherPodsData(
            resolvedNs, name, nodePoolsAndPodsReasons);
        recordNodePoolsAndPodsStep(nodePools, pods, nodePoolsAndPodsReasons, completed, degraded, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            describeNodePoolsAndPods(nodePools, pods));
        DiagnosticHelper.checkCancellation(cancellation);

        KafkaMetricsResponse replicationMetrics = gatherReplicationMetrics(
            resolvedNs, name, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            replicationMetrics != null ? "Gathered replication health metrics" : "Failed to gather replication metrics");
        DiagnosticHelper.checkCancellation(cancellation);

        List<KafkaRebalanceResponse> activeRebalances = gatherActiveRebalances(
            resolvedNs, name, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            activeRebalances == null ? "Failed to check active rebalances"
                : activeRebalances.isEmpty() ? "No active rebalances found (safe to proceed)"
                : String.format("WARNING: %d active rebalance(s) found — upgrade blocked", activeRebalances.size()));
        DiagnosticHelper.checkCancellation(cancellation);

        List<UpgradePreflightFinding> preflight = gatherPreflightFindings(
            resolvedNs, name, cluster, operator, version, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            preflight == null ? "Failed to run topic durability and version path checks"
                : String.format("Pre-flight checks found %d issue(s) (topic durability, unclean election, version path)",
                    preflight.size()));
        DiagnosticHelper.checkCancellation(cancellation);

        // === Phase 2: Deep investigation ===
        InvestigationAreas areas = investigateAreas(
            sampling, cluster, operator, nodePools, pods,
            replicationMetrics, version, cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        int totalSteps = PHASE1_STEPS + areas.enabledCount();

        KafkaMetricsResponse performanceMetrics = null;
        if (areas.performanceMetrics) {
            performanceMetrics = gatherPerformanceMetrics(
                resolvedNs, name, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                performanceMetrics != null ? "Gathered performance metrics" : "Failed to gather performance metrics");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        KafkaMetricsResponse resourceMetrics = null;
        if (areas.resourceMetrics) {
            resourceMetrics = gatherResourceMetrics(
                resolvedNs, name, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                resourceMetrics != null ? "Gathered resource metrics" : "Failed to gather resource metrics");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        DrainCleanerReadinessResponse drainCleaner = null;
        if (areas.drainCleaner) {
            drainCleaner = gatherDrainCleaner(
                completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                drainCleaner != null
                    ? "Checked Drain Cleaner readiness: " + drainCleaner.readinessLabel()
                    : "Failed to check Drain Cleaner readiness");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        KafkaCertificateResponse certificates = null;
        if (areas.certificates) {
            certificates = gatherCertificates(
                resolvedNs, name, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                certificates != null ? "Checked certificate expiry status" : "Failed to check certificates");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        StrimziEventsResponse events = null;
        if (areas.events) {
            events = gatherEvents(
                resolvedNs, name, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps,
                events != null
                    ? String.format("Found %d cluster-related events", events.totalEvents())
                    : "Failed to gather cluster events");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        // === Phase 3: Final analysis ===
        String analysis = produceAnalysis(sampling, cluster, operator,
            nodePools, pods, replicationMetrics, activeRebalances,
            performanceMetrics, resourceMetrics, drainCleaner,
            certificates, events, preflight, version, unavailableData(degraded, failed), cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        return UpgradeReadinessReport.of(cluster, operator, nodePools, pods,
            replicationMetrics, performanceMetrics, resourceMetrics,
            drainCleaner, certificates, events, activeRebalances, preflight, analysis,
            completed, degraded, failed.isEmpty() ? null : failed);
    }

    // ---- Phase 1: Initial data gathering ----

    @WithSpan("diagnose.upgrade.cluster_status")
    KafkaClusterResponse gatherClusterStatus(final String namespace,
                                              final String clusterName,
                                              final Elicitation elicitation,
                                              final List<String> completed) {
        try {
            KafkaClusterResponse result = kafkaService.getCluster(namespace, clusterName);
            completed.add(STEP_CLUSTER_STATUS);
            return result;
        } catch (McpException e) {
            if (NamespaceElicitationHelper.isMultipleNamespacesError(e)
                    && elicitation != null && elicitation.isFormModeSupported()) {
                String resolved = NamespaceElicitationHelper.elicitNamespaceMrtr(
                    e, elicitation, "checked for upgrade readiness", "namespace");
                return gatherClusterStatus(resolved, clusterName, null, completed);
            }
            throw e;
        }
    }

    @WithSpan("diagnose.upgrade.operator_status")
    StrimziOperatorResponse gatherOperatorStatus(final String namespace,
                                                  final List<String> completed,
                                                  final List<String> failed) {
        try {
            List<StrimziOperatorResponse> operators = operatorService.listOperators(namespace);
            if (operators.isEmpty()) {
                failed.add(STEP_OPERATOR_STATUS + ": no Strimzi operator found");
                return null;
            }
            StrimziOperatorResponse result = operators.getFirst();
            completed.add(STEP_OPERATOR_STATUS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Strimzi operator status: %s", e.getMessage());
            failed.add(STEP_OPERATOR_STATUS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.node_pools")
    List<KafkaNodePoolResponse> gatherNodePoolsData(final String namespace,
                                                     final String clusterName,
                                                     final List<String> reasons) {
        try {
            return nodePoolService.listNodePools(namespace, clusterName);
        } catch (Exception e) {
            LOG.warnf("Failed to gather node pools: %s", e.getMessage());
            reasons.add("node pools unavailable: " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.cluster_pods")
    KafkaClusterPodsResponse gatherPodsData(final String namespace,
                                             final String clusterName,
                                             final List<String> reasons) {
        try {
            return kafkaService.getClusterPods(namespace, clusterName);
        } catch (Exception e) {
            LOG.warnf("Failed to gather cluster pods: %s", e.getMessage());
            reasons.add("pods unavailable: " + e.getMessage());
            return null;
        }
    }

    /**
     * Record the combined node pools and pods step: completed when both halves arrived, degraded when
     * only one did, failed when neither did.
     */
    void recordNodePoolsAndPodsStep(final List<KafkaNodePoolResponse> nodePools,
                                     final KafkaClusterPodsResponse pods,
                                     final List<String> reasons,
                                     final List<String> completed,
                                     final List<String> degraded,
                                     final List<String> failed) {
        String detail = STEP_NODE_POOLS_AND_PODS + ": " + String.join("; ", reasons);
        if (nodePools != null && pods != null) {
            completed.add(STEP_NODE_POOLS_AND_PODS);
        } else if (nodePools != null || pods != null) {
            degraded.add(detail);
        } else {
            failed.add(detail);
        }
    }

    private static String describeNodePoolsAndPods(final List<KafkaNodePoolResponse> nodePools,
                                                   final KafkaClusterPodsResponse pods) {
        if (nodePools != null && pods != null) {
            return String.format("Gathered %d node pool(s) and cluster pod health", nodePools.size());
        }
        if (nodePools != null) {
            return String.format("Gathered %d node pool(s); failed to gather cluster pod health", nodePools.size());
        }
        return pods != null
            ? "Failed to gather node pools; gathered cluster pod health"
            : "Failed to gather node pools and cluster pod health";
    }

    private static List<String> unavailableData(final List<String> degraded, final List<String> failed) {
        List<String> all = new ArrayList<>(degraded);
        all.addAll(failed);
        return all;
    }

    @WithSpan("diagnose.upgrade.replication_metrics")
    KafkaMetricsResponse gatherReplicationMetrics(final String namespace,
                                                   final String clusterName,
                                                   final List<String> completed,
                                                   final List<String> failed) {
        try {
            KafkaMetricsResponse result = metricsService.getKafkaMetrics(
                namespace, clusterName, KafkaMetricCategories.REPLICATION,
                null, REPLICATION_RANGE_MINUTES, null, null, null, null, null);
            completed.add(STEP_REPLICATION_METRICS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather replication metrics: %s", e.getMessage());
            failed.add(STEP_REPLICATION_METRICS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.active_rebalances")
    List<KafkaRebalanceResponse> gatherActiveRebalances(final String namespace,
                                                         final String clusterName,
                                                         final List<String> completed,
                                                         final List<String> failed) {
        try {
            List<KafkaRebalanceResponse> all = rebalanceService.listRebalances(
                namespace, clusterName);
            List<KafkaRebalanceResponse> active = all.stream()
                .filter(r -> KafkaRebalanceService.isActiveRebalanceState(r.state()))
                .toList();
            completed.add(STEP_ACTIVE_REBALANCES);
            return active;
        } catch (Exception e) {
            LOG.warnf("Failed to check active rebalances: %s", e.getMessage());
            failed.add(STEP_ACTIVE_REBALANCES + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.preflight")
    List<UpgradePreflightFinding> gatherPreflightFindings(final String namespace,
                                                           final String clusterName,
                                                           final KafkaClusterResponse cluster,
                                                           final StrimziOperatorResponse operator,
                                                           final String targetVersion,
                                                           final List<String> completed,
                                                           final List<String> failed) {
        // Needs only the cluster, so a failed topic listing must not drop it.
        List<UpgradePreflightFinding> reconciliation = UpgradePreflightChecks.reconciliationFindings(cluster);
        try {
            Map<String, Object> brokerConfig = null;
            Kafka kafka = kafkaService.findKafkaCluster(namespace, clusterName);
            if (kafka.getSpec() != null && kafka.getSpec().getKafka() != null) {
                brokerConfig = kafka.getSpec().getKafka().getConfig();
            }
            PaginatedResponse<KafkaTopicResponse> topicPage = topicService.listTopics(
                namespace, clusterName, null, Integer.MAX_VALUE, null, null);
            List<KafkaTopicResponse> topics = topicPage.items();

            List<UpgradePreflightFinding> findings = new ArrayList<>(reconciliation);
            findings.addAll(UpgradePreflightChecks.topicFindings(brokerConfig, topics));
            if (Boolean.TRUE.equals(topicPage.truncated())) {
                findings.add(UpgradePreflightChecks.truncationFinding(topics.size(), topicPage.total()));
            }

            List<String> supported = null;
            if (UpgradePreflightChecks.parseKafkaTarget(targetVersion) != null) {
                supported = gatherSupportedKafkaVersions(operator, failed);
            }
            findings.addAll(UpgradePreflightChecks.versionFindings(cluster, targetVersion, supported));

            completed.add(STEP_PREFLIGHT);
            return findings;
        } catch (Exception e) {
            LOG.warnf("Failed to run upgrade pre-flight checks: %s", e.getMessage());
            failed.add(STEP_PREFLIGHT + ": " + e.getMessage());
            return reconciliation.isEmpty() ? null : reconciliation;
        }
    }

    private List<String> gatherSupportedKafkaVersions(final StrimziOperatorResponse operator,
                                                      final List<String> failed) {
        try {
            StrimziOperatorConfigResponse config = operator != null
                ? operatorService.getOperatorConfig(operator.namespace(), operator.name())
                : operatorService.getOperatorConfig(null, null);
            return config.supportedKafkaVersions();
        } catch (Exception e) {
            LOG.warnf("Could not read supported Kafka versions from the Strimzi operator: %s", e.getMessage());
            failed.add("operator_supported_versions: " + e.getMessage());
            return null;
        }
    }

    // ---- Phase 2: Deep investigation ----

    @WithSpan("diagnose.upgrade.performance_metrics")
    KafkaMetricsResponse gatherPerformanceMetrics(final String namespace,
                                                   final String clusterName,
                                                   final List<String> completed,
                                                   final List<String> failed) {
        try {
            KafkaMetricsResponse result = metricsService.getKafkaMetrics(
                namespace, clusterName, "performance",
                null, null, null, null, null, null, null);
            completed.add(STEP_PERFORMANCE_METRICS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather performance metrics: %s", e.getMessage());
            failed.add(STEP_PERFORMANCE_METRICS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.resource_metrics")
    KafkaMetricsResponse gatherResourceMetrics(final String namespace,
                                                final String clusterName,
                                                final List<String> completed,
                                                final List<String> failed) {
        try {
            KafkaMetricsResponse result = metricsService.getKafkaMetrics(
                namespace, clusterName, "resources",
                null, null, null, null, null, null, null);
            completed.add(STEP_RESOURCE_METRICS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather resource metrics: %s", e.getMessage());
            failed.add(STEP_RESOURCE_METRICS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.drain_cleaner")
    DrainCleanerReadinessResponse gatherDrainCleaner(final List<String> completed,
                                                      final List<String> failed) {
        try {
            DrainCleanerReadinessResponse result = drainCleanerService.checkReadiness(null);
            completed.add(STEP_DRAIN_CLEANER);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to check Drain Cleaner readiness: %s", e.getMessage());
            failed.add(STEP_DRAIN_CLEANER + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.certificates")
    KafkaCertificateResponse gatherCertificates(final String namespace,
                                                 final String clusterName,
                                                 final List<String> completed,
                                                 final List<String> failed) {
        try {
            KafkaCertificateResponse result = certificateService.getCertificates(
                namespace, clusterName, null);
            completed.add(STEP_CERTIFICATES);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather certificate info: %s", e.getMessage());
            failed.add(STEP_CERTIFICATES + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.upgrade.events")
    StrimziEventsResponse gatherEvents(final String namespace,
                                        final String clusterName,
                                        final List<String> completed,
                                        final List<String> failed) {
        try {
            StrimziEventsResponse result = eventsService.getEvents(
                namespace, clusterName, StrimziConstants.KindValues.KAFKA, null);
            completed.add(STEP_EVENTS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather cluster events: %s", e.getMessage());
            failed.add(STEP_EVENTS + ": " + e.getMessage());
            return null;
        }
    }

    // ---- Sampling: triage and analysis ----

    @WithSpan("diagnose.upgrade.investigation")
    @SuppressWarnings("checkstyle:ParameterNumber")
    InvestigationAreas investigateAreas(final Sampling sampling,
                                         final KafkaClusterResponse cluster,
                                         final StrimziOperatorResponse operator,
                                         final List<KafkaNodePoolResponse> nodePools,
                                         final KafkaClusterPodsResponse pods,
                                         final KafkaMetricsResponse replicationMetrics,
                                         final String targetVersion,
                                         final AtomicBoolean cancelled) {
        Map<String, Object> parsed = performTriage(sampling, TRIAGE_SYSTEM_PROMPT,
            buildPhase1Summary(cluster, operator, nodePools, pods, replicationMetrics, targetVersion),
            cancelled);
        InvestigationAreas areas = parsed != null ? parseInvestigationAreas(parsed) : InvestigationAreas.all();
        return areas.withFloor(cluster);
    }

    @WithSpan("diagnose.upgrade.analysis")
    @SuppressWarnings("checkstyle:ParameterNumber")
    String produceAnalysis(final Sampling sampling,
                           final KafkaClusterResponse cluster,
                           final StrimziOperatorResponse operator,
                           final List<KafkaNodePoolResponse> nodePools,
                           final KafkaClusterPodsResponse pods,
                           final KafkaMetricsResponse replicationMetrics,
                           final List<KafkaRebalanceResponse> activeRebalances,
                           final KafkaMetricsResponse performanceMetrics,
                           final KafkaMetricsResponse resourceMetrics,
                           final DrainCleanerReadinessResponse drainCleaner,
                           final KafkaCertificateResponse certificates,
                           final StrimziEventsResponse events,
                           final List<UpgradePreflightFinding> preflight,
                           final String targetVersion,
                           final List<String> unavailableData,
                           final AtomicBoolean cancelled) {
        return performAnalysisMrtr(sampling, ANALYSIS_SYSTEM_PROMPT,
            buildFullSummary(cluster, operator, nodePools, pods, replicationMetrics,
                activeRebalances, performanceMetrics, resourceMetrics,
                drainCleaner, certificates, events, preflight, targetVersion, unavailableData),
            "analysis", cluster.namespace(), cancelled);
    }

    // ---- Helpers ----

    @SuppressWarnings("checkstyle:ParameterNumber")
    private Map<String, Object> buildPhase1Summary(final KafkaClusterResponse cluster,
                                                    final StrimziOperatorResponse operator,
                                                    final List<KafkaNodePoolResponse> nodePools,
                                                    final KafkaClusterPodsResponse pods,
                                                    final KafkaMetricsResponse replicationMetrics,
                                                    final String targetVersion) {
        Map<String, Object> summary = new LinkedHashMap<>();
        if (targetVersion != null) {
            summary.put("target_version", targetVersion);
        }
        summary.put("cluster_readiness", cluster.readiness());
        summary.put("cluster_version", cluster.kafkaVersion());
        if (cluster.kafkaMetadataVersion() != null) {
            summary.put("kafka_metadata_version", cluster.kafkaMetadataVersion());
        }
        if (cluster.brokerReplicas() != null) {
            summary.put("expected_broker_replicas", cluster.brokerReplicas().expected());
            summary.put("ready_broker_replicas", cluster.brokerReplicas().ready());
        }
        if (cluster.controllerReplicas() != null) {
            summary.put("expected_controller_replicas", cluster.controllerReplicas().expected());
            summary.put("ready_controller_replicas", cluster.controllerReplicas().ready());
        }
        if (operator != null) {
            summary.put("operator_status", operator.status());
            summary.put("operator_version", operator.version());
        }
        if (nodePools != null) {
            summary.put("node_pool_count", nodePools.size());
        }
        DiagnosticHelper.putIfNotNull(summary, "pods", pods);
        DiagnosticHelper.putIfNotNull(summary, STEP_REPLICATION_METRICS, replicationMetrics);
        return summary;
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private Map<String, Object> buildFullSummary(final KafkaClusterResponse cluster,
                                                  final StrimziOperatorResponse operator,
                                                  final List<KafkaNodePoolResponse> nodePools,
                                                  final KafkaClusterPodsResponse pods,
                                                  final KafkaMetricsResponse replicationMetrics,
                                                  final List<KafkaRebalanceResponse> activeRebalances,
                                                  final KafkaMetricsResponse performanceMetrics,
                                                  final KafkaMetricsResponse resourceMetrics,
                                                  final DrainCleanerReadinessResponse drainCleaner,
                                                  final KafkaCertificateResponse certificates,
                                                  final StrimziEventsResponse events,
                                                  final List<UpgradePreflightFinding> preflight,
                                                  final String targetVersion,
                                                  final List<String> unavailableData) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (targetVersion != null) {
            data.put("target_version", targetVersion);
        }
        DiagnosticHelper.putIfNotNull(data, STEP_CLUSTER_STATUS, cluster);
        DiagnosticHelper.putIfNotNull(data, STEP_OPERATOR_STATUS, operator);
        DiagnosticHelper.putIfNotNull(data, "node_pools", nodePools);
        DiagnosticHelper.putIfNotNull(data, "pods", pods);
        DiagnosticHelper.putIfNotNull(data, STEP_REPLICATION_METRICS, replicationMetrics);
        if (activeRebalances != null && !activeRebalances.isEmpty()) {
            data.put(STEP_ACTIVE_REBALANCES, activeRebalances);
        }
        DiagnosticHelper.putIfNotNull(data, STEP_PERFORMANCE_METRICS, performanceMetrics);
        DiagnosticHelper.putIfNotNull(data, STEP_RESOURCE_METRICS, resourceMetrics);
        DiagnosticHelper.putIfNotNull(data, STEP_DRAIN_CLEANER, drainCleaner);
        DiagnosticHelper.putIfNotNull(data, STEP_CERTIFICATES, certificates);
        DiagnosticHelper.putIfNotNull(data, STEP_EVENTS, events);
        if (preflight != null && !preflight.isEmpty()) {
            data.put("preflight_findings", preflight);
        }
        if (unavailableData != null && !unavailableData.isEmpty()) {
            data.put("unavailable_data", unavailableData);
        }
        return data;
    }

    private InvestigationAreas parseInvestigationAreas(final Map<String, Object> parsed) {
        return new InvestigationAreas(
            Boolean.TRUE.equals(parsed.get(STEP_PERFORMANCE_METRICS)),
            Boolean.TRUE.equals(parsed.get(STEP_RESOURCE_METRICS)),
            Boolean.TRUE.equals(parsed.get(STEP_DRAIN_CLEANER)),
            Boolean.TRUE.equals(parsed.get(STEP_CERTIFICATES)),
            Boolean.TRUE.equals(parsed.get(STEP_EVENTS))
        );
    }

    /**
     * Flags indicating which Phase 2 investigation areas the LLM recommended.
     *
     * @param performanceMetrics whether to gather performance metrics
     * @param resourceMetrics    whether to gather JVM/resource metrics
     * @param drainCleaner       whether to check Drain Cleaner readiness
     * @param certificates       whether to check certificate expiry
     * @param events             whether to gather Kubernetes events
     */
    record InvestigationAreas(boolean performanceMetrics,
                              boolean resourceMetrics,
                              boolean drainCleaner,
                              boolean certificates,
                              boolean events) {

        /**
         * Returns areas with all flags set to true (fallback when Sampling is unavailable).
         *
         * @return investigation areas with all flags enabled
         */
        static InvestigationAreas all() {
            return new InvestigationAreas(true, true, true, true, true);
        }

        /**
         * Apply the areas that are always investigated, whatever the triage answered.
         *
         * <p>Certificates and Drain Cleaner are cheap, can block a rolling restart, and are not
         * visible in the Phase 1 data, so they are never skipped. Events are also gathered when the
         * cluster is not Ready.</p>
         *
         * @param cluster the cluster status from Phase 1
         * @return the areas with the mandatory ones enabled
         */
        InvestigationAreas withFloor(final KafkaClusterResponse cluster) {
            boolean clusterReady = KubernetesConstants.ResourceStatus.READY.equals(cluster.readiness());
            return new InvestigationAreas(performanceMetrics, resourceMetrics, true, true,
                events || !clusterReady);
        }

        /**
         * Count how many investigation areas are enabled.
         *
         * @return the number of enabled investigation areas
         */
        private int enabledCount() {
            int c = 0;
            if (performanceMetrics) c++;
            if (resourceMetrics) c++;
            if (drainCleaner) c++;
            if (certificates) c++;
            if (events) c++;
            return c;
        }
    }

    // ---- Sampling system prompts ----

    static final String TRIAGE_SYSTEM_PROMPT = """
        You are a Kafka upgrade readiness assistant. \
        Analyze the initial cluster, operator, node pool, and replication findings and decide which \
        additional areas need deeper investigation before upgrading. \
        Return ONLY a JSON object with these boolean fields: \
        performance_metrics, resource_metrics, drain_cleaner, certificates, events. \
        Set true only for areas likely to reveal upgrade blockers. \
        For example, if the cluster is Ready with all replicas up and no replication lag, \
        you may skip performance_metrics and resource_metrics. \
        If the operator is not running or its version is very old, set events to true. \
        certificates and drain_cleaner are always investigated by the server regardless of your answer. \
        If there are active rebalances (New, PendingProposal, ProposalReady, Rebalancing), \
        always note this as a hard blocker — upgrades must not proceed while rebalancing is in progress. \
        Stopped is an aborted rebalance and is NOT a blocker; treat it like Ready.\
        """;

    static final String ANALYSIS_SYSTEM_PROMPT = """
        You are assessing Kafka cluster upgrade readiness. Analyze all gathered diagnostic data \
        and produce a GO/NO-GO/CONDITIONAL upgrade verdict.

        Structure your response as:
        - Verdict: GO / NO-GO / CONDITIONAL
        - Pre-flight checklist (pass/fail for each area checked):
          * Reconciliation state, topic durability, unclean leader election and version path \
(preflight_findings)
          * Cluster status values: Ready, NotReady, Error, Unknown, Paused (blocker), \
Reconciling (Ready condition is stale; conditional)
          * Cluster health
          * Operator readiness
          * Node pool and pod status
          * Replication health (under-replicated partitions, ISR lag, \
min.insync.replicas < replication factor required)
          * Performance headroom: request handler idle > 0.5 (GO), 0.2–0.5 (CONDITIONAL), < 0.2 (NO-GO); \
network processor idle > 0.3 (GO), 0.2–0.3 (CONDITIONAL), < 0.2 (NO-GO)
          * Resource headroom (JVM heap, GC pressure)
          * Drain Cleaner status (if applicable)
          * Active rebalances (hard blocker if New, PendingProposal, ProposalReady, or Rebalancing; \
Stopped and Ready are not blockers)
          * Certificate expiry (days remaining)
          * Recent warning/error events
        - Blocking issues (if any, with severity)
        - Recommendations (prioritized, actionable steps before upgrading)
        - Maintenance window estimate: rolling restart typically takes 3–15+ min per broker \
(production clusters commonly 5–10+ min) depending on partition count and storage speed

        The data may contain preflight_findings computed deterministically by the server: a cluster whose \
        reconciliation is paused (BLOCKER) or behind its spec (WARNING: the Ready condition is stale, \
        re-run once observedGeneration catches up), topics whose min.insync.replicas is not lower than \
        the replication factor, single-replica topics, unclean leader election, and the Kafka version \
        path. Every finding with severity BLOCKER means NO-GO; report every WARNING under \
        recommendations.

        The data may contain unavailable_data: checks the server could not gather or only partly gathered, \
        with the reason. Treat every such area as UNVERIFIED, never as passing; say so in the checklist and \
        do not return GO while an area that matters for a rolling restart (pods, node pools, replication) is unverified.

        Be conservative: flag CONDITIONAL if any area shows degradation, \
        and NO-GO if there are active rebalances (New, PendingProposal, ProposalReady, Rebalancing), \
        under-replicated partitions, min.insync.replicas = replication factor, \
        expired certificates, or the operator is not healthy.\
        """;
}
