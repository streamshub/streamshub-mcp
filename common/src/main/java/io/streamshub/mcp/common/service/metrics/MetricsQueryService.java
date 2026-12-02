/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.quarkus.runtime.Startup;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.MetricsQueryParams;
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import io.streamshub.mcp.common.util.metrics.PerMetricSampleLimit;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * General-purpose metrics query service that delegates to a pluggable {@link MetricsProvider}.
 * Domain-specific services (Kafka, operator, etc.) use this service to execute metric queries
 * without needing to manage provider lookup or query parameter construction.
 */
@Startup
@ApplicationScoped
public class MetricsQueryService {

    private static final Logger LOG = Logger.getLogger(MetricsQueryService.class);
    private static final int SECONDS_PER_MINUTE = 60;

    /** Id of the pod-scraping provider ({@code mcp.metrics.provider}), which reads current values only. */
    static final String POD_SCRAPING_PROVIDER = "streamshub-pod-scraping";

    /** Values of {@code mcp.metrics.provider} served by the providers bundled with the server. */
    static final String BUNDLED_PROVIDERS = POD_SCRAPING_PROVIDER + ", streamshub-prometheus";

    /** Label that names the pod a sample came from (added at scrape time by both bundled providers). */
    private static final String POD_LABEL = "pod";

    /**
     * Most points per series a range query may return. Prometheus (and Thanos) reject a query whose
     * range divided by its step exceeds this, so such a query is refused before it is sent.
     */
    static final long MAX_POINTS_PER_SERIES = 11_000;

    @Inject
    Instance<MetricsProvider> metricsProviderInstance;

    @ConfigProperty(name = "mcp.metrics.provider", defaultValue = "streamshub-pod-scraping")
    String providerName;

    @ConfigProperty(name = "mcp.metrics.default-step-seconds", defaultValue = "60")
    int defaultStepSeconds;

    @ConfigProperty(name = "mcp.metrics.max-range-minutes", defaultValue = "10080")  // 7 days
    int maxRangeMinutes;

    @ConfigProperty(name = "mcp.metrics.max-samples", defaultValue = "10000")
    int maxSamples;

    MetricsQueryService() {
        // package-private no-arg constructor for CDI
    }

    /**
     * Validates the metrics provider configuration when the server starts (the bean is {@link Startup}),
     * so a misspelt {@code mcp.metrics.provider} is reported at boot rather than at the first metrics
     * tool call. Startup continues: tools that do not read metrics keep working.
     */
    @PostConstruct
    void validateConfiguration() {
        if (metricsProviderInstance.isUnsatisfied()) {
            LOG.errorf("%s Metrics tools fail until this is fixed.", missingProviderMessage());
        } else {
            LOG.infof("Metrics provider initialized: %s", providerName);
        }
    }

    /**
     * Returns the configured maximum number of samples a query may return for each metric name.
     *
     * @return the per-metric sample limit, or 0 or less when unlimited
     */
    public int maxSamples() {
        return maxSamples;
    }

    /**
     * Reports whether any metric in a query result was cut at the per-metric sample limit.
     * Providers stop collecting a metric at the limit, so a metric that holds exactly
     * {@code maxSamples} samples is treated as truncated: the backend may have had more.
     *
     * @param samples the raw samples returned by {@link #queryMetrics}, before any filtering
     * @return true when at least one metric reached the configured sample limit
     */
    public boolean reachedSampleLimit(final List<MetricSample> samples) {
        return PerMetricSampleLimit.reachedLimit(samples, maxSamples);
    }

