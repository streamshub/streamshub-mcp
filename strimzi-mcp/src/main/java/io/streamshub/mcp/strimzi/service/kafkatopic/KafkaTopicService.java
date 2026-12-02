/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkatopic;

import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.dto.PaginatedResponse;
import io.streamshub.mcp.common.dto.ReconciliationInfo;
import io.streamshub.mcp.common.guardrail.SensitiveKeys;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.util.GlobMatcher;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.PaginationUtils;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.TopicStatusFilter;
import io.streamshub.mcp.strimzi.util.KafkaClusterChecks;
import io.streamshub.mcp.strimzi.util.ReconciliationStatus;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.common.Condition;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.topic.ReplicasChangeStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
/**
 * Service for Kafka topic operations.
 */
@ApplicationScoped
public class KafkaTopicService {

    private static final Logger LOG = Logger.getLogger(KafkaTopicService.class);

    /**
     * KafkaTopics above which the other-cluster not-found hint is skipped: the list query is paid
     * either way, and over a larger estate the client-side scan and message are not worth it.
     */
    private static final int MAX_HINT_CANDIDATES = 2000;
    private static final String WATCHED_NAMESPACE_HINT =
        "KafkaTopics can live in the Topic Operator's watched namespace; omit namespace to search all namespaces.";
    private static final String AMBIGUOUS_HINT =
        "KafkaTopics can live in the Topic Operator's watched namespace, so the namespaces listed are those"
            + " of the cluster's KafkaTopics when it has any.";
    /** Clusters listed in the other-cluster not-found hint before an "and N more" tail. */
    private static final int MAX_LISTED_OWNERS = 5;

    @Inject
    KubernetesResourceService k8sService;

    @ConfigProperty(name = "mcp.topics.default-page-size", defaultValue = "100")
    int defaultPageSize;

    @ConfigProperty(name = "mcp.topics.max-list-size", defaultValue = "5000")
    int maxTopicListSize;

    KafkaTopicService() {
    }

    /**
     * List Kafka topics for a specific cluster with pagination.
     *
     * @param namespace    the namespace, or null for all namespaces
     * @param clusterName  the cluster name
     * @param offset       zero-based offset, or null for 0
     * @param limit        maximum topics to return, or null for the configured default
     * @param nameFilter   optional prefix/glob name filter ({@code *}/{@code ?}); null or blank for no filter
     * @param statusFilter optional status filter; null for no filter
     * @return paginated topic list response (filters applied before pagination)
     */
    public PaginatedResponse<KafkaTopicResponse> listTopics(final String namespace, final String clusterName,
                                                             final Integer offset, final Integer limit,
                                                             final String nameFilter,
                                                             final TopicStatusFilter statusFilter) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedClusterName = InputUtils.normalizeInput(clusterName);

        if (normalizedClusterName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }
        InputUtils.validateK8sName(normalizedClusterName, "cluster name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Listing Kafka topics for cluster=%s (namespace=%s)",
            normalizedClusterName, ns != null ? ns : "all");

        List<KafkaTopic> topics;
        List<String> clusterNamespaces = null;
        if (ns != null) {
            topics = k8sService.queryResourcesByLabel(
                KafkaTopic.class, ns, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedClusterName);
        } else {
            clusterNamespaces = KafkaClusterChecks.findClusterNamespaces(k8sService, normalizedClusterName);
            topics = k8sService.queryResourcesByLabelInAnyNamespace(
                KafkaTopic.class, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedClusterName);
            KafkaClusterChecks.throwIfAmbiguous(clusterNamespaces, normalizedClusterName, topics,
                AMBIGUOUS_HINT);
        }
        if (topics.isEmpty()) {
            KafkaClusterChecks.requireClusterExists(k8sService, ns, normalizedClusterName,
                ns != null ? WATCHED_NAMESPACE_HINT : null, clusterNamespaces);
        }

        List<KafkaTopicResponse> allResponses = topics.stream()
            .map(this::createTopicResponse)
            .toList();

