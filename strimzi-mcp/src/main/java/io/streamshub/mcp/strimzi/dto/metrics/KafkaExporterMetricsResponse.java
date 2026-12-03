/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.dto.metrics;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.streamshub.mcp.common.dto.metrics.AggregatedTimeSeries;
import io.streamshub.mcp.common.dto.metrics.AggregationLevel;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.util.metrics.CommonLabelExtractor;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Response containing metrics data from a Kafka Exporter.
 * Metrics are always grouped and aggregated into time series based on the
 * configured {@link AggregationLevel}.
 *
 * @param clusterName    the Kafka cluster name
 * @param namespace      the Kubernetes namespace
 * @param provider       the metrics provider used
 * @param categories     the metric categories requested
 * @param metricCount    the number of distinct metric names in the response
 * @param sampleCount    the total number of metric samples before aggregation
 * @param aggregation    the aggregation level used
 * @param commonLabels   labels shared by all time series (factored out to reduce response size)
 * @param timeSeries     the aggregated time series
 * @param interpretation brief guide for interpreting the returned metrics
 * @param consumerGroupsWithoutCommittedOffset consumer groups with at least one partition that has no
 *                       committed offset (lag {@code -1}); those {@code -1} values are left out when
 *                       partitions are combined; omitted at partition level and when there are none
 * @param truncated      {@code true} when the samples were cut at {@code mcp.metrics.max-samples}
 *                       and the data is incomplete; omitted otherwise
 * @param timestamp      the time this result was generated
 * @param message        a human-readable summary of the result
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record KafkaExporterMetricsResponse(
    @JsonProperty("cluster_name") String clusterName,
    @JsonProperty("namespace") String namespace,
    @JsonProperty("provider") String provider,
    @JsonProperty("categories") List<String> categories,
    @JsonProperty("metric_count") long metricCount,
    @JsonProperty("sample_count") int sampleCount,
    @JsonProperty("aggregation") String aggregation,
    @JsonProperty("common_labels") Map<String, String> commonLabels,
    @JsonProperty("time_series") List<AggregatedTimeSeries> timeSeries,
    @JsonProperty("interpretation") String interpretation,
    @JsonProperty("consumer_groups_without_committed_offset") List<String> consumerGroupsWithoutCommittedOffset,
    @JsonProperty("truncated") Boolean truncated,
    @JsonProperty("timestamp") Instant timestamp,
    @JsonProperty("message") String message
) {

    /** The Kafka Exporter metric that reports {@code -1} for a partition without a committed offset. */
    static final String CONSUMER_GROUP_LAG = "kafka_consumergroup_lag";
    private static final String CONSUMER_GROUP_LABEL = "consumergroup";

    /**
     * Creates a response with aggregated metric data.
     *
     * <p>The Kafka Exporter reports {@code kafka_consumergroup_lag = -1} for a partition that has no
     * committed offset (and leaves it out of its own {@code kafka_consumergroup_lag_sum}). Above
     * {@link AggregationLevel#PARTITION} those values would lower the combined lag (a group that never
     * committed on 12 partitions would read as {@code -12}), so they are dropped before aggregation
     * and the groups are listed in {@code consumer_groups_without_committed_offset} instead.</p>
     *
     * @param clusterName      the Kafka cluster name
     * @param namespace        the Kubernetes namespace
     * @param provider         the metrics provider name
     * @param categories       the requested categories
     * @param samples          the metric samples
     * @param interpretation   brief guide for interpreting the returned metrics
     * @param level            the aggregation level
     * @param completeness     gaps in the data (sample limit, pods without samples, ignored
     *                         range), or null when complete
     * @return a response with the aggregated metric data
     */
    public static KafkaExporterMetricsResponse of(final String clusterName, final String namespace,
                                                    final String provider, final List<String> categories,
                                                    final List<MetricSample> samples,
                                                    final String interpretation,
                                                    final AggregationLevel level,
                                                    final MetricsCompleteness completeness) {
        long metricCount = samples.stream()
            .map(MetricSample::name)
            .distinct()
            .count();

        String msg = String.format("Retrieved %d samples across %d metrics from Kafka Exporter for cluster '%s'",
            samples.size(), metricCount, clusterName);

        List<MetricSample> aggregated = samples;
        List<String> uncommittedGroups = null;
        if (level != AggregationLevel.PARTITION) {
            aggregated = samples.stream().filter(s -> !isUncommittedLag(s)).toList();
            if (aggregated.size() < samples.size()) {
                uncommittedGroups = samples.stream()
                    .filter(KafkaExporterMetricsResponse::isUncommittedLag)
                    .map(s -> s.labels() != null ? s.labels().get(CONSUMER_GROUP_LABEL) : null)
                    .filter(Objects::nonNull)
                    .distinct()
                    .sorted()
                    .toList();
                msg += ". Lag values of -1 (partitions without a committed offset) were left out of"
                    + " the combined lag, see consumer_groups_without_committed_offset";
            }
        }

        List<AggregatedTimeSeries> series = aggregated.isEmpty()
            ? List.of() : AggregatedTimeSeries.fromSamples(aggregated, level);

        CommonLabelExtractor.Result extracted = CommonLabelExtractor.extract(series);
        Map<String, String> common = extracted.commonLabels().isEmpty() ? null : extracted.commonLabels();

        return new KafkaExporterMetricsResponse(clusterName, namespace, provider, categories,
            metricCount, samples.size(), level.name().toLowerCase(Locale.ROOT),
            common, extracted.strippedSeries(), interpretation,
            uncommittedGroups == null || uncommittedGroups.isEmpty() ? null : uncommittedGroups,
            MetricsCompleteness.flag(completeness), Instant.now(),
            MetricsCompleteness.appendTo(msg, completeness));
    }

    /**
     * Creates an empty response when no metrics are available.
     *
     * @param clusterName the Kafka cluster name
     * @param namespace   the Kubernetes namespace
     * @param message     descriptive message explaining why no metrics are available
     * @return an empty response
     */
    public static KafkaExporterMetricsResponse empty(final String clusterName, final String namespace,
                                                      final String message) {
        return new KafkaExporterMetricsResponse(clusterName, namespace, null, List.of(),
            0, 0, null, null, List.of(), null, null, null, Instant.now(), message);
    }

    private static boolean isUncommittedLag(final MetricSample sample) {
        return CONSUMER_GROUP_LAG.equals(sample.name()) && sample.value() < 0;
    }
}
