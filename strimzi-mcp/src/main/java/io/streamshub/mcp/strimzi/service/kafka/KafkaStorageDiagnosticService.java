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
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.VolumeUsageResponse;
import io.streamshub.mcp.common.service.BaseDiagnosticService;
import io.streamshub.mcp.common.service.DiagnosticHelper;
import io.streamshub.mcp.common.service.metrics.VolumeUsageService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.NamespaceElicitationHelper;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.config.metrics.KafkaMetricCategories;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcInfo;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaStorageDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaMetricsResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziEventsResponse;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.metrics.KafkaMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates a multi-step storage diagnostic workflow for a Kafka cluster.
 *
 * <p>Phase 1 gathers cluster status, declared node pool storage layout, PVC status/capacity,
 * and pod health. Phase 2 gathers storage metrics (log size per broker), the PVCs' disk usage against
 * their capacity (kubelet volume stats, Prometheus provider only), and Kubernetes events.
 * Phase 3 uses Sampling for root cause analysis.</p>
 */
@ApplicationScoped
public class KafkaStorageDiagnosticService extends BaseDiagnosticService {

    private static final Logger LOG = Logger.getLogger(KafkaStorageDiagnosticService.class);

    private static final int PHASE1_STEPS = 4;
    private static final int MAX_PHASE2_STEPS = 3;

    private static final String STEP_CLUSTER_STATUS = "cluster_status";
    private static final String STEP_NODE_POOLS = "node_pools";
    private static final String STEP_PVCS = "pvcs";
    private static final String STEP_PODS = "pods";
    private static final String STEP_METRICS = "storage_metrics";
    private static final String STEP_VOLUME_USAGE = "volume_usage";
    private static final String STEP_EVENTS = "events";
    static final String TRUNCATED_SUM_REASON =
        "truncated at mcp.metrics.max-samples, the per-broker sum is partial";

    private static final String SYSTEM_PROMPT = """
        You are a storage diagnostic expert for Apache Kafka on Kubernetes managed by Strimzi.
        Analyze the gathered storage information (PVCs, capacity, volume expansion capability,
        node pool storage specs, pod health, disk metrics, volume usage, and Kubernetes events) to determine:
        1. PVC binding issues (stuck Pending, missing StorageClass, provisioner failure).
        2. Storage capacity pressure or approaching disk exhaustion. volume_usage gives each PVC's
           used bytes, capacity and usage_percent: above 80% is a warning, above 90% is critical.
           storage_metrics gives kafka_log_log_size summed per broker (log data on disk, across all
           of the broker's log dirs); when volume_usage has no volumes, compare that total with the
           total capacity of that broker's PVCs (with JBOD a broker has several). With JBOD that
           only gives the average fill across the broker's volumes: one volume can be full while the
           total looks fine, and only volume_usage shows each volume.
        3. Volume expansion capability (whether allowVolumeExpansion is true).
        4. Storage layout mismatch between NodePool storage declarations and actual PVCs.
        Provide a concise diagnosis and actionable remediation steps.
        """;

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaNodePoolService nodePoolService;

    @Inject
    KafkaMetricsService metricsService;

    @Inject
    VolumeUsageService volumeUsageService;

    @Inject
    StrimziEventsService eventsService;

    @Override
    protected Logger getLogger() {
        return LOG;
    }

    KafkaStorageDiagnosticService() {
    }

