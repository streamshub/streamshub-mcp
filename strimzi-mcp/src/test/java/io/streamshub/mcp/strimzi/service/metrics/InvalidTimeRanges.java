/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.metrics;

import org.junit.jupiter.params.provider.Arguments;

import java.util.stream.Stream;

/**
 * The invalid {@code rangeMinutes} / {@code startTime} / {@code endTime} combinations that every
 * metrics service must reject with INVALID_PARAMS before it looks anything up. Used as the
 * {@code @MethodSource} of the time-range test in each metrics service test.
 */
final class InvalidTimeRanges {

    private static final String START = "2026-01-01T10:00:00Z";
    private static final String END = "2026-01-01T11:00:00Z";

    private InvalidTimeRanges() {
    }

    /**
     * Arguments: {@code rangeMinutes}, {@code startTime}, {@code endTime}, and a fragment of the
     * expected error message.
     *
     * @return the invalid combinations
     */
    static Stream<Arguments> cases() {
        return Stream.of(
            Arguments.of(30, START, END, "Cannot specify both rangeMinutes"),
            Arguments.of(null, START, null, "Both startTime and endTime must be specified"),
            Arguments.of(null, null, END, "Both startTime and endTime must be specified"),
            Arguments.of(null, END, START, "startTime must be before endTime"),
            Arguments.of(null, START, START, "startTime must be before endTime"),
            Arguments.of(0, null, null, "rangeMinutes must be a positive integer"),
            Arguments.of(-5, null, null, "rangeMinutes must be a positive integer")
        );
    }
}
