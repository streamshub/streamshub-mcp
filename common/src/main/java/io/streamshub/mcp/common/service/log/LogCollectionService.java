/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.log;

import io.fabric8.kubernetes.api.model.Pod;
import io.quarkus.runtime.Startup;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.LogFetchRequest;
import io.streamshub.mcp.common.dto.PodLogsResult;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Orchestrator for collecting logs from multiple Kubernetes pods.
 *
 * <p>Iterates pods, delegates fetching and filtering to the active
 * {@link LogCollectorProvider}, then aggregates results with error counting,
 * deduplication, and progress callbacks.</p>
 */
@Startup
@ApplicationScoped
public class LogCollectionService {

    private static final Logger LOG = Logger.getLogger(LogCollectionService.class);

    /**
     * Start of the line that opens each pod's section in collected logs: {@code === Pod: <name> ===}.
     * The response size guardrail keys its pod-aware truncation off this prefix.
     */
    public static final String POD_HEADER_PREFIX = "=== Pod: ";

    /** Values of {@code mcp.log.provider} served by the providers bundled with the server. */
    static final String BUNDLED_PROVIDERS = "streamshub-kubernetes, streamshub-loki, streamshub-opensearch";

    @Inject
    Instance<LogCollectorProvider> logProvider;

    @ConfigProperty(name = "mcp.log.provider", defaultValue = "streamshub-kubernetes")
    String providerName;

    LogCollectionService() {
    }

    /**
     * Validates the log provider configuration when the server starts (the bean is {@link Startup}),
     * so a misspelt {@code mcp.log.provider} is reported at boot rather than at the first log tool call.
     * Startup continues: tools that do not read logs keep working.
     */
    @PostConstruct
    void validateConfiguration() {
        if (logProvider.isUnsatisfied()) {
            LOG.errorf("%s Log tools fail until this is fixed.", missingProviderMessage());
        } else {
            LOG.infof("Log provider initialized: %s", providerName);
        }
    }

    private String missingProviderMessage() {
        return String.format("No log provider matches mcp.log.provider='%s'. Set it to one of the bundled"
            + " providers: %s.", providerName, BUNDLED_PROVIDERS);
    }

    private void requireProvider() {
        if (logProvider.isUnsatisfied()) {
            throw new IllegalStateException(missingProviderMessage());
        }
    }

    /**
     * Whether the active provider matches a custom {@code filter} regex against whole log lines.
     * See {@link LogCollectorProvider#matchesFilterOnWholeLines()}.
     *
     * @return true when a custom filter regex is applied to whole lines, false when the provider
     *         matches it against single words or no provider is configured
     */
    public boolean matchesFilterOnWholeLines() {
        return !logProvider.isUnsatisfied() && logProvider.get().matchesFilterOnWholeLines();
    }

