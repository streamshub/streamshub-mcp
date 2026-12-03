/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse.ClusterSummary;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse.ClusterWarning;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaFleetOverviewResponse.StatusDistribution;
import io.streamshub.mcp.strimzi.dto.kafkabridge.KafkaBridgeResponse;
import io.streamshub.mcp.strimzi.dto.kafkaconnect.KafkaConnectResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.dto.kafkarebalance.KafkaRebalanceResponse;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.streamshub.mcp.strimzi.service.kafkaconnect.KafkaConnectService;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2Service;
import io.streamshub.mcp.strimzi.service.kafkarebalance.KafkaRebalanceService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.user.KafkaUser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
/**
 * Service that aggregates health information across all Kafka clusters
 * into a single fleet-level overview with cross-resource relationship counts.
 */
@ApplicationScoped
public class KafkaFleetOverviewService {

    private static final Logger LOG = Logger.getLogger(KafkaFleetOverviewService.class);

    private static final int MAX_WARNINGS = 20;
    private static final String KIND_CONNECT = "KafkaConnect";
    private static final String KIND_BRIDGE = "KafkaBridge";
    private static final String KIND_MIRROR_MAKER = "KafkaMirrorMaker2";

    @Inject
    KafkaService kafkaService;

    @Inject
    KubernetesResourceService k8sService;

    @Inject
    KafkaRebalanceService rebalanceService;

    @Inject
    KafkaConnectService connectService;

    @Inject
    KafkaBridgeService bridgeService;

    @Inject
    KafkaMirrorMaker2Service mirrorMakerService;

    KafkaFleetOverviewService() {
    }

    /**
     * Get an aggregated health overview across all Kafka clusters.
     *
     * @param namespace optional namespace filter (null for all namespaces)
     * @return the fleet overview response
     */
    public KafkaFleetOverviewResponse getFleetOverview(final String namespace) {
        String ns = InputUtils.normalizeInput(namespace);
        LOG.infof("Getting fleet overview (namespace=%s)", ns != null ? ns : "all");

        List<KafkaClusterResponse> clusters = kafkaService.listClusters(ns);

        Related<KafkaConnectResponse> connects = listRelated(KIND_CONNECT, connectService::listConnects, ns);
        Related<KafkaBridgeResponse> bridges = listRelated(KIND_BRIDGE, bridgeService::listBridges, ns);
        Related<KafkaMirrorMaker2Response> mirrorMakers =
            listRelated(KIND_MIRROR_MAKER, mirrorMakerService::listMirrorMakers, ns);
        List<Related<?>> related = List.of(connects, bridges, mirrorMakers);
        List<String> fleetResourceErrors = kindsWith(related, Coverage.UNAVAILABLE);
        List<String> namespaceLocalResources = kindsWith(related, Coverage.NAMESPACE_ONLY);

        int totalBrokers = 0;
        int[] statusCounts = new int[6];

        List<ClusterSummary> summaries = new ArrayList<>(clusters.size());
        List<ClusterWarning> warnings = new ArrayList<>();

        for (KafkaClusterResponse cluster : clusters) {
            int brokers = extractBrokerCount(cluster, true);
            int readyBrokers = extractBrokerCount(cluster, false);
            totalBrokers += brokers;

            summaries.add(buildClusterSummary(
                cluster, brokers, readyBrokers,
                connects, bridges, mirrorMakers, fleetResourceErrors));
            accumulateStatus(cluster, statusCounts, warnings);
            checkReplicaMismatch(cluster, brokers, readyBrokers, warnings);
        }

        return new KafkaFleetOverviewResponse(
            clusters.size(),
            totalBrokers,
            new StatusDistribution(statusCounts[0], statusCounts[1], statusCounts[2], statusCounts[3],
                statusCounts[4], statusCounts[5]),
            summaries,
            warnings,
            Instant.now(),
            ns,
            fleetResourceErrors.isEmpty() ? null : fleetResourceErrors,
            namespaceLocalResources.isEmpty() ? null : namespaceLocalResources);
    }