        // nameFilter is intentionally NOT passed through InputUtils.normalizeInput(): that helper
        // lowercases its input, but the name filter is case-sensitive and matched in-memory against
        // topic names (never sent to the Kubernetes API). Blank input is treated as "no filter" here.
        List<KafkaTopicResponse> filtered = allResponses.stream()
            .filter(t -> nameFilter == null || nameFilter.isBlank()
                || GlobMatcher.matches(nameFilter.trim(), t.name()))
            .filter(t -> statusFilter == null || statusFilter.matches(t))
            .toList();

        return PaginationUtils.paginate(filtered, offset, limit, defaultPageSize, maxTopicListSize);
    }

    /**
     * Get specific Kafka topic details.
     *
     * <p>The topic is resolved by KafkaTopic resource name first and, when that does not match
     * (or the name is not a valid Kubernetes name, as for {@code my_topic} or
     * {@code __consumer_offsets}), by the Kafka topic name in {@code spec.topicName} or
     * {@code status.topicName}.</p>
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the cluster name, or null; when set, only topics of that cluster are matched
     * @param topicName   the Kafka topic name or KafkaTopic resource name (case-sensitive)
     * @return the topic response
     */
    public KafkaTopicResponse getTopic(final String namespace, final String clusterName, final String topicName) {
        String ns = InputUtils.normalizeInput(namespace);
        String clusterNameNormalized = InputUtils.normalizeInput(clusterName);
        String topicNameNormalized = InputUtils.normalizeName(topicName);

        if (topicNameNormalized == null) {
            throw McpErrors.invalidParams("Topic name is required");
        }
        InputUtils.validateKafkaTopicName(topicNameNormalized, "topic name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Getting topic=%s for cluster=%s in namespace=%s",
            topicNameNormalized, clusterNameNormalized, ns != null ? ns : "auto");

        KafkaTopic topic = findTopic(ns, clusterNameNormalized, topicNameNormalized);

        if (topic == null) {
            String hint = otherClusterHint(ns, clusterNameNormalized, topicNameNormalized);
            if (hint == null) {
                throw McpErrors.notFoundWithListTool("Topic", topicNameNormalized, ns, "list_kafka_topics");
            }
            throw McpErrors.notFound("Topic", topicNameNormalized, ns, hint,
                "Retry with the clusterName and namespace of an owning cluster.");
        }

        return createTopicResponse(topic);
    }

    /**
     * When a cluster was requested and the topic exists only under other clusters, name those
     * clusters and their namespaces so the caller can retry. Only cluster and namespace names are
     * disclosed, not topic details. At most {@link #MAX_LISTED_OWNERS} clusters are listed (then an
     * "and N more" tail), and the hint is skipped when the estate holds more than
     * {@link #MAX_HINT_CANDIDATES} KafkaTopics so the error message stays bounded. The candidate
     * topics are still fetched by one list query — that fetch is the fixed cost of the hint and is
     * not avoided by the cap. A failed lookup only drops the hint, never the not-found error:
     * {@link KubernetesQueryException} carries Kubernetes API failures (including RBAC denials),
     * so only those are tolerated — anything else propagates.
     */
    private String otherClusterHint(final String ns, final String cluster, final String topicName) {
        if (cluster == null) {
            return null;
        }
        List<KafkaTopic> all;
        try {
            all = ns != null
                ? k8sService.queryResources(KafkaTopic.class, ns)
                : k8sService.queryResourcesInAnyNamespace(KafkaTopic.class);
        } catch (KubernetesQueryException e) {
            LOG.debugf("Could not look up topic %s in other clusters: %s", topicName, e.getMessage());
            return null;
        }
        if (all.size() > MAX_HINT_CANDIDATES) {
            LOG.debugf("Skipping other-cluster hint for topic %s: %d KafkaTopics exceed the scan cap",
                topicName, all.size());
            return null;
        }
        List<String> owners = all.stream()
            .filter(t -> exposesTopicName(t, topicName))
            .filter(t -> clusterLabel(t) != null)
            .map(t -> "'" + clusterLabel(t) + "' (namespace " + t.getMetadata().getNamespace() + ")")
            .distinct()
            .sorted()
            .toList();
        if (owners.isEmpty()) {
            return null;
        }
        String listed = String.join(", ", owners.subList(0, Math.min(owners.size(), MAX_LISTED_OWNERS)));
        if (owners.size() > MAX_LISTED_OWNERS) {
            listed += "; and " + (owners.size() - MAX_LISTED_OWNERS) + " more";
        }
        return "Only cluster '" + cluster + "' was searched; the topic exists in cluster(s) "
            + listed + "; retry with that clusterName and namespace";
    }

    private KafkaTopic findTopic(final String ns, final String cluster, final String topicName) {
        List<KafkaTopic> candidates;
        if (ns != null) {
            if (InputUtils.isValidK8sName(topicName)) {
                KafkaTopic direct = k8sService.getResource(KafkaTopic.class, ns, topicName);
                if (direct != null && (cluster == null || cluster.equals(clusterLabel(direct)))) {
                    return direct;
                }
            }
            if (cluster != null) {
                candidates = k8sService.queryResourcesByLabel(
                    KafkaTopic.class, ns, ResourceLabels.STRIMZI_CLUSTER_LABEL, cluster);
            } else {
                candidates = k8sService.queryResources(KafkaTopic.class, ns);
            }
        } else if (cluster != null) {
            candidates = k8sService.queryResourcesByLabelInAnyNamespace(
                KafkaTopic.class, ResourceLabels.STRIMZI_CLUSTER_LABEL, cluster);
        } else {
            candidates = k8sService.queryResourcesInAnyNamespace(KafkaTopic.class);
        }

        List<KafkaTopic> matching = candidates.stream()
            .filter(t -> exposesTopicName(t, topicName))
            .toList();
        return selectUnique(matching, cluster, topicName);
    }

    /**
     * Whether a KafkaTopic resource is named {@code topicName} or manages the Kafka topic of that name.
     */
    private static boolean exposesTopicName(final KafkaTopic topic, final String topicName) {
        return topicName.equals(topic.getMetadata().getName())
            || topic.getSpec() != null && topicName.equals(topic.getSpec().getTopicName())
            || topic.getStatus() != null && topicName.equals(topic.getStatus().getTopicName());
    }

    private static String clusterLabel(final KafkaTopic topic) {
        return topic.getMetadata().getLabels() != null
            ? topic.getMetadata().getLabels().get(ResourceLabels.STRIMZI_CLUSTER_LABEL)
            : null;
    }

    private static KafkaTopic selectUnique(final List<KafkaTopic> matching, final String cluster,
                                           final String topicName) {
        if (matching.isEmpty()) {
            return null;
        }
        if (matching.size() == 1) {
            return matching.getFirst();
        }

        List<String> namespaces = matching.stream()
            .map(t -> t.getMetadata().getNamespace())
            .distinct()
            .toList();
        if (namespaces.size() > 1) {
            throw McpErrors.ambiguous("KafkaTopic", topicName, namespaces);
        }

        List<KafkaTopic> byResourceName = matching.stream()
            .filter(t -> topicName.equals(t.getMetadata().getName()))
            .toList();
        if (byResourceName.size() == 1) {
            return byResourceName.getFirst();
        }

        String where = "in namespace '" + namespaces.getFirst() + "'";
        if (cluster != null) {
            String resources = matching.stream().map(t -> t.getMetadata().getName()).collect(Collectors.joining(", "));
            throw McpErrors.invalidParams("Multiple KafkaTopic resources " + where + " of cluster '" + cluster
                + "' manage the topic '" + topicName + "' (resources: " + resources
                + "). Use the KafkaTopic resource name to select one.");
        }
        List<String> clusters = matching.stream()
            .map(t -> clusterLabel(t) != null ? clusterLabel(t) : KubernetesConstants.UNKNOWN)
            .distinct()
            .toList();
        throw McpErrors.invalidParams("Multiple KafkaTopic resources " + where
            + " manage the topic '" + topicName + "' (clusters: " + String.join(", ", clusters)
            + "). Please specify the cluster name.");
    }

    private KafkaTopicResponse createTopicResponse(final KafkaTopic topic) {
        String name = topic.getMetadata().getName();
        String namespace = topic.getMetadata().getNamespace();
        String cluster = topic.getMetadata().getLabels() != null
            ? topic.getMetadata().getLabels().get(ResourceLabels.STRIMZI_CLUSTER_LABEL)
            : KubernetesConstants.UNKNOWN;

        Integer partitions = null;
        Integer replicas = null;
        Map<String, Object> config = null;

        if (topic.getSpec() != null) {
            partitions = topic.getSpec().getPartitions();
            replicas = topic.getSpec().getReplicas();
            // Redact at the source, not only in the response guardrail: the kafka-topic-status
            // resource template and its subscription notifications serialize spec.config directly,
            // bypassing the tool-output guardrails.
            Map<String, Object> specConfig = SensitiveKeys.redactValues(topic.getSpec().getConfig());
            config = (specConfig != null && !specConfig.isEmpty()) ? specConfig : null;
        }

        String status = determineResourceStatus(topic);
        String topicId = null;
        String topicName = null;
        KafkaTopicResponse.ReplicasChangeInfo replicasChange = null;
        List<io.streamshub.mcp.common.dto.ConditionInfo> conditions = null;

        if (topic.getStatus() != null) {
            topicId = topic.getStatus().getTopicId();
            topicName = topic.getStatus().getTopicName();
            if (topic.getStatus().getConditions() != null) {
                conditions = topic.getStatus().getConditions().stream()
                    .map(c -> io.streamshub.mcp.common.dto.ConditionInfo.of(
                        c.getType(), c.getStatus(), c.getReason(), c.getMessage(), c.getLastTransitionTime()))
                    .toList();
            }
            if (topic.getStatus().getReplicasChange() != null) {
                ReplicasChangeStatus rc = topic.getStatus().getReplicasChange();
                String state = rc.getState() != null ? rc.getState().toString() : null;
                replicasChange = new KafkaTopicResponse.ReplicasChangeInfo(
                    rc.getTargetReplicas(), state, rc.getSessionId(), rc.getMessage());
            }
        }

        ReconciliationInfo reconciliation = ReconciliationInfo.ofStatus(
            topic.getMetadata().getGeneration(),
            topic.getStatus() != null ? topic.getStatus().getObservedGeneration() : 0L);

        Map<String, String> annotations = topic.getMetadata().getAnnotations();
        Boolean managed = annotations == null
            ? Boolean.TRUE
            : !"false".equalsIgnoreCase(annotations.get(StrimziConstants.Annotations.MANAGED));

        return KafkaTopicResponse.of(name, namespace, cluster, partitions, replicas,
            status, topicId, topicName, replicasChange, conditions, config, reconciliation, managed);
    }

    private String determineResourceStatus(final KafkaTopic topic) {
        String reconciliationStatus = ReconciliationStatus.override(topic);
        if (reconciliationStatus != null) {
            return reconciliationStatus;
        }
        List<Condition> conditions = topic.getStatus() != null ? topic.getStatus().getConditions() : null;
        if (conditions == null || conditions.isEmpty()) {
            return KubernetesConstants.ResourceStatus.UNKNOWN;
        }
        boolean ready = conditions.stream().anyMatch(c ->
            KubernetesConstants.Conditions.TYPE_READY.equals(c.getType())
                && KubernetesConstants.Conditions.STATUS_TRUE.equals(c.getStatus()));
        if (ready) {
            return KubernetesConstants.ResourceStatus.READY;
        }

        boolean hasError = conditions.stream().anyMatch(c ->
            KubernetesConstants.Conditions.TYPE_READY.equals(c.getType())
                && KubernetesConstants.Conditions.STATUS_FALSE.equals(c.getStatus()));
        return hasError ? KubernetesConstants.ResourceStatus.ERROR : KubernetesConstants.ResourceStatus.NOT_READY;
    }
}
