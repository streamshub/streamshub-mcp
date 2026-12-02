/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.metrics;

import io.fabric8.kubernetes.api.model.Pod;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.service.metrics.MetricsQueryService;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.TimeRangeValidator;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.config.metrics.KafkaBridgeMetricCategories;
import io.streamshub.mcp.strimzi.dto.metrics.KafkaBridgeMetricsResponse;
import io.streamshub.mcp.strimzi.service.kafkabridge.KafkaBridgeService;
import io.streamshub.mcp.strimzi.util.MetricNameResolver;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.bridge.KafkaBridge;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
/**
 * Service for retrieving KafkaBridge metrics via pluggable providers.
 * KafkaBridge exposes HTTP request metrics, Kafka producer/consumer metrics,
 * and JVM metrics — distinct from Kafka broker JMX metrics.
 */
@ApplicationScoped
public class KafkaBridgeMetricsService {

    private static final Logger LOG = Logger.getLogger(KafkaBridgeMetricsService.class);
    private static final String DEFAULT_CATEGORY = KafkaBridgeMetricCategories.HTTP;

    @Inject
    KubernetesResourceService k8sService;

    @Inject
    MetricsQueryService metricsQueryService;

    @Inject
    KafkaBridgeService kafkaBridgeService;

    KafkaBridgeMetricsService() {
    }

    /**
     * Retrieves metrics from KafkaBridge pods.
     *
     * @param namespace    the namespace (optional, null for auto-discovery)
     * @param bridgeName   the KafkaBridge name (required)
     * @param category     the metric category (optional, defaults to "http")
     * @param metricNames  explicit metric names (optional, merged with category)
     * @param rangeMinutes range query duration in minutes (optional, null for instant)
     * @param startTime    absolute start time in ISO 8601 format (optional, use with endTime)
     * @param endTime      absolute end time in ISO 8601 format (optional, use with startTime)
     * @param stepSeconds  range query step interval (optional, uses default)
     * @param aggregation  aggregation level (optional, defaults to "broker")
     * @return the KafkaBridge metrics response
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public KafkaBridgeMetricsResponse getKafkaBridgeMetrics(final String namespace,
                                                              final String bridgeName,
                                                              final String category,
                                                              final String metricNames,
                                                              final Integer rangeMinutes,
                                                              final String startTime,
                                                              final String endTime,
                                                              final Integer stepSeconds,
                                                              final String aggregation) {
        String ns = InputUtils.normalizeInput(namespace);
        String name = InputUtils.normalizeInput(bridgeName);
        String cat = InputUtils.normalizeInput(category);

        if (name == null) {
            throw McpErrors.invalidParams("KafkaBridge name is required");
        }

        TimeRangeValidator.validateTimeRangeParameters(rangeMinutes, startTime, endTime);

        List<String> resolvedMetrics = MetricNameResolver.resolve(
            cat, metricNames, DEFAULT_CATEGORY,
            KafkaBridgeMetricCategories::resolve, KafkaBridgeMetricCategories.allCategories());
        List<String> categories = new ArrayList<>();
        if (cat != null) {
            categories.add(cat);
        }

        KafkaBridge bridge = kafkaBridgeService.findKafkaBridge(ns, name);
        String resolvedNs = bridge.getMetadata().getNamespace();

        LOG.infof("Getting KafkaBridge metrics for bridge '%s' in namespace '%s' (provider=%s)",
            name, resolvedNs, metricsQueryService.providerName());

        List<Pod> pods = k8sService.queryResourcesByLabel(
                Pod.class, resolvedNs, ResourceLabels.STRIMZI_CLUSTER_LABEL, name)
            .stream()
            .filter(pod -> {
                Map<String, String> labels = pod.getMetadata().getLabels();
                if (labels == null) {
                    return false;
                }
                String componentType = labels.get(ResourceLabels.STRIMZI_COMPONENT_TYPE_LABEL);
                return StrimziConstants.ComponentTypes.KAFKA_BRIDGE.equals(componentType);
            })
            .toList();

        LOG.debugf("Found %d KafkaBridge pod(s) for bridge '%s': %s",
            pods.size(), name,
            pods.stream().map(p -> p.getMetadata().getName()).toList());

        if (pods.isEmpty()) {
            return KafkaBridgeMetricsResponse.empty(name, resolvedNs,
                String.format("No KafkaBridge pods found for bridge '%s' in namespace '%s'",
                    name, resolvedNs));
        }

        List<PodTarget> podTargets = pods.stream()
            .map(pod -> PodTarget.of(
                pod.getMetadata().getNamespace(),
                pod.getMetadata().getName(),
                StrimziConstants.KafkaBridge.MANAGEMENT_PORT,
                PodTarget.DEFAULT_PATH))
            .toList();

        Map<String, String> labelMatchers = new LinkedHashMap<>();
        labelMatchers.put("namespace", resolvedNs);
        labelMatchers.put("strimzi_io_cluster", name);

        List<MetricSample> samples = metricsQueryService.queryMetrics(podTargets, labelMatchers,
            // Other components of the cluster share metric names (jvm_*, process_*); keep only this one.
            ComponentScope.matchers("strimzi_io_component_type", StrimziConstants.ComponentTypes.KAFKA_BRIDGE),
            resolvedMetrics, rangeMinutes, startTime, endTime, stepSeconds);
        boolean truncated = metricsQueryService.reachedSampleLimit(samples);
        MetricsCompleteness completeness = metricsQueryService.completeness(
            truncated, samples, List.of(podTargets), rangeMinutes, startTime, endTime);

        List<String> effectiveCategories = new ArrayList<>(categories);
        if (effectiveCategories.isEmpty() && (metricNames == null || metricNames.isBlank())) {
            effectiveCategories.add(DEFAULT_CATEGORY);
        }
        String interpretation = MetricNameResolver.alignInterpretation(
            KafkaBridgeMetricCategories.interpretation(effectiveCategories),
            samples.stream().map(MetricSample::name).toList());

        String effectiveAggCat;
        if (cat != null || metricNames == null || metricNames.isBlank()) {
            effectiveAggCat = cat != null ? cat : DEFAULT_CATEGORY;
        } else {
            effectiveAggCat = null;
        }
        AggregationLevel level;
        if (effectiveAggCat != null) {
            level = AggregationLevel.resolve(aggregation, KafkaBridgeMetricCategories.maxGranularity(effectiveAggCat));
        } else {
            level = AggregationLevel.fromString(aggregation);
        }
        return KafkaBridgeMetricsResponse.of(name, resolvedNs,
            metricsQueryService.providerName(), effectiveCategories, samples, interpretation, level,
            completeness);
    }
}