    private int extractBrokerCount(final KafkaClusterResponse cluster, final boolean expected) {
        if (cluster.brokerReplicas() == null) {
            return 0;
        }
        Integer value = expected ? cluster.brokerReplicas().expected() : cluster.brokerReplicas().ready();
        return value != null ? value : 0;
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private ClusterSummary buildClusterSummary(
            final KafkaClusterResponse cluster,
            final int brokers, final int readyBrokers,
            final Related<KafkaConnectResponse> connects,
            final Related<KafkaBridgeResponse> bridges,
            final Related<KafkaMirrorMaker2Response> mirrorMakers,
            final List<String> fleetErrors) {

        BootstrapMatcher matcher = BootstrapMatcher.forCluster(cluster);

        List<String> clusterErrors = new ArrayList<>(fleetErrors);
        Integer topicCount = countTopics(cluster.namespace(), cluster.name());
        if (topicCount == null) {
            clusterErrors.add("KafkaTopic");
        }
        Integer userCount = countUsers(cluster.namespace(), cluster.name());
        if (userCount == null) {
            clusterErrors.add("KafkaUser");
        }
        Integer activeRebalances = countActiveRebalances(cluster.namespace(), cluster.name());
        if (activeRebalances == null) {
            clusterErrors.add("KafkaRebalance");
        }

        return new ClusterSummary(
            cluster.name(), cluster.namespace(), cluster.readiness(),
            cluster.kafkaVersion(), brokers, readyBrokers, cluster.ageMinutes(),
            topicCount, userCount, activeRebalances,
            countMatching(connects, c -> matcher.matches(c.namespace(), c.bootstrapServers())),
            countMatching(bridges, b -> matcher.matches(b.namespace(), b.bootstrapServers())),
            countMatching(mirrorMakers, matcher::matches),
            clusterErrors.isEmpty() ? null : clusterErrors);
    }

    private void accumulateStatus(final KafkaClusterResponse cluster,
                                  final int[] statusCounts,
                                  final List<ClusterWarning> warnings) {
        switch (cluster.readiness()) {
            case KubernetesConstants.ResourceStatus.READY -> statusCounts[0]++;
            case KubernetesConstants.ResourceStatus.NOT_READY -> {
                statusCounts[1]++;
                addWarning(warnings, cluster.name(), cluster.namespace(),
                    KubernetesConstants.ResourceStatus.NOT_READY,
                    "Cluster is not ready: condition Ready=False");
            }
            case KubernetesConstants.ResourceStatus.ERROR -> {
                statusCounts[2]++;
                addWarning(warnings, cluster.name(), cluster.namespace(),
                    KubernetesConstants.ResourceStatus.ERROR,
                    "Cluster is in error state");
            }
            case KubernetesConstants.ResourceStatus.PAUSED -> {
                statusCounts[4]++;
                addWarning(warnings, cluster.name(), cluster.namespace(),
                    KubernetesConstants.ResourceStatus.PAUSED,
                    "Reconciliation is paused (strimzi.io/pause-reconciliation=true or a "
                        + "ReconciliationPaused condition); the operator ignores spec changes until "
                        + "reconciliation is resumed");
            }
            case KubernetesConstants.ResourceStatus.RECONCILING -> {
                statusCounts[5]++;
                addWarning(warnings, cluster.name(), cluster.namespace(),
                    KubernetesConstants.ResourceStatus.RECONCILING,
                    "The operator has not yet processed the latest spec (observedGeneration is behind generation)");
            }
            default -> statusCounts[3]++;
        }
    }

    private void checkReplicaMismatch(final KafkaClusterResponse cluster,
                                      final int brokers, final int readyBrokers,
                                      final List<ClusterWarning> warnings) {
        if (brokers > 0 && readyBrokers < brokers) {
            addWarning(warnings, cluster.name(), cluster.namespace(),
                "ReplicaMismatch",
                String.format("Broker replica mismatch: %d/%d ready", readyBrokers, brokers));
        }
    }

    // ---- Label-based counts (per cluster) ----

    private Integer countTopics(final String namespace, final String clusterName) {
        try {
            return k8sService.queryResourcesByLabel(
                KafkaTopic.class, namespace,
                ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName).size();
        } catch (Exception e) {
            LOG.warnf("Could not count topics for %s: %s", clusterName, e.getMessage());
            return null;
        }
    }

    private Integer countUsers(final String namespace, final String clusterName) {
        try {
            return k8sService.queryResourcesByLabel(
                KafkaUser.class, namespace,
                ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName).size();
        } catch (Exception e) {
            LOG.warnf("Could not count users for %s: %s", clusterName, e.getMessage());
            return null;
        }
    }

    private Integer countActiveRebalances(final String namespace, final String clusterName) {
        try {
            List<KafkaRebalanceResponse> rebalances = rebalanceService.listRebalances(
                namespace, clusterName);
            return (int) rebalances.stream()
                .filter(r -> KafkaRebalanceService.isActiveRebalanceState(r.state()))
                .count();
        } catch (Exception e) {
            LOG.warnf("Could not count rebalances for %s: %s", clusterName, e.getMessage());
            return null;
        }
    }

    // ---- Bulk-fetched infrastructure (one query total, matched per cluster) ----

    /**
     * Lists one kind of related resource from every namespace, because a KafkaConnect, KafkaBridge or
     * KafkaMirrorMaker2 can use a Kafka cluster in another namespace. When listing all namespaces is forbidden
     * (403) and a namespace filter is set, as with namespace-scoped RBAC, lists only the filtered namespace and
     * marks the kind {@link Coverage#NAMESPACE_ONLY}. Any other failure marks the kind
     * {@link Coverage#UNAVAILABLE}.
     *
     * @param kind            the resource kind, as reported in {@code resource_errors} and
     *                        {@code namespace_local_resources}
     * @param lister          lists the kind in one namespace, or in every namespace for {@code null}
     * @param namespaceFilter the namespace filter of the overview, or null
     * @param <T>             the response type
     * @return the listed items and how much of the cluster they cover
     */
    private <T> Related<T> listRelated(final String kind, final Function<String, List<T>> lister,
                                       final String namespaceFilter) {
        try {
            return new Related<>(kind, lister.apply(null), Coverage.ALL_NAMESPACES);
        } catch (Exception e) {
            if (namespaceFilter == null || !(e instanceof KubernetesQueryException kqe && kqe.isForbidden())) {
                LOG.warnf("Could not list %s resources: %s", kind, e.getMessage());
                return new Related<>(kind, List.of(), Coverage.UNAVAILABLE);
            }
            LOG.debugf("Listing %s in all namespaces is forbidden, counting namespace %s only",
                kind, namespaceFilter);
            try {
                return new Related<>(kind, lister.apply(namespaceFilter), Coverage.NAMESPACE_ONLY);
            } catch (Exception e2) {
                LOG.warnf("Could not list %s resources in namespace %s: %s", kind, namespaceFilter, e2.getMessage());
                return new Related<>(kind, List.of(), Coverage.UNAVAILABLE);
            }
        }
    }

    private static List<String> kindsWith(final List<Related<?>> related, final Coverage coverage) {
        return related.stream()
            .filter(r -> r.coverage() == coverage)
            .map(Related::kind)
            .toList();
    }

    /** Number of related resources that use the cluster, or null when the kind could not be listed. */
    private static <T> Integer countMatching(final Related<T> related, final Predicate<T> usesCluster) {
        if (related.coverage() == Coverage.UNAVAILABLE) {
            return null;
        }
        return (int) related.items().stream().filter(usesCluster).count();
    }

    private void addWarning(final List<ClusterWarning> warnings,
                            final String clusterName, final String namespace,
                            final String warningType, final String message) {
        if (warnings.size() < MAX_WARNINGS) {
            warnings.add(new ClusterWarning(clusterName, namespace, warningType, message));
        }
    }

    /** How much of the Kubernetes cluster a list of related resources covers. */
    private enum Coverage {
        /** Listed in every namespace. */
        ALL_NAMESPACES,
        /** Listed only in the namespace filter, because listing every namespace was forbidden. */
        NAMESPACE_ONLY,
        /** Could not be listed. */
        UNAVAILABLE
    }

    /**
     * One kind of related resource, as listed for the whole fleet.
     *
     * @param kind     the resource kind
     * @param items    the listed resources (empty when unavailable)
     * @param coverage how much of the Kubernetes cluster the list covers
     * @param <T>      the response type
     */
    private record Related<T>(String kind, List<T> items, Coverage coverage) {
    }
}
