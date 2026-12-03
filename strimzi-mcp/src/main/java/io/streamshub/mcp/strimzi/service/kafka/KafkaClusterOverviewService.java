/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.fabric8.kubernetes.client.CustomResource;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.util.ExceptionUtils;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.strimzi.dto.draincleaner.DrainCleanerResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.BridgeSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.ClusterSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.ConnectSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.DrainCleanerSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.MirrorMakerSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.NodePoolSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.RebalanceSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterOverviewResponse.ResourceCount;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeResponse;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorResponse;
import io.streamshub.mcp.strimzi.service.draincleaner.DrainCleanerService;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectorService;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2Service;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.streamshub.mcp.strimzi.util.ReconciliationStatus;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.Status;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.user.KafkaUser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
/**
 * Service that builds a full overview of a Kafka cluster and all related resources.
 *
 * <p>Aggregates data from existing domain services to produce a dependency graph showing
 * the operator, node pools, topics, users, rebalances, and connected
 * KafkaConnect/Bridge resources. Each sub-query is independently resilient —
 * a failure in one area does not prevent the rest from being gathered.</p>
 *
 * <p>Reuses existing services (KafkaConnectService, KafkaBridgeService, etc.)
 * to avoid duplicating readiness detection and status extraction logic.</p>
 */
@ApplicationScoped
public class KafkaClusterOverviewService {

    private static final Logger LOG = Logger.getLogger(KafkaClusterOverviewService.class);

    @Inject
    KubernetesResourceService k8sService;

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaNodePoolService nodePoolService;

    @Inject
    StrimziOperatorService operatorService;

    @Inject
    KafkaRebalanceService rebalanceService;

    @Inject
    KafkaConnectService connectService;

    @Inject
    KafkaConnectorService connectorService;

    @Inject
    KafkaBridgeService bridgeService;

    @Inject
    KafkaMirrorMaker2Service mirrorMakerService;

    @Inject
    DrainCleanerService drainCleanerService;

    KafkaClusterOverviewService() {
    }

    /**
     * Build a full overview of a Kafka cluster and all related resources.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the Kafka cluster name
     * @return the cluster overview response
     */
    public KafkaClusterOverviewResponse getOverview(final String namespace, final String clusterName) {
        String ns = InputUtils.normalizeInput(namespace);
        String name = InputUtils.normalizeInput(clusterName);

        if (name == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }
        InputUtils.validateK8sName(name, "cluster name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Building overview for cluster=%s (namespace=%s)", name, ns != null ? ns : "auto");

        KafkaClusterResponse cluster = kafkaService.getCluster(ns, name);
        String resolvedNs = cluster.namespace();

        BootstrapMatcher matcher = BootstrapMatcher.forCluster(cluster);

        List<String> warnings = new ArrayList<>();
        if (cluster.warnings() != null) {
            cluster.warnings().forEach(w -> warnings.add("cluster: " + w));
        }
        return new KafkaClusterOverviewResponse(
            buildClusterSummary(cluster),
            gatherOperator(null, warnings),
            gatherNodePools(resolvedNs, name, warnings),
            countTopics(resolvedNs, name, warnings),
            countUsers(resolvedNs, name, warnings),
            gatherRebalances(resolvedNs, name, warnings),
            findConnectedConnects(null, matcher, warnings),
            findConnectedMirrorMakers(null, matcher, warnings),
            findConnectedBridges(null, matcher, warnings),
            gatherDrainCleaner(warnings),
            warnings,
            Instant.now());
    }

    private ClusterSummary buildClusterSummary(final KafkaClusterResponse cluster) {
        Integer expectedBrokers = cluster.brokerReplicas() != null ? cluster.brokerReplicas().expected() : null;
        Integer readyBrokers = cluster.brokerReplicas() != null ? cluster.brokerReplicas().ready() : null;
        Integer expectedControllers = cluster.controllerReplicas() != null
            ? cluster.controllerReplicas().expected() : null;
        Integer readyControllers = cluster.controllerReplicas() != null
            ? cluster.controllerReplicas().ready() : null;
        return new ClusterSummary(cluster.name(), cluster.namespace(),
            cluster.kafkaVersion(), cluster.readiness(),
            expectedBrokers, readyBrokers, expectedControllers, readyControllers);
    }

