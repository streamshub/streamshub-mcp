/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.metrics;

import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import io.streamshub.mcp.common.service.metrics.MetricsQueryService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.TimeRangeValidator;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.config.metrics.StrimziOperatorMetricCategories;
import io.streamshub.mcp.strimzi.dto.metrics.StrimziOperatorMetricsResponse;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.streamshub.mcp.strimzi.util.MetricNameResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
/**
 * Service for retrieving Strimzi operator metrics via pluggable providers.
 * Supports cluster operator pods and, when a cluster name is provided,
 * entity operator pods (user-operator and topic-operator).
 */
@ApplicationScoped
public class StrimziOperatorMetricsService {

    private static final Logger LOG = Logger.getLogger(StrimziOperatorMetricsService.class);
    private static final String DEFAULT_CATEGORY = StrimziOperatorMetricCategories.RECONCILIATION;

    @Inject
    MetricsQueryService metricsQueryService;

    @Inject
    StrimziOperatorService strimziOperatorService;

    StrimziOperatorMetricsService() {
        // package-private no-arg constructor for CDI
    }

    /**
     * Retrieves metrics from Strimzi operator pods.
     * When {@code clusterName} is provided, also includes entity operator
     * (user-operator and topic-operator) metrics for that cluster.
     *
     * @param namespace    the namespace (optional, null for auto-discovery)
     * @param operatorName the operator deployment name (optional, null for any operator)
     * @param clusterName  the Kafka cluster name (optional, includes entity operator metrics when set)
     * @param category     the metric category (optional, defaults to "reconciliation")
     * @param metricNames  explicit metric names (optional, merged with category)
     * @param rangeMinutes range query duration in minutes (optional, null for instant)
     * @param startTime    absolute start time in ISO 8601 format (optional, use with endTime)
     * @param endTime      absolute end time in ISO 8601 format (optional, use with startTime)
     * @param stepSeconds  range query step interval (optional, uses default)
     * @param aggregation  aggregation level (optional, defaults to "broker")
     * @return the operator metrics response
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public StrimziOperatorMetricsResponse getOperatorMetrics(final String namespace,
                                                       final String operatorName,
                                                       final String clusterName,
                                                       final String category,
                                                       final String metricNames,
                                                       final Integer rangeMinutes,
                                                       final String startTime,
                                                       final String endTime,
                                                       final Integer stepSeconds,
                                                       final String aggregation) {
        String ns = InputUtils.normalizeInput(namespace);
        String name = InputUtils.normalizeInput(operatorName);
        String cluster = InputUtils.normalizeInput(clusterName);
        String cat = InputUtils.normalizeInput(category);

        // Validate time range parameters
        TimeRangeValidator.validateTimeRangeParameters(rangeMinutes, startTime, endTime);

        // Resolve metric names from category + explicit names
        List<String> resolvedMetrics = MetricNameResolver.resolve(
            cat, metricNames, DEFAULT_CATEGORY,
            StrimziOperatorMetricCategories::resolve, StrimziOperatorMetricCategories.allCategories());
        List<String> categories = new ArrayList<>();
        if (cat != null) {
            categories.add(cat);
        }

        // Find all operator pods
        List<Pod> coPods = strimziOperatorService.findClusterOperatorPods(ns, name);
        List<Pod> eoPods = cluster != null ? strimziOperatorService.findEntityOperatorPods(ns, cluster) : List.of();
        validatePodsFound(coPods, eoPods, ns);

        // Name the operator as list_strimzi_operators does: by its Deployment. The name argument
        // only has to be a prefix of the pod names, so the pods decide when there are any. The
        // generic name is left only for the case with no Deployment-owned operator pod.
        String resolvedName = coPods.stream()
            .map(StrimziOperatorMetricsService::deploymentName)
            .filter(Objects::nonNull)
            .findFirst()
            .orElse(name != null ? name : StrimziConstants.KindValues.CLUSTER_OPERATOR);
        LOG.infof("Getting metrics for operator '%s'%s (provider=%s)",
            resolvedName,
            cluster != null ? " with entity operator for Kafka cluster '" + cluster + "'" : "",
            metricsQueryService.providerName());

        QueryResult queryResult = queryByNamespace(
            coPods, eoPods, resolvedMetrics, rangeMinutes, startTime, endTime, stepSeconds);
        List<MetricSample> samples = queryResult.samples();
        boolean truncated = queryResult.truncated();
        // The Cluster Operator and the Entity Operator expose different metrics, so each is its own peer group.
        // Without a JVM metric the Cluster Operator group is left out: the reconciliation and resource metrics
        // are registered only by the leader replica, so a standby replica returns no sample by design.
        boolean jvmRequested = resolvedMetrics.stream().anyMatch(m -> m.startsWith("jvm_"));
        List<PodTarget> coPeers = jvmRequested ? buildPodTargets(coPods, List.of()) : List.of();
        MetricsCompleteness completeness = metricsQueryService.completeness(truncated, samples,
            List.of(coPeers, buildPodTargets(List.of(), eoPods)),
            rangeMinutes, startTime, endTime);

        List<String> effectiveCategories = effectiveCategories(categories, metricNames);
        String interpretation = MetricNameResolver.alignInterpretation(
            StrimziOperatorMetricCategories.interpretation(effectiveCategories),
            samples.stream().map(MetricSample::name).toList());
        String resolvedNs = !coPods.isEmpty()
            ? coPods.getFirst().getMetadata().getNamespace()
            : eoPods.getFirst().getMetadata().getNamespace();

        String effectiveAggCat;
        if (cat != null || metricNames == null || metricNames.isBlank()) {
            effectiveAggCat = cat != null ? cat : DEFAULT_CATEGORY;
        } else {
            effectiveAggCat = null;
        }
        AggregationLevel level;
        if (effectiveAggCat != null) {
            level = AggregationLevel.resolve(aggregation, StrimziOperatorMetricCategories.maxGranularity(effectiveAggCat));
        } else {
            level = AggregationLevel.fromString(aggregation);
        }
        return StrimziOperatorMetricsResponse.of(resolvedName, cluster, resolvedNs,
            metricsQueryService.providerName(), effectiveCategories, samples, interpretation, level,
            completeness, queryResult.entityOperatorSamples());
    }

    private void validatePodsFound(final List<Pod> coPods, final List<Pod> eoPods, final String namespace) {
        if (coPods.isEmpty() && eoPods.isEmpty()) {
            throw McpErrors.notFoundWithListTool("Strimzi operator pods", null, namespace, "list_strimzi_operators");
        }
    }

    private List<PodTarget> buildPodTargets(final List<Pod> coPods, final List<Pod> eoPods) {
        List<PodTarget> targets = new ArrayList<>();
        for (Pod pod : coPods) {
            targets.add(PodTarget.of(
                pod.getMetadata().getNamespace(),
                pod.getMetadata().getName()));
        }
        for (Pod pod : eoPods) {
            targets.add(PodTarget.of(
                pod.getMetadata().getNamespace(),
                pod.getMetadata().getName(),
                StrimziConstants.EntityOperator.USER_OPERATOR_PORT,
                PodTarget.DEFAULT_PATH));
            targets.add(PodTarget.of(
                pod.getMetadata().getNamespace(),
                pod.getMetadata().getName(),
                StrimziConstants.EntityOperator.TOPIC_OPERATOR_PORT,
                PodTarget.DEFAULT_PATH));
        }
        return targets;
    }

    /**
     * Samples from one or two backend queries and whether any of them was cut at the sample limit.
     * The limit applies to each query on its own, so it cannot be judged from the concatenated list.
     */
    private record QueryResult(List<MetricSample> samples, boolean truncated, Integer entityOperatorSamples) {
    }

