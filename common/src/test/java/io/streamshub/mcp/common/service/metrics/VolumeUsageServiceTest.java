/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.VolumeUsageResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VolumeUsageServiceTest {

    private static final String PVC0 = "data-0-my-cluster-broker-0";
    private static final String PVC1 = "data-0-my-cluster-broker-1";

    private final MetricsQueryService metricsQueryService = Mockito.mock(MetricsQueryService.class);
    private final VolumeUsageService service = new VolumeUsageService();

    VolumeUsageServiceTest() {
    }

    @BeforeEach
    void setUp() {
        service.metricsQueryService = metricsQueryService;
        when(metricsQueryService.supportsQueriesWithoutPodTargets()).thenReturn(true);
    }

    @Test
    void providerThatOnlyScrapesPodsReportsEveryPvcMissing() {
        when(metricsQueryService.supportsQueriesWithoutPodTargets()).thenReturn(false);

        VolumeUsageResponse response = service.getVolumeUsage("kafka", List.of(PVC1, PVC0));

        assertNull(response.volumes());
        assertEquals(List.of(PVC0, PVC1), response.missingPvcs());
        assertTrue(response.hasMissingPvcs());
        assertTrue(response.message().contains("Prometheus"), response.message());
        verify(metricsQueryService, never()).queryMetrics(anyList(), anyMap(), anyMap(), anyList(),
            any(), any(), any(), any());
    }

    @Test
    void noPvcsIsNotMissingData() {
        VolumeUsageResponse response = service.getVolumeUsage("kafka", List.of());

        assertNull(response.volumes());
        assertFalse(response.hasMissingPvcs());
    }

    @Test
    void computesPercentPerPvcAndListsPvcsWithoutStats() {
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of(VolumeUsageService.VOLUME_USED_BYTES, Map.of("persistentvolumeclaim", PVC0), 25.0),
                MetricSample.of(VolumeUsageService.VOLUME_CAPACITY_BYTES, Map.of("persistentvolumeclaim", PVC0), 100.0)));

        VolumeUsageResponse response = service.getVolumeUsage("kafka", List.of(PVC0, PVC1));

        assertEquals(1, response.volumes().size());
        VolumeUsageResponse.VolumeUsage usage = response.volumes().getFirst();
        assertEquals(PVC0, usage.pvc());
        assertEquals(25L, usage.usedBytes());
        assertEquals(100L, usage.capacityBytes());
        assertEquals(25.0, usage.usagePercent());
        assertEquals(List.of(PVC1), response.missingPvcs());
        assertTrue(response.message().contains("1 of 2"), response.message());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> matchers = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> regex = ArgumentCaptor.forClass(Map.class);
        verify(metricsQueryService).queryMetrics(eq(List.of()), matchers.capture(), regex.capture(),
            eq(List.of(VolumeUsageService.VOLUME_USED_BYTES, VolumeUsageService.VOLUME_CAPACITY_BYTES)),
            isNull(), isNull(), isNull(), isNull());
        // Kubelet series have no application labels, so only the namespace and the PVC names are matched.
        assertEquals(Map.of("namespace", "kafka"), matchers.getValue());
        assertEquals(Map.of("persistentvolumeclaim", PVC0 + "|" + PVC1), regex.getValue());
    }

    @Test
    void allPvcsWithStatsHaveNoMissingList() {
        when(metricsQueryService.queryMetrics(anyList(), anyMap(), anyMap(), anyList(), any(), any(), any(), any()))
            .thenReturn(List.of(
                MetricSample.of(VolumeUsageService.VOLUME_USED_BYTES, Map.of("persistentvolumeclaim", PVC0), 25.0)));

        VolumeUsageResponse response = service.getVolumeUsage("kafka", List.of(PVC0));

        assertFalse(response.hasMissingPvcs());
        assertNull(response.volumes().getFirst().usagePercent());
        assertEquals("Volume usage for 1 PVCs", response.message());
    }
}