    private KafkaClusterOverviewResponse.OperatorSummary gatherOperator(final String namespace,
                                                                                   final List<String> warnings) {
        try {
            List<StrimziOperatorResponse> operators = operatorService.listOperators(namespace);
            if (operators.isEmpty()) {
                return null;
            }
            StrimziOperatorResponse op = operators.getFirst();
            return new KafkaClusterOverviewResponse.OperatorSummary(
                op.name(), op.namespace(), op.version(), op.status());
        } catch (Exception e) {
            LOG.warnf("Could not gather operator info: %s", e.getMessage());
            warnings.add(warning("operator", e));
            return null;
        }
    }

    private List<NodePoolSummary> gatherNodePools(final String namespace, final String clusterName,
                                                  final List<String> warnings) {
        try {
            List<KafkaNodePoolResponse> pools = nodePoolService.listNodePools(namespace, clusterName);
            if (pools == null || pools.isEmpty()) {
                return List.of();
            }
            return pools.stream()
                .map(p -> new NodePoolSummary(p.name(), p.roles(), p.replicas(), null, null))
                .toList();
        } catch (Exception e) {
            LOG.warnf("Could not gather node pools: %s", e.getMessage());
            warnings.add(warning("node_pools", e));
            return null;
        }
    }

    private ResourceCount countTopics(final String namespace, final String clusterName,
                                     final List<String> warnings) {
        try {
            List<KafkaTopic> topics = k8sService.queryResourcesByLabel(
                KafkaTopic.class, namespace, ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName);
            int ready = (int) topics.stream().filter(t -> isReady(t)).count();
            return ResourceCount.of(topics.size(), ready, topics.size() - ready);
        } catch (Exception e) {
            LOG.warnf("Could not count topics: %s", e.getMessage());
            warnings.add(warning("topics", e));
            return null;
        }
    }

    private ResourceCount countUsers(final String namespace, final String clusterName,
                                    final List<String> warnings) {
        try {
            List<KafkaUser> users = k8sService.queryResourcesByLabel(
                KafkaUser.class, namespace, ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName);
            int ready = (int) users.stream().filter(u -> isReady(u)).count();
            return ResourceCount.of(users.size(), ready, users.size() - ready);
        } catch (Exception e) {
            LOG.warnf("Could not count users: %s", e.getMessage());
            warnings.add(warning("users", e));
            return null;
        }
    }

    private RebalanceSummary gatherRebalances(final String namespace, final String clusterName,
                                              final List<String> warnings) {
        try {
            List<KafkaRebalanceResponse> rebalances = rebalanceService.listRebalances(
                namespace, clusterName);
            if (rebalances.isEmpty()) {
                return new RebalanceSummary(0, 0, null);
            }
            Map<String, Integer> states = new LinkedHashMap<>();
            int active = 0;
            for (KafkaRebalanceResponse r : rebalances) {
                states.merge(r.state(), 1, Integer::sum);
                if (KafkaRebalanceService.isActiveRebalanceState(r.state())) {
                    active++;
                }
            }
            return new RebalanceSummary(rebalances.size(), active, states);
        } catch (Exception e) {
            LOG.warnf("Could not gather rebalances: %s", e.getMessage());
            warnings.add(warning("rebalances", e));
            return null;
        }
    }

    private List<ConnectSummary> findConnectedConnects(final String namespace,
                                                       final BootstrapMatcher matcher,
                                                       final List<String> warnings) {
        try {
            List<KafkaConnectResponse> allConnects = connectService.listConnects(namespace);
            return allConnects.stream()
                .filter(c -> matcher.matches(c.namespace(), c.bootstrapServers()))
                .map(c -> {
                    Integer connectorCount = countConnectors(c.namespace(), c.name(), warnings);
                    Integer replicas = c.replicas() != null ? c.replicas().expected() : null;
                    return new ConnectSummary(c.name(), c.namespace(),
                        c.readiness(), replicas, connectorCount);
                })
                .toList();
        } catch (Exception e) {
            LOG.warnf("Could not find connected KafkaConnect clusters: %s", e.getMessage());
            warnings.add(warning("kafka_connects", e));
            return null;
        }
    }

