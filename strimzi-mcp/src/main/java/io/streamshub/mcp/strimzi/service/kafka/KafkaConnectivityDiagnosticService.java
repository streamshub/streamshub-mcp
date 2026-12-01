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
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.service.BaseDiagnosticService;
import io.streamshub.mcp.common.service.DiagnosticHelper;
import io.streamshub.mcp.common.service.log.LogCollectionService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.NamespaceElicitationHelper;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaBootstrapResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaCertificateResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterLogsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaConnectivityDiagnosticReport;
import io.streamshub.mcp.strimzi.dto.kafkauser.KafkaUserResponse;
import io.streamshub.mcp.strimzi.service.kafkauser.KafkaUserService;
import io.strimzi.api.kafka.model.kafka.listener.GenericKafkaListener;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
/**
 * Orchestrates a multistep connectivity diagnostic workflow for Kafka clusters.
 *
 * <p>Checks listeners, bootstrap addresses, TLS certificates, authentication,
 * pod health, and connection-related logs in a single operation. Optionally uses
 * MCP Sampling for LLM analysis and Elicitation for namespace disambiguation.</p>
 *
 * <p>Individual step failures do not abort the workflow. Failed steps are
 * recorded and the report includes all data that was successfully gathered.
 * A step that returned data with errors on part of it is recorded as degraded.</p>
 */
@ApplicationScoped
public class KafkaConnectivityDiagnosticService extends BaseDiagnosticService {

    private static final Logger LOG = Logger.getLogger(KafkaConnectivityDiagnosticService.class);
    private static final int PHASE1_STEPS = 2;
    private static final int MAX_PHASE2_STEPS = 4;
    private static final List<String> CONNECTIVITY_KEYWORDS = List.of(
        "TLS", "SSL", "handshake", "authentication", "SASL",
        "connection refused", "SocketException", "SSLHandshakeException",
        "SaslAuthenticationException", "listener");

    private static final String STEP_CLUSTER_STATUS = "cluster_status";
    private static final String STEP_BOOTSTRAP_SERVERS = "bootstrap_servers";
    private static final String STEP_CERTIFICATES = "certificates";
    private static final String STEP_POD_HEALTH = "pod_health";
    private static final String STEP_CLUSTER_LOGS = "cluster_logs";
    private static final String STEP_USERS = "users";

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaCertificateService kafkaCertificateService;

    @Inject
    KafkaUserService kafkaUserService;

    @Inject
    LogCollectionService logCollectionService;

    @Override
    protected Logger getLogger() {
        return LOG;
    }

    KafkaConnectivityDiagnosticService() {
    }

