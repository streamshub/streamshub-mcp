/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.dto.draincleaner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests for {@link DrainCleanerReadinessResponse#readinessLabel()}.
 */
class DrainCleanerReadinessResponseTest {

    DrainCleanerReadinessResponseTest() {
    }

    static DrainCleanerReadinessResponse readiness(final boolean overallReady, final List<String> unverified) {
        return DrainCleanerReadinessResponse.of(true, true, true, "Ignore", null, "standard", null,
            null, null, "all", List.of(), overallReady, unverified);
    }

    @Test
    void testReadinessLabel() {
        assertEquals("not deployed", DrainCleanerReadinessResponse.notDeployed().readinessLabel());
        assertEquals("ready", readiness(true, null).readinessLabel());
        assertEquals("ready, unverified: TLS certificate",
            readiness(true, List.of("TLS certificate")).readinessLabel());
        assertEquals("not ready", readiness(false, List.of("TLS certificate")).readinessLabel());
    }

    @Test
    void testReadinessLabelIsNotSerialized() {
        JsonNode json = new ObjectMapper().valueToTree(readiness(true, null));

        assertFalse(json.has("readinessLabel"));
        assertFalse(json.has("readiness_label"));
    }
}
