/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudget;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.common.dto.ConditionInfo;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.PodLogsResult;
import io.streamshub.mcp.common.dto.PodSummaryResponse;
import io.streamshub.mcp.common.dto.ReconciliationInfo;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.service.PodsService;
import io.streamshub.mcp.common.service.log.LogCollectionService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaBootstrapResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterLogsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPoliciesResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaNetworkPolicyInfo;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPodDisruptionBudgetInfo;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcInfo;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaPvcResponse;
import io.streamshub.mcp.strimzi.dto.kafka.ListenerInfo;
import io.streamshub.mcp.strimzi.dto.kafka.RoleReplicasInfo;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.util.ReconciliationStatus;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.common.Condition;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.kafka.cruisecontrol.KafkaAutoRebalanceMode;
import io.strimzi.api.kafka.model.kafka.cruisecontrol.KafkaAutoRebalanceStatus;
import io.strimzi.api.kafka.model.kafka.cruisecontrol.KafkaAutoRebalanceStatusBrokers;
import io.strimzi.api.kafka.model.kafka.listener.GenericKafkaListener;
import io.strimzi.api.kafka.model.kafka.listener.KafkaListenerType;
import io.strimzi.api.kafka.model.kafka.listener.ListenerAddress;
import io.strimzi.api.kafka.model.nodepool.ProcessRoles;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
/**
 * Service for Kafka cluster operations.
 */
@ApplicationScoped
public class KafkaService {

    private static final Logger LOG = Logger.getLogger(KafkaService.class);

    @Inject
    KubernetesResourceService k8sService;

    @Inject
    PodsService podsService;

    @Inject
    LogCollectionService logCollectionService;

    @Inject
    KafkaNodePoolService nodePoolService;

    @Inject
    ObjectMapper objectMapper;

    /**
     * No-arg constructor for CDI.
     */
    public KafkaService() {
    }

    /**
     * List Kafka clusters, optionally filtered by namespace.
     *
     * @param namespace the namespace to search in, or null for all namespaces
     * @return list of cluster responses
     */
    public List<KafkaClusterResponse> listClusters(final String namespace) {
        String ns = InputUtils.normalizeInput(namespace);
        LOG.infof("Listing Kafka clusters (namespace=%s)", ns != null ? ns : "all");

        List<Kafka> kafkas;
        if (ns != null) {
            kafkas = k8sService.queryResources(Kafka.class, ns);
        } else {
            kafkas = k8sService.queryResourcesInAnyNamespace(Kafka.class);
        }

        return kafkas.stream()
            .map(this::createClusterResponse)
            .toList();
    }

