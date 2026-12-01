/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.service.log.LogCollectionService;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaCertificateResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterLogsResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaConnectivityDiagnosticReport;
import io.strimzi.api.kafka.model.kafka.listener.GenericKafkaListener;
import io.strimzi.api.kafka.model.kafka.listener.GenericKafkaListenerBuilder;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Step reporting of {@link KafkaConnectivityDiagnosticService}: a step with partial errors is
 * degraded, not completed.
 */
@QuarkusTest
class KafkaConnectivityDiagnosticStepsTest {

    @InjectMock
    KubernetesClient kubernetesClient;

    @InjectMock
    KafkaCertificateService certificateService;

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    LogCollectionService logCollectionService;

    @Inject
    KafkaConnectivityDiagnosticService connectivityService;

    KafkaConnectivityDiagnosticStepsTest() {
    }

    @Test
    void testCertificatesWithErrorsAreDegraded() {
        when(certificateService.getCertificates(any(), any(), any())).thenReturn(
            KafkaCertificateResponse.of("my-cluster", "kafka", null, null, List.of(), List.of(),
                List.of("Unable to read cluster certificate secret 'my-cluster-cluster-ca-cert': forbidden",
                    "Unable to read clients certificate secret 'my-cluster-clients-ca-cert': forbidden")));
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        KafkaCertificateResponse result = connectivityService.gatherCertificates(
            "kafka", "my-cluster", null, completed, degraded, failed);

        assertNotNull(result, "The certificates that could be read are still reported");
        assertTrue(completed.isEmpty(), "A step with partial errors is not completed");
        assertEquals(List.of("certificates: 2 certificate Secret(s) could not be read, see certificates.errors"),
            degraded);
        assertTrue(failed.isEmpty());
    }

    @Test
    void testCertificatesWithoutErrorsAreCompleted() {
        when(certificateService.getCertificates(any(), any(), any())).thenReturn(
            KafkaCertificateResponse.of("my-cluster", "kafka", null, null, List.of(), List.of(), List.of()));
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        connectivityService.gatherCertificates("kafka", "my-cluster", null, completed, degraded, failed);

        assertEquals(List.of("certificates"), completed);
        assertTrue(degraded.isEmpty());
    }

    @Test
    void testReportCountsDegradedSteps() {
        KafkaConnectivityDiagnosticReport report = KafkaConnectivityDiagnosticReport.of(
            null, null, null, null, null, null, null, null,
            List.of("cluster_status", "bootstrap_servers"),
            List.of("certificates: 1 certificate Secret(s) could not be read, see certificates.errors"),
            List.of());

        assertEquals("Connectivity diagnostic completed for cluster 'unknown': "
            + "2 steps succeeded, 1 steps degraded", report.message());
        assertEquals(1, report.stepsDegraded().size());
        assertNull(report.stepsFailed(), "An empty steps_failed is left out");
    }

    @Test
    void testListenerLogsAreFilteredWhenTheProviderMatchesWholeLines() {
        when(logCollectionService.matchesFilterOnWholeLines()).thenReturn(true);
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();

        LogCollectionParams params = gatherListenerLogs(completed, degraded);

        assertEquals("TLS-9093|:9093-", params.filter());
        assertEquals(List.of("cluster_logs"), completed);
        assertTrue(degraded.isEmpty());
    }

    @Test
    void testListenerLogsAreDegradedWhenTheProviderMatchesSingleWords() {
        // OpenSearch: TLS-9093 is indexed as "tls" and "9093", so the listener filter would match nothing.
        when(logCollectionService.matchesFilterOnWholeLines()).thenReturn(false);
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();

        LogCollectionParams params = gatherListenerLogs(completed, degraded);

        assertNull(params.filter(), "The keyword-only logs are collected instead of an empty result");
        assertTrue(completed.isEmpty());
        assertEquals(1, degraded.size());
        assertTrue(degraded.getFirst().startsWith("cluster_logs: not narrowed to listener 'tls'"), degraded.getFirst());
    }

    @Test
    void testDegradedStepsReachTheSamplingInput() {
        // Without the note, the analysis would read unfiltered logs as the requested listener's logs.
        List<String> degraded = List.of("cluster_logs: not narrowed to listener 'tls'");

        Map<String, Object> data = connectivityService.buildFullSummary(null, null, null, null,
            KafkaClusterLogsResponse.empty("my-cluster", "kafka"), null, "tls", degraded);

        assertEquals("tls", data.get("listener_filter"));
        assertEquals(degraded, data.get("steps_degraded"));
        assertFalse(connectivityService.buildFullSummary(null, null, null, null, null, null, "tls", List.of())
            .containsKey("steps_degraded"), "An empty steps_degraded is left out");
    }

    private LogCollectionParams gatherListenerLogs(final List<String> completed, final List<String> degraded) {
        GenericKafkaListener listener = new GenericKafkaListenerBuilder().withName("tls").withPort(9093).build();
        when(kafkaService.getClusterLogs(eq("kafka"), eq("my-cluster"), any(LogCollectionParams.class)))
            .thenReturn(KafkaClusterLogsResponse.empty("my-cluster", "kafka"));
        List<String> failed = new ArrayList<>();

        assertNotNull(connectivityService.gatherConnectivityLogs("kafka", "my-cluster", listener,
            completed, degraded, failed));

        ArgumentCaptor<LogCollectionParams> params = ArgumentCaptor.forClass(LogCollectionParams.class);
        verify(kafkaService).getClusterLogs(eq("kafka"), eq("my-cluster"), params.capture());
        assertTrue(failed.isEmpty());
        return params.getValue();
    }
}