    /**
     * Collect logs from a list of pods with error counting, deduplication,
     * pagination, and lifecycle callbacks.
     *
     * <p>The active {@link LogCollectorProvider} handles fetching and filtering.
     * This service handles orchestration: iterating pods, counting errors,
     * deduplicating lines, and managing callbacks.</p>
     *
     * @param namespace the namespace of the pods
     * @param pods      the list of pods to collect logs from
     * @param options   log collection params (filter, keywords, pagination, callbacks)
     * @return the aggregated, deduplicated log result
     */
    @SuppressWarnings({"checkstyle:CyclomaticComplexity", "checkstyle:NPathComplexity"})
    public PodLogsResult collectLogs(final String namespace, final List<Pod> pods,
                                     final LogCollectionParams options) {
        if (options.tailLines() <= 0) {
            throw new IllegalArgumentException("tailLines must be positive, got: " + options.tailLines());
        }
        // Once, before the pod loop: a missing provider is a configuration error, not a failure per pod.
        requireProvider();

        List<String> podNames = pods.stream()
            .map(pod -> pod.getMetadata().getName())
            .toList();

        StringBuilder allLogs = new StringBuilder();
        int errorCount = 0;
        int totalLines = 0;
        int filteredLines = 0;
        boolean hasMore = false;
        int failedPods = 0;
        // Pods grouped by failure reason, so a backend failure that hits every pod is reported once.
        Map<String, List<String>> failures = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        String filterProblem = LogFilterUtils.filterProblem(options.filter(),
            !logProvider.isUnsatisfied() && logProvider.get().evaluatesFilterInProcess());
        if (filterProblem != null) {
            warnings.add("Filter ignored: " + filterProblem + "; logs are unfiltered.");
        }

        boolean filterIgnored = false;
        int podIndex = 0;
        for (Pod pod : pods) {
            if (options.cancelCheck() != null) {
                options.cancelCheck().run();
            }
            String podName = pod.getMetadata().getName();
            podIndex++;
            try {
                LogFetchRequest request = LogFetchRequest.from(namespace, podName, options);
                String podLog;
                try {
                    podLog = logProvider.get().fetchLogs(filterIgnored ? request.withoutFilter() : request);
                } catch (LogFilterUtils.FilterEvaluationException e) {
                    filterIgnored = true;
                    LOG.warnf("Log filter ignored for pod %s: %s", podName, e.getMessage());
                    warnings.add("Filter ignored: " + e.getMessage() + "; logs are unfiltered.");
                    podLog = logProvider.get().fetchLogs(request.withoutFilter());
                }

                if (podLog != null && !podLog.isEmpty()) {
                    String trimmedLog = tailLines(podLog, options.tailLines());
                    hasMore = hasMore || trimmedLog.length() < podLog.length();
                    String[] lines = trimmedLog.split("\n");

                    totalLines += lines.length;

                    List<String> matchedLines = new ArrayList<>();
                    for (String line : lines) {
                        if (LogFilterUtils.isErrorLine(line)) {
                            errorCount++;
                        }
                        matchedLines.add(line);
                        filteredLines++;
                    }

                    if (!matchedLines.isEmpty()) {
                        allLogs.append(POD_HEADER_PREFIX).append(podName).append(" ===\n");
                        allLogs.append(deduplicateLines(matchedLines));
                    }
                }
            } catch (Exception e) {
                failedPods++;
                String reason = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                LOG.warnf("Could not retrieve logs from pod %s: %s", podName, reason);
                List<String> samePods = failures.computeIfAbsent(reason, r -> new ArrayList<>());
                allLogs.append(POD_HEADER_PREFIX).append(podName).append(" === (logs unavailable: ")
                    .append(samePods.isEmpty() ? reason : "same error as pod " + samePods.getFirst())
                    .append(")\n");
                samePods.add(podName);
            }
            if (options.progressCallback() != null) {
                options.progressCallback().onPodCompleted(podName, podIndex, pods.size());
            }
        }

        if (failedPods > 0 && failedPods == pods.size() && totalLines == 0) {
            String message;
            if (failures.size() == 1) {
                message = String.format("Failed to retrieve logs from all %d pods (%s): %s",
                    pods.size(), String.join(", ", podNames), failures.keySet().iterator().next());
            } else {
                message = String.format("Failed to retrieve logs from all %d pods: %s",
                    pods.size(), String.join("; ", failureWarnings(failures)));
            }
            throw new LogQueryException(message, null);
        }
        warnings.addAll(failureWarnings(failures));

        if (!pods.isEmpty()) {
            LogFetchRequest firstPodRequest =
                LogFetchRequest.from(namespace, pods.getFirst().getMetadata().getName(), options);
            String container = options.container();
            if (container != null && !container.isBlank() && totalLines == 0) {
                String hint = logProvider.get().emptyContainerHint(firstPodRequest);
                if (hint != null) {
                    warnings.add(hint);
                }
            }
            String note = logProvider.get().searchScopeNote(firstPodRequest);
            if (note != null) {
                warnings.add(note);
            }
        }

        return new PodLogsResult(podNames, allLogs.toString(), errorCount, totalLines, filteredLines, hasMore,
            failedPods, warnings.isEmpty() ? Collections.emptyList() : warnings);
    }

    /**
     * One warning per distinct failure reason, naming the pods it hit.
     *
     * @param failures pod names grouped by failure reason, in order of first occurrence
     * @return the warnings
     */
    private static List<String> failureWarnings(final Map<String, List<String>> failures) {
        List<String> result = new ArrayList<>();
        failures.forEach((reason, podNames) -> {
            if (podNames.size() == 1) {
                result.add(String.format("Failed to retrieve logs from pod %s: %s", podNames.getFirst(), reason));
            } else {
                result.add(String.format("Failed to retrieve logs from %d pods (%s): %s",
                    podNames.size(), String.join(", ", podNames), reason));
            }
        });
        return result;
    }

    /**
     * Extract the last {@code count} lines from a log string by scanning
     * backward for newline characters. Avoids splitting the entire string
     * into an array when only the tail is needed.
     *
     * @param log   the full log string
     * @param count the maximum number of lines to keep
     * @return the tail portion of the log, or the full log if it has fewer lines
     */
    static String tailLines(final String log, final int count) {
        int end = log.length();
        if (end > 0 && log.charAt(end - 1) == '\n') {
            end--;
        }
        int newlinesSeen = 0;
        for (int i = end - 1; i >= 0; i--) {
            if (log.charAt(i) == '\n') {
                newlinesSeen++;
                if (newlinesSeen == count) {
                    return log.substring(i + 1);
                }
            }
        }
        return log;
    }

    /**
     * Deduplicate consecutive identical log lines. When the same line appears
     * multiple times in a row, it is shown once with a {@code [repeated N times]}
     * suffix. Non-consecutive duplicates are preserved to maintain chronological order.
     *
     * @param lines the list of log lines to deduplicate
     * @return the deduplicated log output as a string
     */
    String deduplicateLines(final List<String> lines) {
        StringBuilder output = new StringBuilder();
        String previous = null;
        int count = 0;

        for (String line : lines) {
            if (line.equals(previous)) {
                count++;
            } else {
                if (previous != null) {
                    appendLine(output, previous, count);
                }
                previous = line;
                count = 1;
            }
        }
        if (previous != null) {
            appendLine(output, previous, count);
        }
        return output.toString();
    }

    private static void appendLine(final StringBuilder output, final String line, final int count) {
        output.append(line);
        if (count > 1) {
            output.append(" [repeated ").append(count).append(" times]");
        }
        output.append("\n");
    }
}
