/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterPodsResponse;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests how the combined node pools and pods step of the upgrade readiness workflow is recorded:
 * completed when both halves arrived, degraded when only one did, failed when neither did.
 */
class UpgradeReadinessNodePoolsAndPodsStepTest {

    private final UpgradeReadinessDiagnosticService service = new UpgradeReadinessDiagnosticService();

    UpgradeReadinessNodePoolsAndPodsStepTest() {
    }

    @Test
    @DisplayName("recordNodePoolsAndPodsStep_bothGathered_recordsCompleted")
    void testRecordNodePoolsAndPodsStepBothGatheredRecordsCompleted() {
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        service.recordNodePoolsAndPodsStep(List.of(), mock(KafkaClusterPodsResponse.class),
            List.of(), completed, degraded, failed);

        assertEquals(List.of("node_pools_and_pods"), completed);
        assertTrue(degraded.isEmpty());
        assertTrue(failed.isEmpty());
    }

    @Test
    @DisplayName("recordNodePoolsAndPodsStep_podsMissing_recordsDegradedWithReason")
    void testRecordNodePoolsAndPodsStepPodsMissingRecordsDegradedWithReason() {
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        service.recordNodePoolsAndPodsStep(List.of(), null,
            List.of("pods unavailable: 403 Forbidden"), completed, degraded, failed);

        assertTrue(completed.isEmpty());
        assertEquals(List.of("node_pools_and_pods: pods unavailable: 403 Forbidden"), degraded);
        assertTrue(failed.isEmpty());
    }

    @Test
    @DisplayName("recordNodePoolsAndPodsStep_neitherGathered_recordsFailedWithBothReasons")
    void testRecordNodePoolsAndPodsStepNeitherGatheredRecordsFailedWithBothReasons() {
        List<String> completed = new ArrayList<>();
        List<String> degraded = new ArrayList<>();
        List<String> failed = new ArrayList<>();

        service.recordNodePoolsAndPodsStep(null, null,
            List.of("node pools unavailable: 403", "pods unavailable: timeout"), completed, degraded, failed);

        assertTrue(completed.isEmpty());
        assertTrue(degraded.isEmpty());
        assertEquals(List.of("node_pools_and_pods: node pools unavailable: 403; pods unavailable: timeout"), failed);
    }

    @Test
    @DisplayName("gatherNodePoolsData_lookupFails_returnsNullAndReportsReason")
    void testGatherNodePoolsDataLookupFailsReturnsNullAndReportsReason() {
        KafkaNodePoolService nodePoolService = mock(KafkaNodePoolService.class);
        when(nodePoolService.listNodePools(anyString(), anyString())).thenThrow(new RuntimeException("403 Forbidden"));
        service.nodePoolService = nodePoolService;
        List<String> reasons = new ArrayList<>();

        List<KafkaNodePoolResponse> result = service.gatherNodePoolsData("kafka", "c", reasons);

        assertNull(result);
        assertEquals(List.of("node pools unavailable: 403 Forbidden"), reasons);
    }
}
