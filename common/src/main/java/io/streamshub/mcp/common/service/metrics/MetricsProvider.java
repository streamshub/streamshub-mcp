/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.MetricsQueryParams;

import java.util.List;

/**
 * Interface for metrics retrieval providers.
 * Implementations handle specific backends such as pod scraping or Prometheus.
 */
public interface MetricsProvider {

    /**
     * Queries metrics according to the given parameters.
     *
     * @param params the query parameters including metric names, labels, and pod targets
     * @return a list of metric samples matching the query
     */
    List<MetricSample> queryMetrics(MetricsQueryParams params);

    /**
     * Whether the provider can answer a query from label matchers alone, without pod targets,
     * for example for metrics that no Kafka pod exposes, such as the kubelet's volume stats.
     * A provider that only scrapes the given pods returns false.
     *
     * @return true when a query without pod targets can return samples (the default)
     */
    default boolean supportsQueriesWithoutPodTargets() {
        return true;
    }
}