    /**
     * Lists the requested pods that returned no sample, by comparing the targets with the {@code pod}
     * label of the samples. A pod is missing when its scrape failed, when the backend has no series for
     * it, or when it does not expose any of the requested metrics; the samples cannot tell these apart.
     *
     * @param podTargets the pods the query asked for
     * @param rawSamples the samples returned by {@link #queryMetrics}, before any filtering by the caller
     * @return the missing pods as {@code namespace/pod}, in target order; empty when every pod returned
     *         samples, or when no sample carries a {@code pod} label (so pods cannot be told apart)
     */
    public List<String> podsWithoutSamples(final List<PodTarget> podTargets, final List<MetricSample> rawSamples) {
        if (podTargets == null || podTargets.isEmpty() || rawSamples == null) {
            return List.of();
        }
        Set<String> seenPods = new LinkedHashSet<>();
        for (MetricSample sample : rawSamples) {
            String pod = sample.labels() != null ? sample.labels().get(POD_LABEL) : null;
            if (pod != null && !pod.isEmpty()) {
                seenPods.add(pod);
            }
        }
        if (seenPods.isEmpty()) {
            return List.of();
        }
        Set<String> missing = new LinkedHashSet<>();
        for (PodTarget target : podTargets) {
            if (!seenPods.contains(target.podName())) {
                missing.add(target.namespace() + "/" + target.podName());
            }
        }
        return List.copyOf(missing);
    }

    /**
     * Describes the gaps in a query result for the response message: the per-metric sample limit, the
     * pods that returned no sample, and a time range that the pod-scraping provider ignored.
     *
     * <p>Pods are compared within each peer group only: a pod without samples is reported when another
     * pod of its group returned samples. Pods of different kinds, such as KRaft controllers and brokers,
     * expose different metrics, so a controller without broker metrics is not a gap. A group in which no
     * pod returned samples is not reported. Missing pods are not reported for a truncated result either,
     * because the sample limit, not the pod, may have dropped them.</p>
     *
     * @param truncated    whether {@link #reachedSampleLimit} is true for the raw samples
     * @param rawSamples   the samples returned by {@link #queryMetrics}, before any filtering by the caller
     * @param peerGroups   the requested pod targets, grouped by kind
     * @param rangeMinutes the requested relative range, or null
     * @param startTime    the requested absolute start time, or null
     * @param endTime      the requested absolute end time, or null
     * @return the completeness to pass to the response factory
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public MetricsCompleteness completeness(final boolean truncated, final List<MetricSample> rawSamples,
                                            final List<List<PodTarget>> peerGroups,
                                            final Integer rangeMinutes, final String startTime,
                                            final String endTime) {
        List<String> notes = new ArrayList<>();
        if (!truncated && peerGroups != null) {
            // Counted over the groups in which some pod answered, the pods the note can speak for.
            Set<String> comparedPods = new LinkedHashSet<>();
            List<String> missing = new ArrayList<>();
            for (List<PodTarget> group : peerGroups) {
                Set<String> groupPods = new LinkedHashSet<>();
                group.forEach(t -> groupPods.add(t.namespace() + "/" + t.podName()));
                List<String> groupMissing = podsWithoutSamples(group, rawSamples);
                if (groupMissing.size() < groupPods.size()) {
                    comparedPods.addAll(groupPods);
                    missing.addAll(groupMissing);
                }
            }
            if (!missing.isEmpty()) {
                notes.add(String.format("No samples from %d of %d pods (%s): the scrape failed or the pod"
                        + " does not expose the requested metrics, so aggregated values may be incomplete.",
                    missing.size(), comparedPods.size(), String.join(", ", missing)));
            }
        }
        if (POD_SCRAPING_PROVIDER.equals(providerName())
                && (rangeMinutes != null && rangeMinutes > 0 || startTime != null && endTime != null)) {
            notes.add("The pod-scraping metrics provider returns current values only:"
                + " the requested time range was ignored.");
        }
        return new MetricsCompleteness(truncated ? maxSamples() : null, notes);
    }

    /**
     * Whether the active provider can answer a query without pod targets.
     * See {@link MetricsProvider#supportsQueriesWithoutPodTargets()}.
     *
     * @return true when label matchers alone can select the series, false for a provider that
     *         only scrapes the given pods or when no provider is configured
     */
    public boolean supportsQueriesWithoutPodTargets() {
        return !metricsProviderInstance.isUnsatisfied()
            && metricsProviderInstance.get().supportsQueriesWithoutPodTargets();
    }