    /**
     * Queries CO and EO metrics separately to handle different namespaces and
     * avoid label mismatches (operator metrics don't carry strimzi_io_cluster).
     */
    private QueryResult queryByNamespace(final List<Pod> coPods, final List<Pod> eoPods,
                                         final List<String> metricNames,
                                         final Integer rangeMinutes, final String startTime,
                                         final String endTime, final Integer stepSeconds) {
        String coNamespace = !coPods.isEmpty()
            ? coPods.getFirst().getMetadata().getNamespace() : null;
        String eoNamespace = !eoPods.isEmpty()
            ? eoPods.getFirst().getMetadata().getNamespace() : null;

        boolean sameNamespace = eoPods.isEmpty() || coPods.isEmpty()
            || Objects.equals(coNamespace, eoNamespace);

        if (sameNamespace) {
            List<PodTarget> targets = buildPodTargets(coPods, eoPods);
            Map<String, String> matchers = new LinkedHashMap<>();
            matchers.put("namespace", coNamespace != null ? coNamespace : eoNamespace);
            List<Pod> operatorPods = new ArrayList<>(coPods);
            operatorPods.addAll(eoPods);
            List<MetricSample> samples = metricsQueryService.queryMetrics(
                targets, matchers, podMatcher(operatorPods), metricNames, rangeMinutes, startTime, endTime, stepSeconds);
            return new QueryResult(samples, metricsQueryService.reachedSampleLimit(samples),
                countEntityOperatorSamples(samples, eoPods));
        }

        List<MetricSample> allSamples = new ArrayList<>();

        List<PodTarget> coTargets = buildPodTargets(coPods, List.of());
        Map<String, String> coMatchers = new LinkedHashMap<>();
        coMatchers.put("namespace", coNamespace);
        List<MetricSample> coSamples = metricsQueryService.queryMetrics(
            coTargets, coMatchers, podMatcher(coPods), metricNames, rangeMinutes, startTime, endTime, stepSeconds);
        allSamples.addAll(coSamples);

        List<PodTarget> eoTargets = buildPodTargets(List.of(), eoPods);
        Map<String, String> eoMatchers = new LinkedHashMap<>();
        eoMatchers.put("namespace", eoNamespace);
        List<MetricSample> eoSamples = metricsQueryService.queryMetrics(
            eoTargets, eoMatchers, podMatcher(eoPods), metricNames, rangeMinutes, startTime, endTime, stepSeconds);
        allSamples.addAll(eoSamples);

        return new QueryResult(allSamples, metricsQueryService.reachedSampleLimit(coSamples)
            || metricsQueryService.reachedSampleLimit(eoSamples), eoSamples.size());
    }

