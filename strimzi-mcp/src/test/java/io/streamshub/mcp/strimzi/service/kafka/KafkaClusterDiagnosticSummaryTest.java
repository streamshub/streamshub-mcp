/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.streamshub.mcp.strimzi.dto.draincleaner.DrainCleanerReadinessResponse;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests for the Drain Cleaner part of the phase-1 triage summary built by {@link KafkaClusterDiagnosticService}.
 */
class KafkaClusterDiagnosticSummaryTest {

    private static final KafkaClusterResponse CLUSTER = new KafkaClusterResponse("my-cluster", "kafka", "Kafka",
        null, null, null, null, null, "Ready", null, null, null, null, null, null, null, null, null, null, null,
        null, null, null, null);

    private final KafkaClusterDiagnosticService service = new KafkaClusterDiagnosticService();

    KafkaClusterDiagnosticSummaryTest() {
    }

    private static DrainCleanerReadinessResponse readiness(final boolean overallReady,
                                                           final List<String> unverified) {
        return DrainCleanerReadinessResponse.of(true, true, true, "Ignore", null, "standard", null,
            null, null, "all", List.of(), overallReady, unverified);
    }

    @Test
    void testPhase1SummaryListsUnverifiedDrainCleanerChecks() {
        Map<String, Object> summary = service.buildPhase1Summary(CLUSTER, List.of(), null,
            readiness(true, List.of("TLS certificate")), null);

        assertEquals(true, summary.get("drain_cleaner_ready"));
        assertEquals(List.of("TLS certificate"), summary.get("drain_cleaner_unverified_checks"));
    }

    @Test
    @DisplayName("buildPhase1Summary_lookupsFailed_omitsDrainCleanerAndNodePoolKeys")
    void testBuildPhase1SummaryLookupsFailedOmitsDrainCleanerAndNodePoolKeys() {
        Map<String, Object> summary = service.buildPhase1Summary(CLUSTER, null, null, null, null);

        assertFalse(summary.containsKey("drain_cleaner_deployed"));
        assertFalse(summary.containsKey("drain_cleaner_ready"));
        assertFalse(summary.containsKey("node_pool_count"));
    }

    @Test
    void testPhase1SummaryOmitsUnverifiedKeyWhenAllVerified() {
        Map<String, Object> summary = service.buildPhase1Summary(CLUSTER, List.of(), null,
            readiness(true, null), null);

        assertEquals(true, summary.get("drain_cleaner_ready"));
        assertFalse(summary.containsKey("drain_cleaner_unverified_checks"));
    }

    @Test
    @DisplayName("buildPhase1Summary_drainCleanerAbsent_reportsDeployedFalse")
    void testBuildPhase1SummaryDrainCleanerAbsentReportsDeployedFalse() {
        Map<String, Object> summary = service.buildPhase1Summary(CLUSTER, List.of(), null,
            DrainCleanerReadinessResponse.notDeployed(), null);

        assertEquals(false, summary.get("drain_cleaner_deployed"));
        assertFalse(summary.containsKey("drain_cleaner_ready"));
    }
}
