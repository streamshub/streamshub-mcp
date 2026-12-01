/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service;

import org.junit.jupiter.params.provider.Arguments;

import java.util.stream.Stream;

/**
 * Real-shape Strimzi custom resources (as the API server returns them) for the paused and stale
 * reconciliation status tests of each service.
 */
public final class ReconciliationFixtures {

    private ReconciliationFixtures() {
    }

    /**
     * The cases every service must satisfy: generation, observedGeneration (null when the operator
     * never wrote it), pause annotation, ReconciliationPaused condition, expected status.
     *
     * @return the test arguments
     */
    public static Stream<Arguments> cases() {
        return Stream.of(
            Arguments.of(3L, 3L, false, false, "Ready"),
            Arguments.of(3L, 2L, false, false, "Reconciling"),
            Arguments.of(3L, null, false, false, "Ready"),
            Arguments.of(3L, 3L, true, false, "Paused"),
            Arguments.of(3L, 3L, false, true, "Paused"),
            Arguments.of(3L, 2L, true, false, "Paused"),
            Arguments.of(3L, 2L, false, true, "Paused"));
    }

    /**
     * Build the JSON of a resource in the shape the Strimzi operator writes it.
     *
     * @param kind             the Strimzi kind
     * @param name             the resource name
     * @param cluster          the {@code strimzi.io/cluster} label, or null
     * @param generation       {@code metadata.generation}
     * @param observed         {@code status.observedGeneration}, or null to omit it
     * @param pausedAnnotation whether {@code strimzi.io/pause-reconciliation=true} is set
     * @param pausedCondition  whether the operator reported a {@code ReconciliationPaused} condition
     * @return the resource JSON
     */
    public static String json(final String kind, final String name, final String cluster, final long generation,
                       final Long observed, final boolean pausedAnnotation, final boolean pausedCondition) {
        StringBuilder meta = new StringBuilder("\"name\":\"" + name + "\",\"namespace\":\"kafka\","
            + "\"generation\":" + generation);
        if (cluster != null) {
            meta.append(",\"labels\":{\"strimzi.io/cluster\":\"").append(cluster).append("\"}");
        }
        if (pausedAnnotation) {
            meta.append(",\"annotations\":{\"strimzi.io/pause-reconciliation\":\"true\"}");
        }
        String conditions = pausedCondition
            ? "{\"type\":\"ReconciliationPaused\",\"status\":\"True\","
                + "\"lastTransitionTime\":\"2026-12-01T10:00:00Z\"}"
            : "{\"type\":\"Ready\",\"status\":\"True\",\"lastTransitionTime\":\"2026-12-01T10:00:00Z\"}";
        String status = "\"conditions\":[" + conditions + "]"
            + (observed != null ? ",\"observedGeneration\":" + observed : "");
        return "{\"apiVersion\":\"kafka.strimzi.io/v1\",\"kind\":\"" + kind + "\","
            + "\"metadata\":{" + meta + "},\"spec\":{},\"status\":{" + status + "}}";
    }
}