    /**
     * Counts the samples of a combined query that came from the entity operator, by their
     * {@code pod} label.
     *
     * @return the count, 0 when there is no entity operator, or null when the samples carry no
     *         {@code pod} label to tell them apart
     */
    private static Integer countEntityOperatorSamples(final List<MetricSample> samples, final List<Pod> eoPods) {
        if (eoPods.isEmpty()) {
            return 0;
        }
        String eoPattern = podMatcher(eoPods).get("pod");
        boolean podLabelled = false;
        int count = 0;
        for (MetricSample sample : samples) {
            String pod = sample.labels() != null ? sample.labels().get("pod") : null;
            if (pod != null) {
                podLabelled = true;
                if (pod.matches(eoPattern)) {
                    count++;
                }
            }
        }
        return podLabelled || samples.isEmpty() ? count : null;
    }

    /**
     * Builds a {@code pod} regex matcher limiting a namespace query to the operator pods. Without it
     * every pod in the namespace that exports {@code jvm_*} or {@code process_*} (Kafka brokers when
     * the operator runs next to them) is counted as the operator.
     *
     * <p>Operator pods belong to Deployments, so a pod is matched by its Deployment's naming pattern
     * ({@code <deployment>-<replicaset hash>-<suffix>}) rather than by its current name: range queries
     * then still find the series of pods that were replaced during the window.</p>
     */
    static Map<String, String> podMatcher(final List<Pod> pods) {
        Set<String> patterns = new LinkedHashSet<>();
        for (Pod pod : pods) {
            patterns.add(podNamePattern(pod));
            // Kubernetes cuts generateName to 58 characters before adding the suffix, so a pod of a
            // Deployment with a long name (a long cluster name for the entity operator) has no dash
            // between hash and suffix and does not match the pattern. Its own name always matches.
            patterns.add(quoteRegex(pod.getMetadata().getName()));
        }
        return patterns.isEmpty() ? Map.of() : Map.of("pod", String.join("|", patterns));
    }

    private static String podNamePattern(final Pod pod) {
        String deployment = deploymentName(pod);
        if (deployment == null) {
            return quoteRegex(pod.getMetadata().getName());
        }
        return quoteRegex(deployment) + "-[a-z0-9]+-[a-z0-9]+";
    }

    /**
     * The name of the Deployment that owns a pod: its ReplicaSet's name without the hash suffix.
     *
     * @param pod the pod
     * @return the Deployment name, or null when the pod has no ReplicaSet owner
     */
    static String deploymentName(final Pod pod) {
        String replicaSet = pod.getMetadata().getOwnerReferences() == null ? null
            : pod.getMetadata().getOwnerReferences().stream()
                .filter(o -> "ReplicaSet".equals(o.getKind()))
                .map(OwnerReference::getName)
                .findFirst()
                .orElse(null);
        int hashStart = replicaSet != null ? replicaSet.lastIndexOf('-') : -1;
        return hashStart > 0 ? replicaSet.substring(0, hashStart) : null;
    }

    /** Escapes the regex metacharacters that can occur in a Kubernetes object name. */
    private static String quoteRegex(final String name) {
        return name.replace(".", "\\.");
    }

    /**
     * The categories actually queried: an omitted category means the default was used,
     * so the response must report it rather than an empty list.
     */
    private static List<String> effectiveCategories(final List<String> categories, final String metricNames) {
        List<String> effective = new ArrayList<>(categories);
        if (effective.isEmpty() && (metricNames == null || metricNames.isBlank())) {
            effective.add(DEFAULT_CATEGORY);
        }
        return effective;
    }

}
