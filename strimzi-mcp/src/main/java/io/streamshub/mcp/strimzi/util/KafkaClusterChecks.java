/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.util;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.util.McpErrors;
import io.strimzi.api.kafka.model.kafka.Kafka;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Checks on the Kafka cluster that a request names, for services that list a cluster's child resources.
 */
public final class KafkaClusterChecks {

    private static final Logger LOG = Logger.getLogger(KafkaClusterChecks.class);

    private KafkaClusterChecks() {
    }

    /**
     * Throw RESOURCE_NOT_FOUND when no Kafka cluster has the given name, so that a list filtered by an
     * unknown cluster name is not mistaken for a cluster without children. Call it only when that list
     * is empty, so the normal path costs no extra API call.
     * <p>
     * The check is best-effort: when the Kafka resources cannot be read (for example, RBAC forbids it),
     * it returns and the caller keeps its empty result. Without a namespace, a name found in several
     * namespaces counts as existing (no ambiguity error); callers that list across namespaces call
     * {@link #requireUniqueCluster(KubernetesResourceService, String)} first.
     *
     * @param k8sService  the Kubernetes resource service
     * @param namespace   the namespace searched, or null for all namespaces
     * @param clusterName the Kafka cluster name
     * @throws io.quarkiverse.mcp.server.McpException RESOURCE_NOT_FOUND when no Kafka cluster has that name
     */
    public static void requireClusterExists(final KubernetesResourceService k8sService, final String namespace,
                                            final String clusterName) {
        requireClusterExists(k8sService, namespace, clusterName, null);
    }

    /**
     * Same as {@link #requireClusterExists(KubernetesResourceService, String, String)}, with a hint
     * appended to the not-found message.
     *
     * @param k8sService  the Kubernetes resource service
     * @param namespace   the namespace searched, or null for all namespaces
     * @param clusterName the Kafka cluster name
     * @param hint        a sentence appended to the not-found message, or null for none
     * @throws io.quarkiverse.mcp.server.McpException RESOURCE_NOT_FOUND when no Kafka cluster has that name
     */
    public static void requireClusterExists(final KubernetesResourceService k8sService, final String namespace,
                                            final String clusterName, final String hint) {
        boolean exists;
        try {
            exists = k8sService.resourceExists(Kafka.class, namespace, clusterName);
        } catch (KubernetesQueryException e) {
            LOG.debugf("Could not check whether Kafka cluster %s exists (namespace=%s): %s",
                clusterName, namespace != null ? namespace : "all", e.getMessage());
            return;
        }
        if (!exists) {
            if (hint == null) {
                throw McpErrors.notFoundWithListTool("Kafka cluster", clusterName, namespace, "list_kafka_clusters");
            }
            throw McpErrors.notFound("Kafka cluster", clusterName, namespace, hint,
                McpErrors.listToolRemediation(namespace, "list_kafka_clusters"));
        }
    }

    /**
     * Same as {@link #requireClusterExists(KubernetesResourceService, String, String, String)}, reusing the
     * Kafka namespaces already found by {@link #findClusterNamespaces(KubernetesResourceService, String)}
     * to skip the extra lookup when searching all namespaces.
     *
     * @param k8sService      the Kubernetes resource service
     * @param namespace       the namespace searched, or null for all namespaces
     * @param clusterName     the Kafka cluster name
     * @param hint            a sentence appended to the not-found message, or null for none
     * @param knownNamespaces the namespaces of the clusters with that name, or null when not known
     * @throws io.quarkiverse.mcp.server.McpException RESOURCE_NOT_FOUND when no Kafka cluster has that name
     */
    public static void requireClusterExists(final KubernetesResourceService k8sService, final String namespace,
                                            final String clusterName, final String hint,
                                            final List<String> knownNamespaces) {
        if (namespace == null && knownNamespaces != null) {
            if (knownNamespaces.isEmpty()) {
                throw McpErrors.notFound("Kafka cluster", clusterName, null, hint);
            }
            return;
        }
        requireClusterExists(k8sService, namespace, clusterName, hint);
    }

    /**
     * Find the namespaces of the Kafka clusters named {@code clusterName}.
     * <p>
     * Best-effort: when the Kafka resources cannot be read (for example, RBAC forbids it), it returns null.
     *
     * @param k8sService  the Kubernetes resource service
     * @param clusterName the Kafka cluster name
     * @return the distinct namespaces (empty when no cluster has that name), or null when unreadable
     */
    public static List<String> findClusterNamespaces(final KubernetesResourceService k8sService,
                                                     final String clusterName) {
        try {
            return k8sService.queryResourcesInAnyNamespace(Kafka.class).stream()
                .filter(kafka -> kafka.getMetadata() != null && clusterName.equals(kafka.getMetadata().getName()))
                .map(kafka -> kafka.getMetadata().getNamespace())
                .distinct()
                .toList();
        } catch (KubernetesQueryException e) {
            LOG.debugf("Could not check whether Kafka cluster %s is unique: %s", clusterName, e.getMessage());
            return null;
        }
    }

    /**
     * Throw AMBIGUOUS when Kafka clusters named {@code clusterName} exist in more than one namespace, so
     * a list filtered by that name across all namespaces does not merge the children of different clusters.
     * A name found in one namespace, or in none, passes (not-found is reported by
     * {@link #requireClusterExists(KubernetesResourceService, String, String)} on an empty list).
     * <p>
     * The check is best-effort: when the Kafka resources cannot be read (for example, RBAC forbids it),
     * it returns null and the caller lists as before.
     *
     * @param k8sService  the Kubernetes resource service
     * @param clusterName the Kafka cluster name
     * @return the namespaces of the clusters with that name, or null when unreadable
     * @throws io.quarkiverse.mcp.server.McpException AMBIGUOUS (-32602) with the candidate namespaces
     */
    public static List<String> requireUniqueCluster(final KubernetesResourceService k8sService,
                                                    final String clusterName) {
        List<String> namespaces = findClusterNamespaces(k8sService, clusterName);
        throwIfAmbiguous(namespaces, clusterName, List.of(), null);
        return namespaces;
    }

    /**
     * Throw AMBIGUOUS when {@code clusterNamespaces} holds more than one namespace. For children that can
     * live outside the Kafka namespace (KafkaTopics, KafkaUsers), the candidates are the namespaces of the
     * children found, so that passing one returns them; without children they are the Kafka namespaces.
     *
     * @param clusterNamespaces the namespaces of the clusters with that name, or null when unknown
     * @param clusterName       the Kafka cluster name
     * @param children          the child resources listed across all namespaces
     * @param hint              a sentence appended to the message, or null for none
     * @throws io.quarkiverse.mcp.server.McpException AMBIGUOUS (-32602) with the candidate namespaces
     */
    public static void throwIfAmbiguous(final List<String> clusterNamespaces, final String clusterName,
                                        final List<? extends HasMetadata> children, final String hint) {
        if (clusterNamespaces == null || clusterNamespaces.size() < 2) {
            return;
        }
        List<String> candidates = children.stream()
            .map(child -> child.getMetadata().getNamespace())
            .distinct()
            .toList();
        if (candidates.isEmpty()) {
            candidates = clusterNamespaces;
        }
        throw McpErrors.ambiguous("Kafka cluster", clusterName, candidates, hint);
    }
}