    private List<MirrorMakerSummary> findConnectedMirrorMakers(final String namespace,
                                                               final BootstrapMatcher matcher,
                                                       final List<String> warnings) {
        try {
            List<KafkaMirrorMaker2Response> allMm2 = mirrorMakerService.listMirrorMakers(namespace);
            return allMm2.stream()
                .filter(matcher::matches)
                .map(m -> {
                    Integer replicas = m.replicas() != null ? m.replicas().expected() : null;
                    int mirrorCount = m.sourceClusterAliases() != null
                        ? m.sourceClusterAliases().size() : 0;
                    return new MirrorMakerSummary(m.name(), m.namespace(),
                        m.readiness(), replicas, mirrorCount);
                })
                .toList();
        } catch (Exception e) {
            LOG.warnf("Could not find connected KafkaMirrorMaker2 instances: %s", e.getMessage());
            warnings.add(warning("kafka_mirror_makers", e));
            return null;
        }
    }

    private List<BridgeSummary> findConnectedBridges(final String namespace,
                                                     final BootstrapMatcher matcher,
                                                       final List<String> warnings) {
        try {
            List<KafkaBridgeResponse> allBridges = bridgeService.listBridges(namespace);
            return allBridges.stream()
                .filter(b -> matcher.matches(b.namespace(), b.bootstrapServers()))
                .map(b -> {
                    Integer replicas = b.replicas() != null ? b.replicas().expected() : null;
                    return new BridgeSummary(b.name(), b.namespace(), b.readiness(), replicas);
                })
                .toList();
        } catch (Exception e) {
            LOG.warnf("Could not find connected KafkaBridge instances: %s", e.getMessage());
            warnings.add(warning("kafka_bridges", e));
            return null;
        }
    }

    private DrainCleanerSummary gatherDrainCleaner(final List<String> warnings) {
        try {
            List<DrainCleanerResponse> drainCleaners = drainCleanerService.listDrainCleaners(null);
            if (drainCleaners.isEmpty()) {
                return null;
            }
            DrainCleanerResponse dc = drainCleaners.getFirst();
            String readiness = dc.ready() ? KubernetesConstants.ResourceStatus.READY
                : KubernetesConstants.ResourceStatus.NOT_READY;
            return new DrainCleanerSummary(dc.name(), dc.namespace(), readiness, dc.replicas());
        } catch (Exception e) {
            LOG.warnf("Could not check Drain Cleaner: %s", e.getMessage());
            warnings.add(warning("drain_cleaner", e));
            return null;
        }
    }

    // ---- Helpers ----

    private Integer countConnectors(final String namespace, final String connectClusterName,
                                    final List<String> warnings) {
        try {
            return connectorService.listConnectors(namespace, connectClusterName).size();
        } catch (Exception e) {
            LOG.warnf("Could not count connectors for %s: %s", connectClusterName, e.getMessage());
            warnings.add(warning("kafka_connectors(" + connectClusterName + ")", e));
            return null;
        }
    }

    /**
     * Builds a {@code "section: lookup failed: reason"} warning. The reason is the message of the first
     * {@link KubernetesQueryException} in the cause chain (for example {@code Failed to query Deployment
     * by app=strimzi across all namespaces (403 Forbidden)}), not the raw Kubernetes client message with
     * the API server URL and the full status object. When the message carries no status suffix (timeout,
     * connection error), the root cause message is appended.
     */
    private static String warning(final String section, final Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof KubernetesQueryException kqe && kqe.getMessage() != null) {
                String message = kqe.getMessage();
                // A timeout or connection error has no status code, hence no "(403 Forbidden)" suffix
                boolean hasStatus = kqe.getCause() instanceof KubernetesClientException kce && kce.getCode() > 0;
                if (!hasStatus && kqe.getCause() != null) {
                    message += ": " + ExceptionUtils.rootCauseMessage(kqe.getCause());
                }
                return section + ": lookup failed: " + message;
            }
        }
        return section + ": lookup failed: " + ExceptionUtils.rootCauseMessage(e);
    }

    private boolean isReady(final CustomResource<?, ? extends Status> resource) {
        if (ReconciliationStatus.override(resource) != null) {
            return false;
        }
        Status status = resource.getStatus();
        if (status == null || status.getConditions() == null) {
            return false;
        }
        return status.getConditions().stream()
            .anyMatch(c -> KubernetesConstants.Conditions.TYPE_READY.equals(c.getType())
                && KubernetesConstants.Conditions.STATUS_TRUE.equals(c.getStatus()));
    }
}