    /**
     * Get a specific Kafka cluster by name.
     * If namespace is null, auto-discovers across all namespaces.
     *
     * @param namespace the namespace, or null for auto-discovery
     * @param name      the cluster name
     * @return the cluster response
     */
    public KafkaClusterResponse getCluster(final String namespace, final String name) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(name);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }
        InputUtils.validateK8sName(normalizedName, "cluster name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Getting Kafka cluster name=%s (namespace=%s)", normalizedName, ns != null ? ns : "auto");

        Kafka kafka = findKafkaCluster(ns, normalizedName);
        return createClusterResponse(kafka);
    }

    /**
     * Get pods for a specific Kafka cluster.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the cluster name
     * @return the cluster pods response
     */
    public KafkaClusterPodsResponse getClusterPods(final String namespace, final String clusterName) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedClusterName = InputUtils.normalizeInput(clusterName);

        if (normalizedClusterName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        LOG.infof("Getting pods for cluster=%s in namespace=%s", normalizedClusterName, ns != null ? ns : "auto");

        if (ns == null) {
            ns = discoverClusterNamespace(normalizedClusterName);
        }

        final String finalNamespace = ns;
        List<Pod> pods = k8sService.queryResourcesByLabel(
            Pod.class, finalNamespace, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedClusterName);

        if (pods.isEmpty()) {
            return KafkaClusterPodsResponse.empty(normalizedClusterName, finalNamespace);
        }

        List<PodSummaryResponse.PodInfo> podInfos = pods.stream()
            .map(pod -> podsService.extractPodSummary(finalNamespace, pod))
            .toList();

        PodSummaryResponse podSummary = PodSummaryResponse.of(finalNamespace, podInfos);
        return KafkaClusterPodsResponse.of(normalizedClusterName, finalNamespace, podSummary);
    }

    /**
     * Get bootstrap servers for a Kafka cluster.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the cluster name
     * @return the bootstrap response
     */
    public KafkaBootstrapResponse getBootstrapServers(final String namespace, final String clusterName) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(clusterName);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        LOG.infof("Getting bootstrap servers for cluster=%s (namespace=%s)",
            normalizedName, ns != null ? ns : "auto");

        Kafka kafka = findKafkaCluster(ns, normalizedName);
        String resolvedNs = kafka.getMetadata().getNamespace();
        List<KafkaBootstrapResponse.BootstrapServerInfo> servers = extractBootstrapServers(kafka);

        if (servers.isEmpty()) {
            return KafkaBootstrapResponse.empty(resolvedNs, normalizedName);
        }

        return KafkaBootstrapResponse.of(resolvedNs, normalizedName, servers);
    }

    /**
     * Get PodDisruptionBudgets and NetworkPolicies for a Kafka cluster.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the cluster name
     * @return the cluster policies response
     */
    public KafkaClusterPoliciesResponse getClusterPolicies(final String namespace, final String clusterName) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(clusterName);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }
        InputUtils.validateK8sName(normalizedName, "cluster name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Getting cluster policies for cluster=%s (namespace=%s)",
            normalizedName, ns != null ? ns : "auto");

        Kafka kafka = findKafkaCluster(ns, normalizedName);
        String resolvedNs = kafka.getMetadata().getNamespace();

        List<PodDisruptionBudget> pdbs = k8sService.queryResourcesByLabel(
            PodDisruptionBudget.class, resolvedNs, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedName);

        List<NetworkPolicy> netpols = k8sService.queryResourcesByLabel(
            NetworkPolicy.class, resolvedNs, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedName);

        List<KafkaPodDisruptionBudgetInfo> pdbInfos = pdbs.stream()
            .map(this::createPdbInfo)
            .toList();

        List<KafkaNetworkPolicyInfo> netpolInfos = netpols.stream()
            .map(this::createNetpolInfo)
            .toList();

        return KafkaClusterPoliciesResponse.of(normalizedName, resolvedNs, pdbInfos, netpolInfos);
    }

    /**
     * Get PersistentVolumeClaims for a Kafka cluster.
     *
     * @param namespace   optional namespace
     * @param clusterName the Kafka cluster name
     * @return the PVC response
     */
    public KafkaPvcResponse getClusterPvcs(final String namespace, final String clusterName) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(clusterName);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }
        InputUtils.validateK8sName(normalizedName, "cluster name");
        InputUtils.validateK8sName(ns, "namespace");

        LOG.infof("Getting cluster PVCs for cluster=%s (namespace=%s)",
            normalizedName, ns != null ? ns : "auto");

        Kafka kafka = findKafkaCluster(ns, normalizedName);
        String resolvedNs = kafka.getMetadata().getNamespace();

        List<PersistentVolumeClaim> pvcs = k8sService.queryResourcesByLabel(
            PersistentVolumeClaim.class, resolvedNs, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedName);

        Map<String, Boolean> expansionCache = new HashMap<>();
        List<KafkaPvcInfo> pvcInfos = pvcs.stream()
            .map(pvc -> createPvcInfo(pvc, expansionCache))
            .toList();

        return KafkaPvcResponse.of(normalizedName, resolvedNs, pvcInfos);
    }

    private KafkaPvcInfo createPvcInfo(final PersistentVolumeClaim pvc, final Map<String, Boolean> expansionCache) {
        String name = pvc.getMetadata() != null ? pvc.getMetadata().getName() : null;
        String namespace = pvc.getMetadata() != null ? pvc.getMetadata().getNamespace() : null;
        String phase = pvc.getStatus() != null ? pvc.getStatus().getPhase() : null;
        String storageClassName = pvc.getSpec() != null ? pvc.getSpec().getStorageClassName() : null;
        String volumeName = pvc.getSpec() != null ? pvc.getSpec().getVolumeName() : null;

        String requestedCapacity = null;
        if (pvc.getSpec() != null && pvc.getSpec().getResources() != null
                && pvc.getSpec().getResources().getRequests() != null) {
            Quantity req = pvc.getSpec().getResources().getRequests().get("storage");
            if (req != null) {
                requestedCapacity = req.getAmount() + (req.getFormat() != null ? req.getFormat() : "");
            }
        }

        String actualCapacity = null;
        if (pvc.getStatus() != null && pvc.getStatus().getCapacity() != null) {
            Quantity cap = pvc.getStatus().getCapacity().get("storage");
            if (cap != null) {
                actualCapacity = cap.getAmount() + (cap.getFormat() != null ? cap.getFormat() : "");
            }
        }

        Boolean allowVolumeExpansion = null;
        if (storageClassName != null && !storageClassName.isBlank()) {
            allowVolumeExpansion = allowVolumeExpansion(storageClassName, expansionCache);
        }

        return KafkaPvcInfo.of(
            name,
            namespace,
            phase,
            storageClassName,
            requestedCapacity,
            actualCapacity,
            volumeName,
            allowVolumeExpansion);
    }

    /**
     * Reads whether a StorageClass allows volume expansion. StorageClass is cluster-scoped, so it is
     * read without a namespace, and each distinct name is read once per call through the cache.
     *
     * @param storageClassName the StorageClass name
     * @param cache            per-call results by StorageClass name, including unreadable ones as null
     * @return the allowVolumeExpansion flag, where an unset field reports false (Kubernetes treats it as
     *         not allowed), or null when the StorageClass cannot be read or does not exist
     */
    private Boolean allowVolumeExpansion(final String storageClassName, final Map<String, Boolean> cache) {
        if (cache.containsKey(storageClassName)) {
            return cache.get(storageClassName);
        }
        Boolean result = null;
        try {
            StorageClass sc = k8sService.getClusterScopedResource(StorageClass.class, storageClassName);
            if (sc != null) {
                result = Boolean.TRUE.equals(sc.getAllowVolumeExpansion());
            }
        } catch (Exception e) {
            LOG.debugf("Could not fetch StorageClass %s: %s", storageClassName, e.getMessage());
        }
        cache.put(storageClassName, result);
        return result;
    }

    private KafkaPodDisruptionBudgetInfo createPdbInfo(final PodDisruptionBudget pdb) {
        String component = pdb.getMetadata().getLabels() != null
            ? pdb.getMetadata().getLabels().get(ResourceLabels.STRIMZI_KIND_LABEL)
            : null;
        if (component == null && pdb.getMetadata().getLabels() != null) {
            component = pdb.getMetadata().getLabels().get(ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL);
        }

        String minAvailable = null;
        if (pdb.getSpec() != null && pdb.getSpec().getMinAvailable() != null) {
            IntOrString minAvailableVal = pdb.getSpec().getMinAvailable();
            if (minAvailableVal.getValue() != null) {
                minAvailable = minAvailableVal.getValue().toString();
            }
        }

        String maxUnavailable = null;
        if (pdb.getSpec() != null && pdb.getSpec().getMaxUnavailable() != null) {
            IntOrString maxUnavailableVal = pdb.getSpec().getMaxUnavailable();
            if (maxUnavailableVal.getValue() != null) {
                maxUnavailable = maxUnavailableVal.getValue().toString();
            }
        }

        Integer currentHealthy = pdb.getStatus() != null ? pdb.getStatus().getCurrentHealthy() : null;
        Integer desiredHealthy = pdb.getStatus() != null ? pdb.getStatus().getDesiredHealthy() : null;
        Integer disruptionsAllowed = pdb.getStatus() != null ? pdb.getStatus().getDisruptionsAllowed() : null;
        Integer expectedPods = pdb.getStatus() != null ? pdb.getStatus().getExpectedPods() : null;

        return KafkaPodDisruptionBudgetInfo.of(
            pdb.getMetadata().getName(),
            pdb.getMetadata().getNamespace(),
            component,
            minAvailable,
            maxUnavailable,
            currentHealthy,
            desiredHealthy,
            disruptionsAllowed,
            expectedPods
        );
    }

    private KafkaNetworkPolicyInfo createNetpolInfo(final NetworkPolicy netpol) {
        String component = netpol.getMetadata().getLabels() != null
            ? netpol.getMetadata().getLabels().get(ResourceLabels.STRIMZI_KIND_LABEL)
            : null;
        if (component == null && netpol.getMetadata().getLabels() != null) {
            component = netpol.getMetadata().getLabels().get(ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL);
        }

        List<String> policyTypes = netpol.getSpec() != null && netpol.getSpec().getPolicyTypes() != null
            ? netpol.getSpec().getPolicyTypes()
            : List.of();

        Integer ingressCount = netpol.getSpec() != null && netpol.getSpec().getIngress() != null
            ? netpol.getSpec().getIngress().size()
            : 0;

        Integer egressCount = netpol.getSpec() != null && netpol.getSpec().getEgress() != null
            ? netpol.getSpec().getEgress().size()
            : 0;

        return KafkaNetworkPolicyInfo.of(
            netpol.getMetadata().getName(),
            netpol.getMetadata().getNamespace(),
            component,
            policyTypes,
            ingressCount,
            egressCount
        );
    }

    /**
     * Get logs from Kafka cluster pods with optional filtering, keyword matching, and log parameters.
     *
     * @param namespace    the namespace, or null for auto-discovery
     * @param clusterName  the cluster name
     * @param options      log collection options (filter, keywords, pagination, callbacks)
     * @return the cluster logs response
     */
    public KafkaClusterLogsResponse getClusterLogs(final String namespace, final String clusterName,
                                                   final LogCollectionParams options) {
        return getClusterLogs(namespace, clusterName, options, null);
    }

    /**
     * Get logs from Kafka cluster pods, optionally filtered to specific pods by name.
     *
     * @param namespace     the namespace, or null for auto-discovery
     * @param clusterName   the cluster name
     * @param options       log collection options (filter, keywords, pagination, callbacks)
     * @param podNameFilter set of pod names to include; if null or empty, collects from all pods
     * @return the cluster logs response
     */
    public KafkaClusterLogsResponse getClusterLogs(final String namespace, final String clusterName,
                                                   final LogCollectionParams options,
                                                   final Set<String> podNameFilter) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(clusterName);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        boolean filtering = podNameFilter != null && !podNameFilter.isEmpty();
        LOG.infof("Getting logs for cluster=%s (namespace=%s, filter=%s, sinceSeconds=%s, tailLines=%s, previous=%s%s)",
            normalizedName, ns != null ? ns : "auto",
            options.filter() != null ? options.filter() : "none",
            options.sinceSeconds(), options.tailLines(), options.previous(),
            filtering ? ", podFilter=" + podNameFilter.size() + " pods" : "");

        if (ns == null) {
            ns = discoverClusterNamespace(normalizedName);
        }

        List<Pod> pods = k8sService.queryResourcesByLabel(
            Pod.class, ns, ResourceLabels.STRIMZI_CLUSTER_LABEL, normalizedName);

        if (filtering) {
            pods = pods.stream()
                .filter(pod -> podNameFilter.contains(pod.getMetadata().getName()))
                .toList();
        }

        if (pods.isEmpty()) {
            return KafkaClusterLogsResponse.empty(normalizedName, ns);
        }

        PodLogsResult result = logCollectionService.collectLogs(ns, pods, options);
        return KafkaClusterLogsResponse.of(normalizedName, ns, result.podNames(),
            result.hasErrors(), result.errorCount(), result.failedPods(),
            result.totalLines(), result.hasMore(), result.logs(), result.warnings());
    }

    private List<KafkaBootstrapResponse.BootstrapServerInfo> extractBootstrapServers(final Kafka kafka) {
        if (kafka.getStatus() == null || kafka.getStatus().getListeners() == null) {
            return List.of();
        }

        Map<String, String> listenerTypesByName = buildListenerTypeMap(kafka);

        return kafka.getStatus().getListeners().stream()
            .filter(listener -> listener.getAddresses() != null)
            .flatMap(listener -> listener.getAddresses().stream()
                .filter(addr -> addr.getHost() != null && addr.getPort() != null)
                .map(addr -> new KafkaBootstrapResponse.BootstrapServerInfo(
                    addr.getHost(),
                    addr.getPort(),
                    listener.getName(),
                    listenerTypesByName.getOrDefault(listener.getName(), KubernetesConstants.UNKNOWN),
                    formatHostPort(addr.getHost(), addr.getPort())
                )))
            .toList();
    }

    private Map<String, String> buildListenerTypeMap(final Kafka kafka) {
        if (kafka.getSpec() == null || kafka.getSpec().getKafka() == null
            || kafka.getSpec().getKafka().getListeners() == null) {
            return Map.of();
        }
        return kafka.getSpec().getKafka().getListeners().stream()
            .filter(l -> l.getName() != null && l.getType() != null)
            .collect(Collectors.toMap(
                GenericKafkaListener::getName,
                l -> l.getType().toValue(),
                (a, b) -> a));
    }

    /**
     * Discover the namespace of a Kafka cluster by name across all namespaces.
     * Throws if the cluster is not found or if multiple clusters with the same name exist.
     *
     * @param clusterName the cluster name
     * @return the namespace where the cluster was found
     */
    private String discoverClusterNamespace(final String clusterName) {
        Kafka kafka = findClusterInAllNamespaces(clusterName);
        if (kafka == null) {
            throw McpErrors.notFoundWithListTool("Kafka cluster", clusterName, null, "list_kafka_clusters");
        }
        return kafka.getMetadata().getNamespace();
    }

    private KafkaClusterResponse createClusterResponse(final Kafka kafka) {
        String name = kafka.getMetadata().getName();
        String namespace = kafka.getMetadata().getNamespace();
        String kind = kafka.getKind();
        List<String> warnings = new ArrayList<>();

        String readiness = determineResourceStatus(kafka);

        String specVersion = extractSpecVersion(kafka);
        String runningVersion = extractRunningVersion(kafka);
        String kafkaVersion = specVersion != null ? specVersion : runningVersion;
        String kafkaMetadataVersion = extractKafkaMetadataVersion(kafka);
        String operatorLastSuccessfulVersion = extractOperatorLastSuccessfulVersion(kafka);
        String clusterId = extractClusterId(kafka);
        KafkaClusterResponse.AutoRebalanceInfo autoRebalance = extractAutoRebalance(kafka);
        KafkaClusterResponse.ClusterSecurityInfo clusterSecurity = extractClusterSecurity(kafka);

        List<ConditionInfo> conditions = extractConditions(kafka);
        List<ListenerInfo> listeners = extractListenerInfos(kafka);

        List<KafkaNodePoolResponse> nodePools = fetchNodePools(namespace, name, warnings);
        List<Pod> kafkaPods = fetchKafkaPods(namespace, name, warnings);
        RoleReplicasInfo brokerReplicas = buildRoleReplicas(nodePools, kafkaPods, ProcessRoles.BROKER);
        RoleReplicasInfo controllerReplicas = buildRoleReplicas(nodePools, kafkaPods, ProcessRoles.CONTROLLER);

        Instant creationTime = extractCreationTime(kafka);
        Long ageMinutes = null;
        if (creationTime != null) {
            ageMinutes = Math.max(0, Duration.between(creationTime, Instant.now()).toMinutes());
        }

        ReconciliationInfo reconciliation = ReconciliationInfo.ofStatus(
            kafka.getMetadata().getGeneration(),
            kafka.getStatus() != null ? kafka.getStatus().getObservedGeneration() : 0L);

        return KafkaClusterResponse.of(
            name, namespace, kind, kafkaVersion, runningVersion,
            kafkaMetadataVersion, operatorLastSuccessfulVersion, clusterId, readiness,
            conditions, listeners, brokerReplicas, controllerReplicas,
            extractExternalAccess(kafka),
            extractAuthenticationEnabled(kafka), extractUnauthenticatedListeners(kafka),
            extractAuthorizationEnabled(kafka),
            creationTime, ageMinutes, extractManagedBy(kafka),
            autoRebalance, clusterSecurity, reconciliation, warnings);
    }

    private String determineResourceStatus(final Kafka kafka) {
        String reconciliationStatus = ReconciliationStatus.override(kafka);
        if (reconciliationStatus != null) {
            return reconciliationStatus;
        }
        List<Condition> conditions = kafka.getStatus() != null ? kafka.getStatus().getConditions() : null;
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

    private String extractSpecVersion(final Kafka kafka) {
        if (kafka.getSpec() != null && kafka.getSpec().getKafka() != null) {
            return kafka.getSpec().getKafka().getVersion();
        }
        return null;
    }

    private String extractRunningVersion(final Kafka kafka) {
        if (kafka.getStatus() != null) {
            return kafka.getStatus().getKafkaVersion();
        }
        return null;
    }

    private String extractKafkaMetadataVersion(final Kafka kafka) {
        if (kafka.getStatus() != null) {
            return kafka.getStatus().getKafkaMetadataVersion();
        }
        return null;
    }

    private String extractOperatorLastSuccessfulVersion(final Kafka kafka) {
        if (kafka.getStatus() != null) {
            return kafka.getStatus().getOperatorLastSuccessfulVersion();
        }
        return null;
    }

    private String extractClusterId(final Kafka kafka) {
        if (kafka.getStatus() != null) {
            return kafka.getStatus().getClusterId();
        }
        return null;
    }

    private KafkaClusterResponse.AutoRebalanceInfo extractAutoRebalance(final Kafka kafka) {
        if (kafka.getStatus() == null || kafka.getStatus().getAutoRebalance() == null) {
            return null;
        }
        KafkaAutoRebalanceStatus ar = kafka.getStatus().getAutoRebalance();
        String state = ar.getState() != null ? ar.getState().name() : null;
        List<String> modes = ar.getModes() != null
            ? ar.getModes().stream()
                .map(KafkaAutoRebalanceStatusBrokers::getMode)
                .filter(Objects::nonNull)
                .map(KafkaAutoRebalanceMode::toValue)
                .toList()
            : null;
        return new KafkaClusterResponse.AutoRebalanceInfo(state, modes, ar.getLastTransitionTime());
    }

    /**
     * Extract encryption and authentication types from {@code status.clusterSecurity}.
     * The client deserializes this block as an untyped map (the API model declares it as
     * {@code Object}), while builders produce a typed status, so both are normalised
     * through a JSON tree and unknown type strings pass through unchanged.
     *
     * @param kafka the Kafka custom resource
     * @return the encryption and authentication types, or null when the status carries neither
     */
    private KafkaClusterResponse.ClusterSecurityInfo extractClusterSecurity(final Kafka kafka) {
        if (kafka.getStatus() == null || kafka.getStatus().getClusterSecurity() == null) {
            return null;
        }
        JsonNode node = objectMapper.valueToTree(kafka.getStatus().getClusterSecurity());
        String encryption = node.path("encryption").path("type").textValue();
        String authentication = node.path("authentication").path("type").textValue();
        if (encryption == null && authentication == null) {
            return null;
        }
        return new KafkaClusterResponse.ClusterSecurityInfo(encryption, authentication);
    }

    private Instant extractCreationTime(final Kafka kafka) {
        String ts = kafka.getMetadata().getCreationTimestamp();
        if (ts != null) {
            try {
                return Instant.parse(ts);
            } catch (DateTimeParseException e) {
                LOG.debugf("Could not parse creation timestamp: %s", e.getMessage());
            }
        }
        return null;
    }

    private String extractManagedBy(final Kafka kafka) {
        Map<String, String> labels = kafka.getMetadata().getLabels();
        return labels != null ? labels.get(KubernetesConstants.Labels.MANAGED_BY) : null;
    }

    private List<KafkaNodePoolResponse> fetchNodePools(final String namespace, final String clusterName,
                                                        final List<String> warnings) {
        try {
            return nodePoolService.listNodePools(namespace, clusterName);
        } catch (Exception e) {
            LOG.warnf("Could not get NodePools for cluster %s: %s", clusterName, e.getMessage());
            warnings.add("Could not determine NodePools: " + e.getMessage());
            return List.of();
        }
    }

    private List<Pod> fetchKafkaPods(final String namespace, final String clusterName,
                                     final List<String> warnings) {
        try {
            return k8sService.queryResourcesByLabel(
                    Pod.class, namespace, ResourceLabels.STRIMZI_CLUSTER_LABEL, clusterName)
                .stream()
                .filter(pod -> pod.getMetadata().getLabels() != null
                    && StrimziConstants.ComponentTypes.KAFKA.equals(
                    pod.getMetadata().getLabels().get(ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL)))
                .toList();
        } catch (Exception e) {
            LOG.warnf("Could not get pods for cluster %s: %s", clusterName, e.getMessage());
            warnings.add("Could not determine ready replicas: " + e.getMessage());
            return List.of();
        }
    }

    private RoleReplicasInfo buildRoleReplicas(final List<KafkaNodePoolResponse> nodePools,
                                                final List<Pod> kafkaPods,
                                                final ProcessRoles role) {
        List<KafkaNodePoolResponse> rolePools = nodePools.stream()
            .filter(pool -> pool.roles().contains(role.toValue()))
            .toList();

        if (rolePools.isEmpty()) {
            return null;
        }

        int expected = rolePools.stream()
            .mapToInt(pool -> pool.replicas() != null ? pool.replicas() : 0)
            .sum();

        Set<String> poolNames = rolePools.stream()
            .map(KafkaNodePoolResponse::name)
            .collect(Collectors.toSet());

        int ready = (int) kafkaPods.stream()
            .filter(pod -> {
                String poolName = pod.getMetadata().getLabels().get(StrimziConstants.Labels.POOL_NAME);
                return poolNames.contains(poolName);
            })
            .filter(pod -> pod.getStatus() != null
                && KubernetesConstants.PodPhases.RUNNING.equals(pod.getStatus().getPhase())
                && pod.getStatus().getConditions() != null
                && pod.getStatus().getConditions().stream()
                .anyMatch(cond -> KubernetesConstants.Conditions.TYPE_READY.equals(cond.getType())
                    && KubernetesConstants.Conditions.STATUS_TRUE.equals(cond.getStatus())))
            .count();

        String storageType = rolePools.stream()
            .map(KafkaNodePoolResponse::storageType)
            .filter(type -> type != null && !type.equals(KubernetesConstants.UNKNOWN))
            .findFirst()
            .orElse(null);

        String storageSize = rolePools.stream()
            .map(KafkaNodePoolResponse::storageSize)
            .filter(Objects::nonNull)
            .findFirst()
            .orElse(null);

        return RoleReplicasInfo.of(expected, ready, storageType, storageSize);
    }

    private List<ConditionInfo> extractConditions(final Kafka kafka) {
        if (kafka.getStatus() == null || kafka.getStatus().getConditions() == null
            || kafka.getStatus().getConditions().isEmpty()) {
            return null;
        }
        return kafka.getStatus().getConditions().stream()
            .map(c -> ConditionInfo.of(
                c.getType(), c.getStatus(), c.getReason(),
                c.getMessage(), c.getLastTransitionTime()))
            .toList();
    }

    private List<ListenerInfo> extractListenerInfos(final Kafka kafka) {
        if (kafka.getStatus() == null || kafka.getStatus().getListeners() == null
            || kafka.getStatus().getListeners().isEmpty()) {
            return null;
        }

        Map<String, String> listenerTypesByName = buildListenerTypeMap(kafka);

        return kafka.getStatus().getListeners().stream()
            .map(listener -> {
                String bootstrapAddress = null;
                if (listener.getAddresses() != null && !listener.getAddresses().isEmpty()) {
                    ListenerAddress addr = listener.getAddresses().getFirst();
                    if (addr.getHost() != null && addr.getPort() != null) {
                        bootstrapAddress = formatHostPort(addr.getHost(), addr.getPort());
                    }
                }
                return ListenerInfo.of(
                    listener.getName(),
                    listenerTypesByName.getOrDefault(listener.getName(), KubernetesConstants.UNKNOWN),
                    bootstrapAddress);
            })
            .toList();
    }

    private static String formatHostPort(final String host, final int port) {
        if (host.contains(":")) {
            return String.format("[%s]:%d", host, port);
        }
        return String.format("%s:%d", host, port);
    }

    private boolean extractExternalAccess(final Kafka kafka) {
        if (kafka.getSpec() != null && kafka.getSpec().getKafka() != null
            && kafka.getSpec().getKafka().getListeners() != null) {
            return kafka.getSpec().getKafka().getListeners().stream()
                .anyMatch(listener -> {
                    if (listener.getType() == null) {
                        return false;
                    }
                    String type = listener.getType().toValue();
                    return !KafkaListenerType.INTERNAL.toValue().equals(type)
                        && !KafkaListenerType.CLUSTER_IP.toValue().equals(type);
                });
        }
        return false;
    }

    private List<GenericKafkaListener> specListeners(final Kafka kafka) {
        if (kafka.getSpec() != null && kafka.getSpec().getKafka() != null
            && kafka.getSpec().getKafka().getListeners() != null) {
            return kafka.getSpec().getKafka().getListeners();
        }
        return List.of();
    }

    private boolean extractAuthenticationEnabled(final Kafka kafka) {
        return specListeners(kafka).stream().anyMatch(listener -> listener.getAuth() != null);
    }

    private List<String> extractUnauthenticatedListeners(final Kafka kafka) {
        return specListeners(kafka).stream()
            .filter(listener -> listener.getAuth() == null)
            .map(GenericKafkaListener::getName)
            .toList();
    }

    private boolean extractAuthorizationEnabled(final Kafka kafka) {
        return kafka.getSpec() != null && kafka.getSpec().getKafka() != null
            && kafka.getSpec().getKafka().getAuthorization() != null;
    }

    /**
     * Resolve the authorization type configured on a Kafka cluster.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the Kafka cluster name
     * @return the authorization type (for example {@code simple}, {@code opa}, {@code keycloak},
     *         or {@code custom}), or {@code null} if authorization is not configured on the cluster
     */
    public String getAuthorizationType(final String namespace, final String clusterName) {
        Kafka kafka = findKafkaCluster(
            InputUtils.normalizeInput(namespace), InputUtils.normalizeInput(clusterName));
        if (kafka.getSpec() != null && kafka.getSpec().getKafka() != null
                && kafka.getSpec().getKafka().getAuthorization() != null) {
            return kafka.getSpec().getKafka().getAuthorization().getType();
        }
        return null;
    }

    /**
     * Find a Kafka cluster by name, with optional namespace.
     * If namespace is null, auto-discovers across all namespaces.
     * Throws if the cluster is not found or if multiple clusters with the same name exist.
     *
     * @param namespace   the namespace, or null for auto-discovery
     * @param clusterName the normalized cluster name (must not be null)
     * @return the Kafka resource
     */
    public Kafka findKafkaCluster(final String namespace, final String clusterName) {
        Kafka kafka;
        if (namespace != null) {
            kafka = k8sService.getResource(Kafka.class, namespace, clusterName);
        } else {
            kafka = findClusterInAllNamespaces(clusterName);
        }

        if (kafka == null) {
            throw McpErrors.notFoundWithListTool("Kafka cluster", clusterName, namespace, "list_kafka_clusters");
        }
        return kafka;
    }

    /**
     * Find a Kafka cluster by name across all namespaces.
     * Throws if multiple clusters with the same name exist in different namespaces.
     *
     * @param clusterName the cluster name to find
     * @return the Kafka resource, or null if not found
     */
    private Kafka findClusterInAllNamespaces(final String clusterName) {
        List<Kafka> allClusters = k8sService.queryResourcesInAnyNamespace(Kafka.class);
        List<Kafka> matching = allClusters.stream()
            .filter(kafka -> clusterName.equals(kafka.getMetadata().getName()))
            .toList();

        if (matching.isEmpty()) {
            return null;
        }

        if (matching.size() > 1) {
            List<String> namespaces = matching.stream()
                .map(kafka -> kafka.getMetadata().getNamespace())
                .distinct()
                .toList();
            throw McpErrors.ambiguous("Kafka cluster", clusterName, namespaces);
        }

        LOG.debugf("Discovered cluster %s in namespace %s",
            clusterName, matching.getFirst().getMetadata().getNamespace());
        return matching.getFirst();
    }

}