    /**
     * Returns the configured metrics provider name.
     *
     * @return the provider name (e.g. "streamshub-pod-scraping", "streamshub-prometheus")
     */
    public String providerName() {
        return providerName;
    }

    /**
     * Queries metrics using the configured provider.
     *
     * @param podTargets    pod endpoints to scrape (used by pod-scraping provider)
     * @param labelMatchers label key-value pairs for Prometheus query filtering
     * @param metricNames   the metric names to retrieve
     * @param rangeMinutes  range query duration in minutes (null for instant query)
     * @param startTime     absolute start time in ISO 8601 format (null for relative or instant query)
     * @param endTime       absolute end time in ISO 8601 format (null for relative or instant query)
     * @param stepSeconds   range query step interval in seconds (null for default)
     * @return a list of metric samples matching the query
     */
    public List<MetricSample> queryMetrics(final List<PodTarget> podTargets,
                                            final Map<String, String> labelMatchers,
                                            final List<String> metricNames,
                                            final Integer rangeMinutes,
                                            final String startTime,
                                            final String endTime,
                                            final Integer stepSeconds) {
        return queryMetrics(podTargets, labelMatchers, Map.of(), metricNames,
            rangeMinutes, startTime, endTime, stepSeconds);
    }

    /**
     * Queries metrics using the configured provider, keeping only samples whose labels match the
     * given regular expressions. The filter runs in the backend where possible (PromQL {@code =~}),
     * so it narrows the result before the per-metric sample limit applies.
     *
     * @param podTargets         pod endpoints to scrape (used by pod-scraping provider)
     * @param labelMatchers      label key-value pairs for Prometheus query filtering
     * @param labelRegexMatchers label name to regular expression; a sample is kept only when the
     *                           label's value (empty when absent) fully matches
     * @param metricNames        the metric names to retrieve
     * @param rangeMinutes       range query duration in minutes (null for instant query)
     * @param startTime          absolute start time in ISO 8601 format (null for relative or instant query)
     * @param endTime            absolute end time in ISO 8601 format (null for relative or instant query)
     * @param stepSeconds        range query step interval in seconds (null for default)
     * @return a list of metric samples matching the query
     */
    @SuppressWarnings("checkstyle:ParameterNumber")
    public List<MetricSample> queryMetrics(final List<PodTarget> podTargets,
                                            final Map<String, String> labelMatchers,
                                            final Map<String, String> labelRegexMatchers,
                                            final List<String> metricNames,
                                            final Integer rangeMinutes,
                                            final String startTime,
                                            final String endTime,
                                            final Integer stepSeconds) {
        requireProvider();

        // An empty (but non-null) name list means "nothing resolved" — e.g. every name was
        // dropped as unmappable for the cluster's metrics backend. The pod-scraping provider
        // treats an empty filter as "no filter" and would return every series on the pod.
        if (metricNames != null && metricNames.isEmpty()) {
            LOG.debug("No metric names resolved for this query; returning no samples");
            return List.of();
        }

        MetricsQueryParams params = buildParams(podTargets, labelMatchers, metricNames,
            rangeMinutes, startTime, endTime, stepSeconds).withLabelRegexMatchers(labelRegexMatchers);

        // A null name list means "no name filter"; a null target list means "no pod targets".
        LOG.debugf("Querying metrics: %s metric names, %d pod targets (provider=%s)",
            metricNames != null ? String.valueOf(metricNames.size()) : "all",
            podTargets != null ? podTargets.size() : 0, providerName);

        List<MetricSample> samples = metricsProviderInstance.get().queryMetrics(params);

        // Providers already cap each metric; this guards providers that do not.
        List<MetricSample> capped = PerMetricSampleLimit.apply(samples, maxSamples);
        if (capped.size() < samples.size()) {
            LOG.warnf("Metrics query returned %d samples, kept %d after the per-metric limit of %d"
                + " (mcp.metrics.max-samples)", samples.size(), capped.size(), maxSamples);
        }
        return capped;
    }

