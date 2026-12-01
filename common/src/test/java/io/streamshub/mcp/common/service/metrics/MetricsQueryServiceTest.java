/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.MetricsQueryParams;
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link MetricsQueryService}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MetricsQueryServiceTest {

    MetricsQueryServiceTest() {
        // default constructor for checkstyle
    }

    @Mock
    Instance<MetricsProvider> metricsProviderInstance;

    @Mock
    MetricsProvider metricsProvider;

    private MetricsQueryService metricsQueryService;

    @BeforeEach
    void setUp() throws Exception {
        metricsQueryService = new MetricsQueryService();
        setField(metricsQueryService, "metricsProviderInstance", metricsProviderInstance);
        setField(metricsQueryService, "providerName", "pod-scraping");
        setField(metricsQueryService, "defaultStepSeconds", 60);
        setField(metricsQueryService, "maxRangeMinutes", 10080);
        setField(metricsQueryService, "maxSamples", 10000);

        when(metricsProviderInstance.isUnsatisfied()).thenReturn(false);
        when(metricsProviderInstance.get()).thenReturn(metricsProvider);
    }

    @Test
    void supportsQueriesWithoutPodTargetsAsksTheProvider() {
        when(metricsProvider.supportsQueriesWithoutPodTargets()).thenReturn(false);
        assertFalse(metricsQueryService.supportsQueriesWithoutPodTargets());

        when(metricsProvider.supportsQueriesWithoutPodTargets()).thenReturn(true);
        assertTrue(metricsQueryService.supportsQueriesWithoutPodTargets());

        when(metricsProviderInstance.isUnsatisfied()).thenReturn(true);
        assertFalse(metricsQueryService.supportsQueriesWithoutPodTargets());
    }

    @Test
    void providerUnsatisfiedThrows() {
        when(metricsProviderInstance.isUnsatisfied()).thenReturn(true);

        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        Map<String, String> labels = Map.of("namespace", "ns");
        List<String> metrics = List.of("metric_a");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> metricsQueryService.queryMetrics(targets, labels, metrics, null, null, null, null));
        assertTrue(ex.getMessage().contains("No metrics provider configured"));
    }

    /**
     * An empty name list means "nothing resolved", never "everything". The pod-scraping provider
     * treats an empty filter as no filter, so reaching it would dump the pod's whole exposition.
     */
    @Test
    void emptyMetricNamesNeverReachesTheProvider() {
        List<MetricSample> result = metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")), Map.of("namespace", "ns"), List.of(),
            null, null, null, null);

        assertTrue(result.isEmpty());
        verify(metricsProvider, never()).queryMetrics(any(MetricsQueryParams.class));
    }

    @Test
    void instantQueryDelegatesToProvider() {
        List<MetricSample> expected = List.of(
            MetricSample.of("metric_a", Map.of("namespace", "ns"), 1.0));
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(expected);

        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("namespace", "ns");
        List<String> metrics = List.of("metric_a");

        List<MetricSample> result = metricsQueryService.queryMetrics(
            targets, labels, metrics, null, null, null, null);

        assertEquals(expected, result);

        ArgumentCaptor<MetricsQueryParams> captor = ArgumentCaptor.forClass(MetricsQueryParams.class);
        verify(metricsProvider).queryMetrics(captor.capture());
        MetricsQueryParams params = captor.getValue();
        assertFalse(params.isRangeQuery());
        assertEquals(metrics, params.metricNames());
        assertEquals(1, params.podTargets().size());
    }

    @Test
    void rangeQueryBuildsCorrectParams() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(List.of());

        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("namespace", "ns");
        List<String> metrics = List.of("metric_a");

        metricsQueryService.queryMetrics(targets, labels, metrics, 5, null, null, 30);

        ArgumentCaptor<MetricsQueryParams> captor = ArgumentCaptor.forClass(MetricsQueryParams.class);
        verify(metricsProvider).queryMetrics(captor.capture());
        MetricsQueryParams params = captor.getValue();
        assertTrue(params.isRangeQuery());
        assertNotNull(params.startTime());
        assertNotNull(params.endTime());
        assertEquals(30, params.stepSeconds());
        assertEquals(1, params.podTargets().size());
        assertEquals("pod", params.podTargets().get(0).podName());
    }

    @Test
    void rangeQueryUsesDefaultStepWhenNotProvided() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(List.of());

        metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")),
            Map.of("namespace", "ns"),
            List.of("metric_a"), 5, null, null, null);

        ArgumentCaptor<MetricsQueryParams> captor = ArgumentCaptor.forClass(MetricsQueryParams.class);
        verify(metricsProvider).queryMetrics(captor.capture());
        assertEquals(60, captor.getValue().stepSeconds());
    }

    @Test
    void queryTruncatesWhenExceedingMaxSamples() throws Exception {
        setField(metricsQueryService, "maxSamples", 100);

        List<MetricSample> largeSampleList = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            largeSampleList.add(MetricSample.of("metric_a", Map.of("pod", "pod-" + i), (double) i));
        }
        largeSampleList.add(MetricSample.of("metric_b", Map.of("pod", "pod-0"), 1.0));
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(largeSampleList);

        List<MetricSample> result = metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")),
            Map.of("namespace", "ns"),
            List.of("metric_a", "metric_b"), null, null, null, null);

        // The limit applies per metric: metric_a is cut at 100, metric_b after it survives.
        assertEquals(101, result.size());
        assertEquals("pod-0", result.get(0).labels().get("pod"));
        assertEquals("pod-99", result.get(99).labels().get("pod"));
        assertEquals("metric_b", result.get(100).name());
    }

    @Test
    void queryReturnsAllSamplesWhenUnderLimit() {
        List<MetricSample> samples = List.of(
            MetricSample.of("metric_a", Map.of("pod", "pod-0"), 1.0),
            MetricSample.of("metric_a", Map.of("pod", "pod-1"), 2.0));
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(samples);

        List<MetricSample> result = metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")),
            Map.of("namespace", "ns"),
            List.of("metric_a"), null, null, null, null);

        assertEquals(2, result.size());
    }

    @Test
    void queryReturnsAllSamplesWhenMaxSamplesZero() throws Exception {
        setField(metricsQueryService, "maxSamples", 0);

        List<MetricSample> samples = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            samples.add(MetricSample.of("metric_a", Map.of("pod", "pod-" + i), (double) i));
        }
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class)))
            .thenReturn(samples);

        List<MetricSample> result = metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")),
            Map.of("namespace", "ns"),
            List.of("metric_a"), null, null, null, null);

        assertEquals(200, result.size());
    }

    @Test
    void reachedSampleLimitIsTrueWhenResultFillsTheLimit() throws Exception {
        setField(metricsQueryService, "maxSamples", 2);
        List<MetricSample> samples = List.of(
            MetricSample.of("metric_a", Map.of("pod", "pod-0"), 1.0),
            MetricSample.of("metric_a", Map.of("pod", "pod-1"), 2.0));

        assertTrue(metricsQueryService.reachedSampleLimit(samples));
        assertEquals(2, metricsQueryService.maxSamples());
        assertFalse(metricsQueryService.reachedSampleLimit(samples.subList(0, 1)));
    }

    @Test
    void queryPassesRegexMatchersToTheProvider() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(List.of());

        metricsQueryService.queryMetrics(List.of(PodTarget.of("ns", "pod")), Map.of("namespace", "ns"),
            Map.of("request", "Produce"), List.of("metric_a"), null, null, null, null);

        ArgumentCaptor<MetricsQueryParams> params = ArgumentCaptor.forClass(MetricsQueryParams.class);
        verify(metricsProvider).queryMetrics(params.capture());
        assertEquals(Map.of("request", "Produce"), params.getValue().labelRegexMatchers());
        assertEquals(Map.of("namespace", "ns"), params.getValue().labelMatchers());
    }

    @Test
    void reachedSampleLimitIsPerMetric() throws Exception {
        setField(metricsQueryService, "maxSamples", 2);
        List<MetricSample> samples = List.of(
            MetricSample.of("metric_a", Map.of("pod", "pod-0"), 1.0),
            MetricSample.of("metric_b", Map.of("pod", "pod-0"), 2.0),
            MetricSample.of("metric_c", Map.of("pod", "pod-0"), 3.0));

        assertFalse(metricsQueryService.reachedSampleLimit(samples));
    }

    @Test
    void reachedSampleLimitIsFalseWhenUnlimited() throws Exception {
        setField(metricsQueryService, "maxSamples", 0);

        assertFalse(metricsQueryService.reachedSampleLimit(
            List.of(MetricSample.of("metric_a", Map.of("pod", "pod-0"), 1.0))));
    }

    @Test
    void providerNameReturnsConfiguredValue() {
        assertEquals("pod-scraping", metricsQueryService.providerName());
    }

    private static void setField(final Object target, final String fieldName,
                                  final Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
