/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.metrics;

import io.quarkiverse.mcp.server.McpException;
import io.quarkus.runtime.Startup;
import io.streamshub.mcp.common.dto.error.McpErrorCategory;
import io.streamshub.mcp.common.dto.error.McpErrorData;
import io.streamshub.mcp.common.dto.metrics.MetricSample;
import io.streamshub.mcp.common.dto.metrics.MetricsQueryParams;
import io.streamshub.mcp.common.dto.metrics.PodTarget;
import io.streamshub.mcp.common.util.metrics.MetricsCompleteness;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import static org.junit.jupiter.api.Assertions.assertNull;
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
        assertTrue(ex.getMessage().contains("mcp.metrics.provider='pod-scraping'"), ex.getMessage());
        assertTrue(ex.getMessage().contains("streamshub-pod-scraping, streamshub-prometheus"), ex.getMessage());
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
    @DisplayName("A null metric name list (no name filter) is passed to the provider instead of failing")
    void testQueryMetricsNullMetricNamesDelegatesWithoutNameFilter() {
        List<MetricSample> expected = List.of(MetricSample.of("metric_a", Map.of("namespace", "ns"), 1.0));
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(expected);

        List<MetricSample> result = metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")), Map.of("namespace", "ns"), null, null, null, null, null);

        assertEquals(expected, result);
        ArgumentCaptor<MetricsQueryParams> captor = ArgumentCaptor.forClass(MetricsQueryParams.class);
        verify(metricsProvider).queryMetrics(captor.capture());
        assertNull(captor.getValue().metricNames());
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
    @DisplayName("A step that gives more than 11,000 points is rejected with the smallest step that fits")
    void testQueryMetricsStepTooSmallForRelativeRangeThrowsInvalidParamsNamingMinimumStep() {
        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        List<String> metrics = List.of("metric_a");

        McpException ex = assertThrows(McpException.class,
            () -> metricsQueryService.queryMetrics(targets, Map.of(), metrics, 10080, null, null, 1));

        assertEquals(McpErrorCategory.INVALID_PARAMS, ((McpErrorData) ex.getData()).category());
        assertEquals("stepSeconds=1 gives 604800 points per series over a 10080-minute range; Prometheus allows"
            + " at most 11000. Use stepSeconds of at least 55, or a shorter range.", ex.getMessage());
        verify(metricsProvider, never()).queryMetrics(any(MetricsQueryParams.class));
    }

    @Test
    @DisplayName("The smallest step named in the error is accepted for the same range")
    void testQueryMetricsMinimumStepForMaximumRangeIsAccepted() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(List.of());

        metricsQueryService.queryMetrics(List.of(PodTarget.of("ns", "pod")), Map.of(), List.of("metric_a"),
            10080, null, null, 55);

        verify(metricsProvider).queryMetrics(any(MetricsQueryParams.class));
    }

    @Test
    @DisplayName("Exactly 11,000 points per series is accepted, one more is rejected")
    void testQueryMetricsAbsoluteRangeAtPointLimitAcceptsBoundary() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(List.of());
        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        List<String> metrics = List.of("metric_a");
        // 11,000 points at a 30 s step: 330,000 s = 5,500 minutes, within the 7-day range limit.
        String start = "2026-12-01T00:00:00Z";

        metricsQueryService.queryMetrics(targets, Map.of(), metrics, null, start, "2026-12-04T19:40:00Z", 30);
        McpException ex = assertThrows(McpException.class, () -> metricsQueryService.queryMetrics(
            targets, Map.of(), metrics, null, start, "2026-12-04T19:40:30Z", 30));

        verify(metricsProvider).queryMetrics(any(MetricsQueryParams.class));
        assertTrue(ex.getMessage().contains("Use stepSeconds of at least 31"), ex.getMessage());
    }

    @Test
    @DisplayName("Sub-second endpoints count whole epoch seconds, as the Prometheus provider sends them")
    void testQueryMetricsSubSecondEndpointsUseEpochSeconds() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(List.of());
        List<PodTarget> targets = List.of(PodTarget.of("ns", "pod"));
        List<String> metrics = List.of("metric_a");
        // Epoch seconds: 330,000 (11,000 points at 30 s) although the instants are 330,000.9 s apart.
        metricsQueryService.queryMetrics(targets, Map.of(), metrics, null,
            "2026-12-01T00:00:00.9Z", "2026-12-04T19:40:00.8Z", 30);
        // Epoch seconds: 330,030 (11,001 points), although the instants are only 330,029.9 s apart.
        McpException ex = assertThrows(McpException.class, () -> metricsQueryService.queryMetrics(
            targets, Map.of(), metrics, null, "2026-12-01T00:00:00.9Z", "2026-12-04T19:40:30.8Z", 30));

        verify(metricsProvider).queryMetrics(any(MetricsQueryParams.class));
        assertTrue(ex.getMessage().contains("gives 11001 points"), ex.getMessage());
    }

    @Test
    @DisplayName("The default step is accepted over the maximum range")
    void testQueryMetricsDefaultStepOverMaximumRangeIsAccepted() {
        when(metricsProvider.queryMetrics(any(MetricsQueryParams.class))).thenReturn(List.of());

        metricsQueryService.queryMetrics(List.of(PodTarget.of("ns", "pod")), Map.of(), List.of("metric_a"),
            10080, null, null, null);

        verify(metricsProvider).queryMetrics(any(MetricsQueryParams.class));
    }

    @Test
    @DisplayName("A step that is not positive is rejected")
    void testQueryMetricsZeroStepThrowsInvalidParams() {
        McpException ex = assertThrows(McpException.class, () -> metricsQueryService.queryMetrics(
            List.of(PodTarget.of("ns", "pod")), Map.of(), List.of("metric_a"), 60, null, null, 0));

        assertEquals("stepSeconds must be a positive integer, got: 0", ex.getMessage());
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

    @Test
    @DisplayName("podsWithoutSamples lists the targets whose pod label is absent from the samples")
    void testPodsWithoutSamplesListsSilentPod() {
        List<PodTarget> targets = List.of(PodTarget.of("ns", "broker-0"), PodTarget.of("ns", "broker-1"),
            PodTarget.of("ns", "broker-2"));
        List<MetricSample> samples = List.of(sample("broker-0"), sample("broker-2"));

        List<String> missing = metricsQueryService.podsWithoutSamples(targets, samples);

        assertEquals(List.of("ns/broker-1"), missing);
    }

    @Test
    @DisplayName("podsWithoutSamples reports nothing when no sample carries a pod label")
    void testPodsWithoutSamplesNoPodLabelReturnsEmpty() {
        List<PodTarget> targets = List.of(PodTarget.of("ns", "broker-0"), PodTarget.of("ns", "broker-1"));
        List<MetricSample> samples = List.of(MetricSample.of("metric_a", Map.of("kubernetes_pod_name", "broker-0"), 1.0));

        assertTrue(metricsQueryService.podsWithoutSamples(targets, samples).isEmpty());
        assertTrue(metricsQueryService.podsWithoutSamples(targets, List.of()).isEmpty());
    }

    @Test
    @DisplayName("completeness names a pod missing among peers that returned samples")
    void testCompletenessNotesBrokerMissingAmongPeers() {
        List<PodTarget> brokers = List.of(PodTarget.of("ns", "broker-0"), PodTarget.of("ns", "broker-1"));
        List<PodTarget> controllers = List.of(PodTarget.of("ns", "controller-2"));

        MetricsCompleteness result = metricsQueryService.completeness(false, List.of(sample("broker-0")),
            List.of(brokers, controllers), null, null, null);

        assertNull(result.truncatedAtLimit());
        assertEquals(1, result.notes().size());
        assertTrue(result.notes().getFirst().startsWith("No samples from 1 of 2 pods (ns/broker-1)"),
            result.notes().getFirst());
    }

    @Test
    @DisplayName("completeness ignores a peer group in which no pod returned samples")
    void testCompletenessWholeGroupSilentHasNoNote() {
        List<PodTarget> brokers = List.of(PodTarget.of("ns", "broker-0"), PodTarget.of("ns", "broker-1"));
        List<PodTarget> controllers = List.of(PodTarget.of("ns", "controller-2"), PodTarget.of("ns", "controller-3"));

        MetricsCompleteness result = metricsQueryService.completeness(false,
            List.of(sample("broker-0"), sample("broker-1")), List.of(brokers, controllers), null, null, null);

        assertEquals(MetricsCompleteness.COMPLETE, result);
    }

    @Test
    @DisplayName("completeness reports only the truncation when the sample limit was reached")
    void testCompletenessTruncatedHasNoMissingPodNote() {
        List<PodTarget> brokers = List.of(PodTarget.of("ns", "broker-0"), PodTarget.of("ns", "broker-1"));

        MetricsCompleteness result = metricsQueryService.completeness(true, List.of(sample("broker-0")),
            List.of(brokers), null, null, null);

        assertEquals(Integer.valueOf(10000), result.truncatedAtLimit());
        assertTrue(result.notes().isEmpty());
    }

    @Test
    @DisplayName("completeness says the pod-scraping provider ignored the requested range")
    void testCompletenessNotesIgnoredRangeOnPodScraping() throws Exception {
        setField(metricsQueryService, "providerName", MetricsQueryService.POD_SCRAPING_PROVIDER);

        MetricsCompleteness relative = metricsQueryService.completeness(false, List.of(), List.of(), 30, null, null);
        MetricsCompleteness absolute = metricsQueryService.completeness(false, List.of(), List.of(),
            null, "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z");
        MetricsCompleteness instant = metricsQueryService.completeness(false, List.of(), List.of(), null, null, null);

        assertEquals(List.of("The pod-scraping metrics provider returns current values only:"
            + " the requested time range was ignored."), relative.notes());
        assertEquals(relative.notes(), absolute.notes());
        assertTrue(instant.notes().isEmpty());
    }

    @Test
    @DisplayName("completeness adds no range note for a provider that serves ranges")
    void testCompletenessRangeOnPrometheusHasNoNote() throws Exception {
        setField(metricsQueryService, "providerName", "streamshub-prometheus");

        MetricsCompleteness result = metricsQueryService.completeness(false, List.of(), List.of(), 30, null, null);

        assertTrue(result.notes().isEmpty());
    }

    private static MetricSample sample(final String pod) {
        return MetricSample.of("metric_a", Map.of("namespace", "ns", "pod", pod), 1.0);
    }

    @Test
    @DisplayName("MetricsQueryService is a startup bean, so validateConfiguration runs at boot")
    void testMetricsQueryServiceIsStartupBean() {
        assertTrue(MetricsQueryService.class.isAnnotationPresent(Startup.class));
    }

    private static void setField(final Object target, final String fieldName,
                                  final Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
