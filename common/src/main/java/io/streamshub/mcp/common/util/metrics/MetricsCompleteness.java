/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util.metrics;

import java.util.List;

/**
 * What a metrics response must tell the caller about gaps in its data: the per-metric sample limit
 * that cut it, and notes such as pods that returned no samples or a time range the provider ignored.
 * Built by {@code MetricsQueryService.completeness}; the response factories accept null for a
 * complete result without notes.
 *
 * @param truncatedAtLimit the sample limit that was reached, or null when no metric was cut
 * @param notes            sentences appended to the response message, in order; never null
 */
public record MetricsCompleteness(Integer truncatedAtLimit, List<String> notes) {

    /** A complete result without notes. */
    public static final MetricsCompleteness COMPLETE = new MetricsCompleteness(null, List.of());

    /**
     * Creates the completeness of a result.
     *
     * @param truncatedAtLimit the sample limit that was reached, or null when no metric was cut
     * @param notes            sentences appended to the response message; null for none
     */
    public MetricsCompleteness {
        notes = notes != null ? List.copyOf(notes) : List.of();
    }

    /**
     * Completeness of a result cut at the per-metric sample limit, without other notes.
     *
     * @param limit the sample limit that was reached
     * @return the completeness
     */
    public static MetricsCompleteness truncatedAt(final int limit) {
        return new MetricsCompleteness(limit, List.of());
    }

    /**
     * Value of a response's {@code truncated} flag.
     *
     * @param completeness the completeness, or null for a complete result
     * @return {@code Boolean.TRUE} when truncated, otherwise null so the flag is omitted
     */
    public static Boolean flag(final MetricsCompleteness completeness) {
        return MetricTruncation.flag(completeness != null ? completeness.truncatedAtLimit() : null);
    }

    /**
     * Appends the truncation note, then the other notes, to a response message.
     *
     * @param message      the response message
     * @param completeness the completeness, or null for a complete result
     * @return the message followed by every applicable note
     */
    public static String appendTo(final String message, final MetricsCompleteness completeness) {
        if (completeness == null) {
            return message;
        }
        StringBuilder result = new StringBuilder(
            MetricTruncation.appendNote(message, completeness.truncatedAtLimit()));
        for (String note : completeness.notes()) {
            if (!result.isEmpty() && ".!?".indexOf(result.charAt(result.length() - 1)) < 0) {
                result.append('.');
            }
            result.append(' ').append(note);
        }
        return result.toString();
    }
}