    /**
     * Run a multi-step storage diagnostic workflow for a Kafka cluster.
     *
     * @param namespace    optional namespace
     * @param clusterName  the Kafka cluster name
     * @param symptom      optional symptom description
     * @param sinceMinutes optional time window for events/metrics
     * @param sampling     MCP Sampling
     * @param elicitation  MCP Elicitation
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return the diagnostic report
     */
    @SuppressWarnings({"checkstyle:ParameterNumber", "checkstyle:NPathComplexity"})
    public KafkaStorageDiagnosticReport diagnose(final String namespace,
                                                 final String clusterName,
                                                 final String symptom,
                                                 final Integer sinceMinutes,
                                                 final Sampling sampling,
                                                 final Elicitation elicitation,
                                                 final Progress progress,
                                                 final Cancellation cancellation) {
        String ns = InputUtils.normalizeInput(namespace);
        ns = DiagnosticHelper.effectiveNamespace(sampling, ns);
        String name = InputUtils.normalizeInput(clusterName);

        if (name == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        LOG.infof("Starting storage diagnostic for cluster=%s (namespace=%s, symptom=%s)",
            name, ns != null ? ns : "auto", symptom);

        AtomicBoolean cancelled = new AtomicBoolean(false);
        DiagnosticHelper.registerCancellationCallback(cancellation, cancelled);

        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        int stepIndex = 0;
        int maxSteps = PHASE1_STEPS + MAX_PHASE2_STEPS;

        // Phase 1: Cluster Status
        KafkaClusterResponse cluster = gatherClusterStatus(ns, name, elicitation, completed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Checked Kafka cluster status: " + cluster.readiness());
        DiagnosticHelper.checkCancellation(cancellation);

        String resolvedNs = cluster.namespace();

        // Phase 1: Node Pools
        List<KafkaNodePoolResponse> nodePools = gatherNodePools(resolvedNs, name, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            String.format("Found %d KafkaNodePools", nodePools.size()));
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 1: PVCs
        KafkaPvcResponse pvcs = gatherPvcs(resolvedNs, name, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            String.format("Found %d PersistentVolumeClaims", pvcs != null ? pvcs.pvcs().size() : 0));
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 1: Pods
        KafkaClusterPodsResponse pods = gatherPods(resolvedNs, name, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Checked Kafka cluster pods");
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 2: Metrics
        KafkaMetricsResponse storageMetrics = gatherStorageMetrics(resolvedNs, name, sinceMinutes,
            completed, degraded, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Collected Kafka storage metrics");
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 2: Volume usage against capacity
        // Without the PVC list there is nothing to look up, which must not read as "the cluster has no PVCs".
        boolean pvcsFailed = failed.stream().anyMatch(f -> f.startsWith(STEP_PVCS + ":"));
        VolumeUsageResponse volumeUsage = pvcsFailed
            ? skipVolumeUsage(failed)
            : gatherVolumeUsage(resolvedNs, pvcs, completed, degraded, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            volumeUsage != null ? volumeUsage.message() : "Failed to check volume usage");
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 2: Events
        StrimziEventsResponse events = gatherEvents(resolvedNs, name, sinceMinutes, completed, failed);
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps,
            "Collected Kafka storage events");
        DiagnosticHelper.checkCancellation(cancellation);

        // Phase 3: Analysis
        String analysis = null;
        if (sampling != null && sampling.isSupported()) {
            Map<String, Object> fullData = new LinkedHashMap<>();
            DiagnosticHelper.putIfNotNull(fullData, "cluster", cluster);
            DiagnosticHelper.putIfNotNull(fullData, "node_pools", nodePools);
            DiagnosticHelper.putIfNotNull(fullData, "pvcs", pvcs);
            DiagnosticHelper.putIfNotNull(fullData, "pods", pods);
            DiagnosticHelper.putIfNotNull(fullData, "storage_metrics", storageMetrics);
            DiagnosticHelper.putIfNotNull(fullData, STEP_VOLUME_USAGE, volumeUsage);
            DiagnosticHelper.putIfNotNull(fullData, "events", events);
            if (symptom != null) {
                fullData.put("symptom", symptom);
            }

            analysis = performAnalysisMrtr(
                sampling, SYSTEM_PROMPT, fullData,
                "diagnose_kafka_storage", resolvedNs, cancelled);
        }

        return KafkaStorageDiagnosticReport.of(
            cluster,
            nodePools,
            pvcs,
            pods,
            storageMetrics,
            volumeUsage,
            events,
            analysis,
            completed,
            degraded,
            failed);
    }

    private KafkaClusterResponse gatherClusterStatus(final String ns,
                                                     final String name,
                                                     final Elicitation elicitation,
                                                     final List<String> completed) {
        try {
            KafkaClusterResponse cluster = kafkaService.getCluster(ns, name);
            completed.add(STEP_CLUSTER_STATUS);
            return cluster;
        } catch (McpException e) {
            if (NamespaceElicitationHelper.isMultipleNamespacesError(e)
                    && elicitation != null && elicitation.isFormModeSupported()) {
                String chosenNs = NamespaceElicitationHelper.elicitNamespaceMrtr(
                    e, elicitation, "diagnosed", "namespace");
                return gatherClusterStatus(chosenNs, name, null, completed);
            }
            throw e;
        }
    }

    @WithSpan("diagnose.storage.nodepools")
    List<KafkaNodePoolResponse> gatherNodePools(final String ns,
                                                final String name,
                                                final List<String> completed,
                                                final List<String> failed) {
        try {
            List<KafkaNodePoolResponse> result = nodePoolService.listNodePools(ns, name);
            completed.add(STEP_NODE_POOLS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather node pools for cluster %s in ns %s: %s", name, ns, e.getMessage());
            failed.add(STEP_NODE_POOLS + ": " + e.getMessage());
            return List.of();
        }
    }

    @WithSpan("diagnose.storage.pvcs")
    KafkaPvcResponse gatherPvcs(final String ns,
                                final String name,
                                final List<String> completed,
                                final List<String> failed) {
        try {
            KafkaPvcResponse result = kafkaService.getClusterPvcs(ns, name);
            completed.add(STEP_PVCS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather PVCs for cluster %s in ns %s: %s", name, ns, e.getMessage());
            failed.add(STEP_PVCS + ": " + e.getMessage());
            return KafkaPvcResponse.of(name, ns, List.of());
        }
    }

    @WithSpan("diagnose.storage.pods")
    KafkaClusterPodsResponse gatherPods(final String ns,
                                        final String name,
                                        final List<String> completed,
                                        final List<String> failed) {
        try {
            KafkaClusterPodsResponse result = kafkaService.getClusterPods(ns, name);
            completed.add(STEP_PODS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather pods for cluster %s in ns %s: %s", name, ns, e.getMessage());
            failed.add(STEP_PODS + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.storage.metrics")
    KafkaMetricsResponse gatherStorageMetrics(final String ns,
                                              final String name,
                                              final Integer sinceMinutes,
                                              final List<String> completed,
                                              final List<String> degraded,
                                              final List<String> failed) {
        try {
            // Per broker: the log size is summed over the broker's partitions. The PARTITION default
            // returns one series per topic partition, hundreds on a real cluster.
            KafkaMetricsResponse result = metricsService.getKafkaMetrics(
                ns, name, KafkaMetricCategories.STORAGE, null, sinceMinutes, null, null, null,
                AggregationLevel.BROKER.name(), null);
            if (result != null && Boolean.TRUE.equals(result.truncated())) {
                // The per-broker sum is computed from the samples that fit under the cap, so it is too low.
                degraded.add(STEP_METRICS + ": " + TRUNCATED_SUM_REASON);
            } else {
                completed.add(STEP_METRICS);
            }
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather storage metrics for cluster %s in ns %s: %s", name, ns, e.getMessage());
            failed.add(STEP_METRICS + ": " + e.getMessage());
            return null;
        }
    }

    private static VolumeUsageResponse skipVolumeUsage(final List<String> failed) {
        failed.add(STEP_VOLUME_USAGE + ": PVC list unavailable, see the " + STEP_PVCS + " step");
        return null;
    }

    @WithSpan("diagnose.storage.volume_usage")
    VolumeUsageResponse gatherVolumeUsage(final String ns,
                                          final KafkaPvcResponse pvcs,
                                          final List<String> completed,
                                          final List<String> degraded,
                                          final List<String> failed) {
        try {
            List<String> pvcNames = pvcs != null && pvcs.pvcs() != null
                ? pvcs.pvcs().stream().map(KafkaPvcInfo::name).toList() : List.of();
            VolumeUsageResponse result = volumeUsageService.getVolumeUsage(ns, pvcNames);
            if (result.hasMissingPvcs()) {
                // No stats for some or all PVCs (for example under pod scraping): the step has gaps.
                degraded.add(String.format("%s: no volume stats for %d of %d PVCs, see volume_usage.message",
                    STEP_VOLUME_USAGE, result.missingPvcs().size(), pvcNames.size()));
            } else {
                completed.add(STEP_VOLUME_USAGE);
            }
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather volume usage in ns %s: %s", ns, e.getMessage());
            failed.add(STEP_VOLUME_USAGE + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.storage.events")
    StrimziEventsResponse gatherEvents(final String ns,
                                       final String name,
                                       final Integer sinceMinutes,
                                       final List<String> completed,
                                       final List<String> failed) {
        try {
            StrimziEventsResponse result = eventsService.getEvents(
                ns, name, StrimziConstants.KindValues.KAFKA, sinceMinutes);
            completed.add(STEP_EVENTS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather storage events for cluster %s in ns %s: %s", name, ns, e.getMessage());
            failed.add(STEP_EVENTS + ": " + e.getMessage());
            return null;
        }
    }
}