    /**
     * Run a multistep connectivity diagnostic workflow for a Kafka cluster.
     *
     * <p>Phase 1 gathers cluster status and bootstrap server addresses.
     * Phase 2 uses Sampling (if supported) to decide which areas need
     * deeper investigation, then gathers certificates, pod health,
     * and/or connection-related logs. Phase 3 uses Sampling to produce
     * a connectivity analysis.</p>
     *
     * @param namespace    optional namespace (elicited if ambiguous)
     * @param clusterName  the Kafka cluster name
     * @param listenerName optional listener to focus on: bootstrap servers, certificates, users and
     *                     logs are narrowed to it, and an unknown name fails with invalid params
     * @param sampling     MCP Sampling for LLM analysis (may be unsupported)
     * @param elicitation  MCP Elicitation for user input (may be unsupported)
     * @param progress     MCP progress tracking
     * @param cancellation MCP cancellation checking
     * @return a consolidated connectivity diagnostic report
     */
    @SuppressWarnings({"checkstyle:ParameterNumber", "checkstyle:NPathComplexity"})
    public KafkaConnectivityDiagnosticReport diagnose(final String namespace,
                                                      final String clusterName,
                                                      final String listenerName,
                                                      final Sampling sampling,
                                                      final Elicitation elicitation,
                                                      final Progress progress,
                                                      final Cancellation cancellation) {
        String ns = InputUtils.normalizeInput(namespace);
        String name = InputUtils.normalizeInput(clusterName);
        String listener = InputUtils.normalizeInput(listenerName);

        ns = DiagnosticHelper.effectiveNamespace(sampling, ns);

        if (name == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        LOG.infof("Starting connectivity diagnostic for cluster=%s (namespace=%s, listener=%s)",
            name, ns != null ? ns : "auto", listener != null ? listener : "all");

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
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps, "Checked Kafka cluster status: " + cluster.readiness());
        DiagnosticHelper.checkCancellation(cancellation);

        String resolvedNs = cluster.namespace();

        // An unknown listener fails fast, before any data is gathered for a listener that does not exist.
        GenericKafkaListener listenerSpec = listener != null
            ? ListenerScope.resolve(kafkaService.findKafkaCluster(resolvedNs, name), listener) : null;

        KafkaBootstrapResponse bootstrapServers = gatherBootstrapServers(
            resolvedNs, name, completed, failed);
        if (listenerSpec != null) {
            bootstrapServers = ListenerScope.bootstrapServers(bootstrapServers, listener);
        }
        DiagnosticHelper.sendProgress(progress, ++stepIndex, maxSteps, bootstrapServers != null ? String.format("Found %d Kafka listeners", bootstrapServers.bootstrapServers() != null ? bootstrapServers.bootstrapServers().size() : 0) : "Failed to gather bootstrap servers");
        DiagnosticHelper.checkCancellation(cancellation);

        // === Phase 2: Deep investigation ===
        InvestigationAreas areas = decideInvestigationAreas(
            sampling, cluster, bootstrapServers, cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        int totalSteps = PHASE1_STEPS + areas.enabledCount();

        KafkaCertificateResponse certificates = null;
        if (areas.certificates) {
            certificates = gatherCertificates(
                resolvedNs, name, listener, completed, degraded, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps, certificates != null ? "Checked TLS certificates and authentication" : "Failed to check certificates");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        KafkaClusterPodsResponse pods = null;
        if (areas.pods) {
            pods = gatherClusterPods(
                resolvedNs, name, completed, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps, pods != null ? "Checked Kafka pod health" : "Failed to check pod health");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        KafkaClusterLogsResponse clusterLogs = null;
        if (areas.clusterLogs) {
            clusterLogs = gatherConnectivityLogs(
                resolvedNs, name, listenerSpec, completed, degraded, failed);
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps, clusterLogs != null ? "Collected connectivity-related logs" : "Failed to collect connectivity logs");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        List<KafkaUserResponse> users = null;
        if (areas.users) {
            users = gatherUsers(resolvedNs, name, completed, failed);
            if (listenerSpec != null) {
                users = ListenerScope.users(users, listenerSpec);
            }
            DiagnosticHelper.sendProgress(progress, ++stepIndex, totalSteps, users != null ? String.format("Found %d KafkaUsers for cluster", users.size()) : "Failed to gather KafkaUsers");
            DiagnosticHelper.checkCancellation(cancellation);
        }

        // === Phase 3: Final analysis ===
        String analysis = produceAnalysis(sampling, cluster, bootstrapServers,
            certificates, pods, clusterLogs, users, listener, degraded, cancelled);
        DiagnosticHelper.checkAsyncCancellation(cancelled);

        return KafkaConnectivityDiagnosticReport.of(cluster, listener, bootstrapServers,
            certificates, pods, clusterLogs, users, analysis,
            completed, degraded, failed);
    }

    // ---- Phase 1: Initial data gathering ----

    @WithSpan("diagnose.connectivity.status")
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
                    e, elicitation, "checked for connectivity", "namespace");
                return gatherClusterStatus(resolved, clusterName, null,
                    completed);
            }
            throw e;
        }
    }

    @WithSpan("diagnose.connectivity.bootstrap")
    KafkaBootstrapResponse gatherBootstrapServers(final String namespace,
                                                  final String clusterName,
                                                  final List<String> completed,
                                                  final List<String> failed) {
        try {
            KafkaBootstrapResponse result = kafkaService.getBootstrapServers(namespace, clusterName);
            completed.add(STEP_BOOTSTRAP_SERVERS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka bootstrap servers: %s", e.getMessage());
            failed.add(STEP_BOOTSTRAP_SERVERS + ": " + e.getMessage());
            return null;
        }
    }

    // ---- Phase 2: Deep investigation ----

    @WithSpan("diagnose.connectivity.certificates")
    KafkaCertificateResponse gatherCertificates(final String namespace,
                                                final String clusterName,
                                                final String listenerName,
                                                final List<String> completed,
                                                final List<String> degraded,
                                                final List<String> failed) {
        try {
            KafkaCertificateResponse result = kafkaCertificateService.getCertificates(
                namespace, clusterName, listenerName);
            if (result.errors() != null && !result.errors().isEmpty()) {
                // Some certificate Secrets could not be read (often a 403): the step has gaps.
                degraded.add(String.format("%s: %d certificate Secret(s) could not be read, see certificates.errors",
                    STEP_CERTIFICATES, result.errors().size()));
            } else {
                completed.add(STEP_CERTIFICATES);
            }
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka TLS certificates: %s", e.getMessage());
            failed.add(STEP_CERTIFICATES + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.connectivity.pods")
    KafkaClusterPodsResponse gatherClusterPods(final String namespace,
                                               final String clusterName,
                                               final List<String> completed,
                                               final List<String> failed) {
        try {
            KafkaClusterPodsResponse result = kafkaService.getClusterPods(namespace, clusterName);
            completed.add(STEP_POD_HEALTH);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka pod health: %s", e.getMessage());
            failed.add(STEP_POD_HEALTH + ": " + e.getMessage());
            return null;
        }
    }

    @WithSpan("diagnose.connectivity.logs")
    KafkaClusterLogsResponse gatherConnectivityLogs(final String namespace,
                                                    final String clusterName,
                                                    final GenericKafkaListener listener,
                                                    final List<String> completed,
                                                    final List<String> degraded,
                                                    final List<String> failed) {
        try {
            LogCollectionParams.Builder builder = LogCollectionParams.builder(defaultTailLines)
                .keywords(CONNECTIVITY_KEYWORDS);
            // The listener filter spans words (TLS-9093), so a provider that matches filters against
            // single words (OpenSearch) would return no lines at all: collect keyword-only logs there.
            boolean narrowToListener = listener != null && logCollectionService.matchesFilterOnWholeLines();
            if (narrowToListener) {
                // Lines must name the listener (or its port) and contain a connectivity keyword.
                builder.filter(ListenerScope.logFilter(listener));
            }
            LogCollectionParams params = builder.build();
            KafkaClusterLogsResponse result = kafkaService.getClusterLogs(
                namespace, clusterName, params);
            if (listener != null && !narrowToListener) {
                degraded.add(String.format("%s: not narrowed to listener '%s', the log provider matches filters"
                    + " against single words and cannot apply the listener filter", STEP_CLUSTER_LOGS,
                    listener.getName()));
            } else {
                completed.add(STEP_CLUSTER_LOGS);
            }
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather Kafka connectivity logs: %s", e.getMessage());
            failed.add(STEP_CLUSTER_LOGS + ": " + e.getMessage());
            return null;
        }
    }

    private List<KafkaUserResponse> gatherUsers(final String namespace,
                                                    final String clusterName,
                                                    final List<String> completed,
                                                    final List<String> failed) {
        try {
            List<KafkaUserResponse> result = kafkaUserService.listUsers(namespace, clusterName);
            completed.add(STEP_USERS);
            return result;
        } catch (Exception e) {
            LOG.warnf("Failed to gather KafkaUsers: %s", e.getMessage());
            failed.add(STEP_USERS + ": " + e.getMessage());
            return null;
        }
    }

    // ---- Sampling: triage and analysis ----

    @WithSpan("diagnose.connectivity.triage")
    InvestigationAreas decideInvestigationAreas(final Sampling sampling,
                                                final KafkaClusterResponse cluster,
                                                final KafkaBootstrapResponse bootstrapServers,
                                                final AtomicBoolean cancelled) {
        Map<String, Object> parsed = performTriage(sampling, TRIAGE_SYSTEM_PROMPT,
            buildPhase1Summary(cluster, bootstrapServers), cancelled);
        return parsed != null ? parseInvestigationAreas(parsed) : InvestigationAreas.all();
    }

    @WithSpan("diagnose.connectivity.analysis")
    @SuppressWarnings("checkstyle:ParameterNumber")
    String produceAnalysis(final Sampling sampling,
                                   final KafkaClusterResponse cluster,
                                   final KafkaBootstrapResponse bootstrapServers,
                                   final KafkaCertificateResponse certificates,
                                   final KafkaClusterPodsResponse pods,
                                   final KafkaClusterLogsResponse clusterLogs,
                                   final List<KafkaUserResponse> users,
                                   final String listenerName,
                                   final List<String> degraded,
                                   final AtomicBoolean cancelled) {
        return performAnalysisMrtr(sampling, ANALYSIS_SYSTEM_PROMPT,
            buildFullSummary(cluster, bootstrapServers, certificates, pods, clusterLogs, users, listenerName,
                degraded),
            "analysis", cluster.namespace(), cancelled);
    }

    // ---- Helpers ----

    private Map<String, Object> buildPhase1Summary(final KafkaClusterResponse cluster,
                                                   final KafkaBootstrapResponse bootstrapServers) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("cluster_readiness", cluster.readiness());
        if (bootstrapServers != null) {
            summary.put(STEP_BOOTSTRAP_SERVERS, bootstrapServers);
        }
        return summary;
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    Map<String, Object> buildFullSummary(final KafkaClusterResponse cluster,
                                         final KafkaBootstrapResponse bootstrapServers,
                                         final KafkaCertificateResponse certificates,
                                         final KafkaClusterPodsResponse pods,
                                         final KafkaClusterLogsResponse clusterLogs,
                                         final List<KafkaUserResponse> users,
                                         final String listenerName,
                                         final List<String> degraded) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (listenerName != null) {
            data.put("listener_filter", listenerName);
        }
        // Tells the analysis which data is incomplete, for example cluster logs that could not be
        // narrowed to the listener, so it does not blame the listener for another listener's errors.
        if (degraded != null && !degraded.isEmpty()) {
            data.put("steps_degraded", List.copyOf(degraded));
        }
        DiagnosticHelper.putIfNotNull(data, STEP_CLUSTER_STATUS, cluster);
        DiagnosticHelper.putIfNotNull(data, STEP_BOOTSTRAP_SERVERS, bootstrapServers);
        DiagnosticHelper.putIfNotNull(data, STEP_CERTIFICATES, certificates);
        DiagnosticHelper.putIfNotNull(data, STEP_POD_HEALTH, pods);
        DiagnosticHelper.putIfNotNull(data, STEP_CLUSTER_LOGS, clusterLogs);
        DiagnosticHelper.putIfNotNull(data, STEP_USERS, users);
        return data;
    }

    private InvestigationAreas parseInvestigationAreas(final Map<String, Object> parsed) {
        return new InvestigationAreas(
            Boolean.TRUE.equals(parsed.get(STEP_CERTIFICATES)),
            Boolean.TRUE.equals(parsed.get(STEP_POD_HEALTH)),
            Boolean.TRUE.equals(parsed.get(STEP_CLUSTER_LOGS)),
            Boolean.TRUE.equals(parsed.getOrDefault(STEP_USERS, Boolean.TRUE))
        );
    }

    /**
     * Flags indicating which investigation areas the LLM recommended.
     *
     * @param certificates whether to gather TLS certificates and authentication
     * @param pods         whether to gather pod health
     * @param clusterLogs  whether to gather connection-related logs
     * @param users        whether to gather KafkaUser authentication and ACLs
     */
    record InvestigationAreas(boolean certificates, boolean pods, boolean clusterLogs, boolean users) {

        /**
         * Returns areas with all flags set to true (fallback when Sampling is unavailable).
         *
         * @return investigation areas with all flags enabled
         */
        static InvestigationAreas all() {
            return new InvestigationAreas(true, true, true, true);
        }

        /**
         * Count how many investigation areas are enabled.
         * Used to calculate the total number of diagnostic steps for progress reporting.
         *
         * @return the number of enabled investigation areas
         */
        private int enabledCount() {
            int c = 0;
            if (certificates) c++;
            if (pods) c++;
            if (clusterLogs) c++;
            if (users) c++;
            return c;
        }
    }

    // ---- Sampling system prompts ----

    static final String TRIAGE_SYSTEM_PROMPT = """
        You are a Kafka connectivity diagnostics assistant. \
        Analyze the cluster status and listener configuration to decide which areas \
        need deeper investigation. \
        Return ONLY a JSON object with these boolean fields: \
        certificates, pod_health, cluster_logs, users. \
        Set true only for areas likely to reveal connectivity issues. \
        For example, if listeners use TLS, set certificates to true. \
        If the cluster is NotReady, set pod_health to true. \
        If listeners look correct but connectivity fails, set cluster_logs to true. \
        If listeners have authentication configured, set users to true \
        to check KafkaUser ACLs and auth type matching.\
        """;

    static final String ANALYSIS_SYSTEM_PROMPT = """
        You are troubleshooting Kafka cluster connectivity. Analyze all gathered data \
        and produce a concise connectivity analysis.
        
        For each listener, determine:
        - Connection protocol (PLAINTEXT, SSL, SASL_PLAINTEXT, SASL_SSL)
        - Whether the listener is accessible based on type (internal, route, loadbalancer, nodeport, ingress)
        - Any blocking issues (expired certs, auth misconfiguration, pods not ready)
        
        Common connectivity issues:
        1. TLS certificate expired or about to expire (< 30 days)
        2. Authentication type mismatch (client uses wrong auth method)
        3. Listener type mismatch (client tries internal address from outside cluster)
        4. Broker pods not ready (clients cannot connect regardless of config)
        5. Port conflicts or listener binding failures
        6. SSL/TLS handshake failures (wrong truststore, protocol mismatch)
        
        Structure your response as:
        - Issue summary (what is preventing connectivity, or "no issues found")
        - Affected listeners (which listeners have problems)
        - Root cause (most likely cause)
        - Recommendations (specific steps to fix, with example client properties)
        - Example client configuration for working listener(s)\
        """;
}
