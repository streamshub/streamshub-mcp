/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.log;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.quarkus.arc.lookup.LookupIfProperty;
import io.streamshub.mcp.common.dto.LogFetchRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Default {@link LogCollectorProvider} implementation that reads logs directly
 * from Kubernetes pod logs via the Fabric8 client.
 *
 * <p>Active when {@code mcp.log.provider=streamshub-kubernetes} (the default).
 * Since the Kubernetes pod log API does not support server-side filtering,
 * this provider fetches raw logs and applies filter and keyword matching
 * via {@link LogFilterUtils} before returning.</p>
 */
@ApplicationScoped
@LookupIfProperty(name = "mcp.log.provider", stringValue = "streamshub-kubernetes", lookupIfMissing = true)
public class KubernetesLogProvider implements LogCollectorProvider {

    private static final Logger LOG = Logger.getLogger(KubernetesLogProvider.class);

    @Inject
    KubernetesClient kubernetesClient;

    KubernetesLogProvider() {
    }

    @Override
    public String fetchLogs(final LogFetchRequest request) {
        final String namespace = request.namespace();
        final String podName = request.podName();
        final int tailLines = request.tailLines();
        final Integer sinceSeconds = request.sinceSeconds();
        final Boolean previous = request.previous();
        final String filter = request.filter();
        final List<String> keywords = request.keywords();
        final String startTime = request.startTime();
        final String container = request.container();

        PodResource podResource = kubernetesClient.pods()
            .inNamespace(namespace)
            .withName(podName);

        if (container != null && !container.isBlank()) {
            final String trimmedContainer = container.trim();
            String rawLogs = fetchContainerLogs(podResource, trimmedContainer,
                tailLines, sinceSeconds, previous, startTime);
            return LogFilterUtils.applyFilters(rawLogs, filter, keywords);
        }

        List<String> containerNames = getContainerNames(podResource, namespace, podName);

        if (containerNames.size() <= 1) {
            String rawLogs = fetchContainerLogs(podResource, null,
                tailLines, sinceSeconds, previous, startTime);
            return LogFilterUtils.applyFilters(rawLogs, filter, keywords);
        }

        // Multi-container pod: fetch logs from each container
        int perContainerLines = Math.max(1, tailLines / containerNames.size());
        StringBuilder combined = new StringBuilder();
        for (String containerName : containerNames) {
            String containerLogs = fetchContainerLogs(podResource, containerName,
                perContainerLines, sinceSeconds, previous, startTime);
            String filtered = LogFilterUtils.applyFilters(containerLogs, filter, keywords);
            if (filtered != null && !filtered.isEmpty()) {
                combined.append("--- container: ").append(containerName).append(" ---\n");
                combined.append(filtered).append("\n");
            }
        }
        return combined.isEmpty() ? null : combined.toString();
    }

    @Override
    public boolean evaluatesFilterInProcess() {
        return true;
    }

    /**
     * Say that the window was not bounded at {@code endTime}. The Kubernetes pod log API has a start
     * ({@code sinceTime}) but no end, and {@code tailLines} keeps the newest lines, so a window that ended
     * in the past returns lines up to now and may miss the window's own lines.
     *
     * @param request the fetch request
     * @return the note, or null when the request has no {@code endTime} in the past
     */
    @Override
    public String searchScopeNote(final LogFetchRequest request) {
        if (request.endTime() == null || Boolean.TRUE.equals(request.previous())) {
            return null;
        }
        try {
            if (!Instant.parse(request.endTime()).isBefore(Instant.now())) {
                return null;
            }
        } catch (DateTimeParseException e) {
            return null;
        }
        return String.format("The Kubernetes log provider cannot stop at endTime %s: the pod log API has no end"
            + " bound, so lines logged after it up to now are included and tailLines keeps the newest of them."
            + " Narrow the window with filter or keywords, or use a log provider that bounds the end (Loki,"
            + " OpenSearch).", request.endTime());
    }

    private List<String> getContainerNames(final PodResource podResource, final String namespace,
                                           final String podName) {
        try {
            Pod pod = podResource.get();
            if (pod != null && pod.getSpec() != null && pod.getSpec().getContainers() != null) {
                List<String> names = pod.getSpec().getContainers().stream()
                    .map(Container::getName)
                    .toList();
                if (!names.isEmpty()) {
                    return names;
                }
            }
        } catch (Exception e) {
            // Falls back to the pod's default container, which fails for a multi-container pod.
            LOG.warnf("Could not list the containers of pod %s/%s, reading the default container: %s",
                namespace, podName, e.getMessage());
        }
        return List.of();
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    private String fetchContainerLogs(final PodResource podResource,
                                       final String containerName,
                                       final int tailLines,
                                       final Integer sinceSeconds,
                                       final Boolean previous,
                                       final String startTime) {
        ContainerResource resource = containerName != null
            ? podResource.inContainer(containerName)
            : podResource;

        if (Boolean.TRUE.equals(previous)) {
            return resource.terminated()
                .tailingLines(tailLines + 1)
                .getLog();
        } else if (startTime != null) {
            return resource.sinceTime(startTime)
                .tailingLines(tailLines + 1)
                .getLog();
        } else if (sinceSeconds != null) {
            return resource.sinceSeconds(sinceSeconds)
                .tailingLines(tailLines + 1)
                .getLog();
        } else {
            return resource.tailingLines(tailLines + 1).getLog();
        }
    }
}
