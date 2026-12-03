/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.testutil;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared assertions on the step lists of diagnostic reports.
 */
public final class DiagnosticStepAssertions {

    private DiagnosticStepAssertions() {
    }

    /**
     * Asserts that a step is reported in {@code steps_failed} with its reason and not as completed.
     *
     * @param failed    the {@code steps_failed} list of the report
     * @param completed the {@code steps_completed} list of the report
     * @param step      the step name
     */
    public static void assertStepFailed(final List<String> failed, final List<String> completed,
                                        final String step) {
        assertNotNull(failed, "A failing step must be reported in steps_failed");
        assertTrue(failed.stream().anyMatch(f -> f.startsWith(step + ": ")),
            "Expected a failed '" + step + "' step with its reason, got: " + failed);
        assertFalse(completed.contains(step), "A failed step must not be reported as completed");
    }
}
