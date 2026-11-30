/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.VolumeUsageResponse;
import io.streamshub.mcp.common.util.metrics.LabelValueRegex;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads how full PersistentVolumeClaims are from the kubelet's {@code kubelet_volume_stats_used_bytes}
 * and {@code kubelet_volume_stats_capacity_bytes}.
 *
 * <p>The kubelet, not an application pod, exposes these metrics, so they are only available from a
 * provider that can query without pod targets, such as a Prometheus that scrapes the kubelet. The
 * query matches only the namespace and the PVC names, because kubelet series carry no application
 * labels.</p>
 */
@ApplicationScoped
public class VolumeUsageService {

    static final String VOLUME_USED_BYTES = "kubelet_volume_stats_used_bytes";
    static final String VOLUME_CAPACITY_BYTES = "kubelet_volume_stats_capacity_bytes";
    private static final String NAMESPACE_LABEL = "namespace";
    private static final String PVC_LABEL = "persistentvolumeclaim";

    @Inject
    MetricsQueryService metricsQueryService;

    VolumeUsageService() {
    }

    /**
     * Returns how full each of the given PersistentVolumeClaims is.
     *
     * @param namespace the namespace of the PVCs
     * @param pvcNames  the PVC names
     * @return the usage per PVC; PVCs without stats are listed in {@code missing_pvcs}, with a
     *         message saying why
     */
    public VolumeUsageResponse getVolumeUsage(final String namespace, final List<String> pvcNames) {
        if (pvcNames == null || pvcNames.isEmpty()) {
            return VolumeUsageResponse.of(null, null, "No PersistentVolumeClaims to check");
        }
        List<String> requested = pvcNames.stream().sorted().toList();
        if (!metricsQueryService.supportsQueriesWithoutPodTargets()) {
            return VolumeUsageResponse.of(null, requested, "Volume usage needs a metrics provider that can query"
                + " the kubelet's kubelet_volume_stats_* (for example Prometheus); the configured provider only"
                + " scrapes application pods.");
        }

        List<MetricSample> samples = metricsQueryService.queryMetrics(List.of(),
            Map.of(NAMESPACE_LABEL, namespace), Map.of(PVC_LABEL, LabelValueRegex.anyOf(requested)),
            List.of(VOLUME_USED_BYTES, VOLUME_CAPACITY_BYTES), null, null, null, null);

        // Latest value per PVC and metric; an instant query has one sample per series anyway.
        Map<String, Map<String, MetricSample>> byPvc = new TreeMap<>();
        for (MetricSample sample : samples) {
            String pvc = sample.labels() != null ? sample.labels().get(PVC_LABEL) : null;
            if (pvc == null) {
                continue;
            }
            byPvc.computeIfAbsent(pvc, k -> new LinkedHashMap<>())
                .merge(sample.name(), sample, (a, b) -> isLater(b, a) ? b : a);
        }

        List<VolumeUsageResponse.VolumeUsage> volumes = byPvc.entrySet().stream()
            .map(e -> VolumeUsageResponse.VolumeUsage.of(e.getKey(),
                bytes(e.getValue().get(VOLUME_USED_BYTES)), bytes(e.getValue().get(VOLUME_CAPACITY_BYTES))))
            .toList();
        List<String> missing = requested.stream().filter(pvc -> !byPvc.containsKey(pvc)).toList();

        String message;
        if (volumes.isEmpty()) {
            message = "No kubelet_volume_stats_* series found for these PVCs. Check that Prometheus scrapes the"
                + " kubelet (/metrics on each node) and that the volumes are mounted.";
        } else if (!missing.isEmpty()) {
            message = String.format("Volume usage for %d of %d PVCs; no kubelet volume stats for the PVCs in"
                + " missing_pvcs", volumes.size(), requested.size());
        } else {
            message = String.format("Volume usage for %d PVCs", volumes.size());
        }
        return VolumeUsageResponse.of(volumes, missing, message);
    }

    private static boolean isLater(final MetricSample candidate, final MetricSample current) {
        return candidate.timestamp() != null
            && (current.timestamp() == null || candidate.timestamp().isAfter(current.timestamp()));
    }

    private static Long bytes(final MetricSample sample) {
        return sample != null ? Math.round(sample.value()) : null;
    }
}