    private void requireProvider() {
        if (metricsProviderInstance.isUnsatisfied()) {
            throw new IllegalStateException(missingProviderMessage());
        }
    }

    private String missingProviderMessage() {
        return String.format("No metrics provider configured: no provider matches mcp.metrics.provider='%s'."
            + " Set it to one of the bundled providers: %s.", providerName(), BUNDLED_PROVIDERS);
    }

    private MetricsQueryParams buildParams(final List<PodTarget> podTargets,
                                            final Map<String, String> labelMatchers,
                                            final List<String> metricNames,
                                            final Integer rangeMinutes,
                                            final String startTimeStr,
                                            final String endTimeStr,
                                            final Integer stepSeconds) {
        // Absolute time range
        if (startTimeStr != null && endTimeStr != null) {
            Instant start = InputUtils.parseIso8601(startTimeStr, "startTime");
            Instant end = InputUtils.parseIso8601(endTimeStr, "endTime");

            if (start.isAfter(end)) {
                throw McpErrors.invalidParams("startTime must be before endTime");
            }

            long durationMinutes = java.time.Duration.between(start, end).toMinutes();
            if (durationMinutes > maxRangeMinutes) {
                throw McpErrors.invalidParams(
                    "Time range exceeds maximum of " + maxRangeMinutes + " minutes ("
                        + durationMinutes + " minutes requested)");
            }

            int step = resolveStep(stepSeconds, start, end);
            return MetricsQueryParams.range(metricNames, labelMatchers, podTargets, start, end, step, maxSamples);
        }

        // Relative time range
        if (rangeMinutes != null && rangeMinutes > 0) {
            if (rangeMinutes > maxRangeMinutes) {
                throw McpErrors.invalidParams(
                    "rangeMinutes exceeds maximum of " + maxRangeMinutes + " minutes (" + rangeMinutes + " minutes requested)");
            }
            Instant end = Instant.now();
            Instant start = end.minusSeconds((long) rangeMinutes * SECONDS_PER_MINUTE);
            int step = resolveStep(stepSeconds, start, end);
            return MetricsQueryParams.range(metricNames, labelMatchers, podTargets, start, end, step, maxSamples);
        }

        // Instant query
        return MetricsQueryParams.instant(metricNames, labelMatchers, podTargets, maxSamples);
    }

    /**
     * Returns the range query step: {@code stepSeconds}, or {@code mcp.metrics.default-step-seconds}
     * when it is null. Rejects a step that is not positive, or that gives more than
     * {@value #MAX_POINTS_PER_SERIES} points per series over the range (the Prometheus limit), naming
     * the smallest step that fits.
     *
     * @param stepSeconds the requested step, or null for the default
     * @param start       the range start
     * @param end         the range end
     * @return the step in seconds
     */
    private int resolveStep(final Integer stepSeconds, final Instant start, final Instant end) {
        int step = stepSeconds != null ? stepSeconds : defaultStepSeconds;
        if (step <= 0) {
            throw McpErrors.invalidParams("stepSeconds must be a positive integer, got: " + step);
        }
        // Whole epoch seconds, as PrometheusMetricsProvider sends them
        long rangeSeconds = end.getEpochSecond() - start.getEpochSecond();
        long points = rangeSeconds / step;
        if (points > MAX_POINTS_PER_SERIES) {
            // Smallest step s with rangeSeconds / s <= MAX_POINTS_PER_SERIES (integer division, as Prometheus does).
            long minStep = rangeSeconds / (MAX_POINTS_PER_SERIES + 1) + 1;
            throw McpErrors.invalidParams(String.format(
                "stepSeconds=%d gives %d points per series over a %d-minute range; Prometheus allows at most"
                    + " %d. Use stepSeconds of at least %d, or a shorter range.",
                step, points, rangeSeconds / SECONDS_PER_MINUTE, MAX_POINTS_PER_SERIES, minStep));
        }
        return step;
    }
}
