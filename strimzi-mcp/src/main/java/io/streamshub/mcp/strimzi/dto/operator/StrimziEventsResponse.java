/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.dto.operator;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.streamshub.mcp.common.dto.ResourceEventsResult;

import java.time.Instant;
import java.util.List;
/**
 * Response containing Kubernetes events for a Strimzi resource
 * and its related pods (plus PVCs and node pools for Kafka clusters).
 *
 * @param resourceName the Strimzi resource name
 * @param namespace   the Kubernetes namespace
 * @param totalEvents the total number of events found
 * @param resources   events grouped by resource
 * @param timestamp   the time this result was generated
 * @param message     a human-readable summary
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StrimziEventsResponse(
    @JsonProperty("resource_name") String resourceName,
    @JsonProperty("namespace") String namespace,
    @JsonProperty("total_events") int totalEvents,
    @JsonProperty("resources") List<ResourceEventsResult> resources,
    @JsonProperty("timestamp") Instant timestamp,
    @JsonProperty("message") String message
) {

    /**
     * Creates a response with events grouped by resource.
     *
     * @param resourceName the Strimzi resource name
     * @param namespace   the Kubernetes namespace
     * @param resources   events grouped by resource
     * @return a response with event data
     */
    public static StrimziEventsResponse of(String resourceName, String namespace,
                                            List<ResourceEventsResult> resources) {
        int total = resources.stream().mapToInt(r -> r.events().size()).sum();
        long resourceCount = resources.stream().filter(r -> !r.events().isEmpty()).count();
        String msg = total > 0
            ? String.format("Found %d events across %d resources for resource '%s'",
                total, resourceCount, resourceName)
            : String.format("No events found for resource '%s'", resourceName);
        return new StrimziEventsResponse(resourceName, namespace, total, resources,
            Instant.now(), msg);
    }

    /**
     * Name the searched time window in the message of a response without events, so an empty
     * result reads as "nothing in this window" rather than "nothing ever happened". Kubernetes
     * keeps events for a limited time (one hour by default), which also bounds a search without
     * {@code sinceMinutes}.
     *
     * @param sinceMinutes the window the events were filtered to, or null when unfiltered
     * @return this response when it has events, otherwise a copy with the window in the message
     */
    public StrimziEventsResponse withWindow(final Integer sinceMinutes) {
        if (totalEvents > 0) {
            return this;
        }
        String window = sinceMinutes != null
            ? String.format(" in the last %d minute%s", sinceMinutes, sinceMinutes == 1 ? "" : "s")
            : " in the events the API server still keeps (one hour by default)";
        return new StrimziEventsResponse(resourceName, namespace, totalEvents, resources, timestamp,
            String.format("No events found for resource '%s'%s", resourceName, window));
    }

    /**
     * Creates an empty response when no events are found.
     *
     * @param resourceName the Strimzi resource name
     * @param namespace   the Kubernetes namespace
     * @return an empty response
     */
    public static StrimziEventsResponse empty(String resourceName, String namespace) {
        return new StrimziEventsResponse(resourceName, namespace, 0, List.of(),
            Instant.now(),
            String.format("No events found for resource '%s' in namespace '%s'",
                resourceName, namespace));
    }
}
