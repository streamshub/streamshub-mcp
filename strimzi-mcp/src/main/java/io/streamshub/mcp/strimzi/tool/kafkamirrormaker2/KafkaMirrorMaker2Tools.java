/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.tool.kafkamirrormaker2;

import io.opentelemetry.instrumentation.annotations.WithSpan;
import io.quarkiverse.mcp.server.Cancellation;
import io.quarkiverse.mcp.server.McpException;
import io.quarkiverse.mcp.server.MetaField;
import io.quarkiverse.mcp.server.Progress;
import io.quarkiverse.mcp.server.Tool;
import io.quarkiverse.mcp.server.ToolArg;
import io.quarkiverse.mcp.server.ToolCallException;
import io.quarkiverse.mcp.server.ToolGuardrails;
import io.quarkiverse.mcp.server.WrapBusinessError;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.streamshub.mcp.common.config.ToolMetaFields;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.guardrail.ArgumentSanitizationGuardrail;
import io.streamshub.mcp.common.guardrail.GeneralRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRateLimitGuardrail;
import io.streamshub.mcp.common.guardrail.LogRedactionGuardrail;
import io.streamshub.mcp.common.guardrail.ResponseSizeLimitGuardrail;
import io.streamshub.mcp.common.observability.MeasuredTool;
import io.streamshub.mcp.common.util.TimeRangeValidator;
import io.streamshub.mcp.strimzi.config.StrimziToolResources;
import io.streamshub.mcp.strimzi.config.StrimziToolsPrompts;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2ListResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2LogsResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2PodsResponse;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.service.kafkamirrormaker2.KafkaMirrorMaker2Service;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
/**
 * MCP tools for KafkaMirrorMaker2 operations.
 */
@Singleton
@MeasuredTool
@WrapBusinessError(value = Exception.class, unless = {ToolCallException.class, McpException.class})
public class KafkaMirrorMaker2Tools {

    private static final int SECONDS_PER_MINUTE = 60;

    @Inject
    KafkaMirrorMaker2Service mirrorMakerService;

    @ConfigProperty(name = "mcp.log.tail-lines", defaultValue = "200")
    int defaultTailLines;

    KafkaMirrorMaker2Tools() {
    }

    /**
     * List KafkaMirrorMaker2 instances.
     *
     * @param namespace optional namespace filter
     * @return list of MM2 summary responses
     */
    @RunOnVirtualThread
    @WithSpan("tool.list_kafka_mirror_makers")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.LIST)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_MIRROR_MAKER_2)
    @Tool(
        name = "list_kafka_mirror_makers",
        structuredContent = true,
        description = "List KafkaMirrorMaker2 instances with status, replicas,"
            + " source/target cluster aliases and each cluster's bootstrap servers."
            + " Optionally filter by namespace.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { GeneralRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaMirrorMaker2ListResponse listKafkaMirrorMakers(
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        List<KafkaMirrorMaker2Response> items = mirrorMakerService.listMirrorMakers(namespace);
        return KafkaMirrorMaker2ListResponse.of(items);
    }

    /**
     * Get a specific KafkaMirrorMaker2 instance.
     *
     * @param mirrorMakerName the MM2 name
     * @param namespace       optional namespace
     * @return the detailed MM2 response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_mirror_maker")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_MIRROR_MAKER_2)
    @Tool(
        name = "get_kafka_mirror_maker",
        structuredContent = true,
        description = "Get detailed KafkaMirrorMaker2 information including"
            + " mirror configurations, cluster connections, connector statuses,"
            + " and replication topic/group patterns.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { GeneralRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaMirrorMaker2Response getKafkaMirrorMaker(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.MIRROR_MAKER_NAME_DESC
        ) final String mirrorMakerName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return mirrorMakerService.getMirrorMaker(namespace, mirrorMakerName);
    }

    /**
     * Get pods for a KafkaMirrorMaker2 instance.
     *
     * @param mirrorMakerName the MM2 name
     * @param namespace       optional namespace
     * @return the pods response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_mirror_maker_pods")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.GET)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_MIRROR_MAKER_2)
    @Tool(
        name = "get_kafka_mirror_maker_pods",
        structuredContent = true,
        description = "Get pod summaries for a KafkaMirrorMaker2 instance"
            + " with phase, readiness, restart counts, and age.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { GeneralRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaMirrorMaker2PodsResponse getKafkaMirrorMakerPods(
        @NotBlank @ToolArg(
            description = StrimziToolsPrompts.MIRROR_MAKER_NAME_DESC
        ) final String mirrorMakerName,
        @ToolArg(
            description = StrimziToolsPrompts.NS_DESC,
            required = false
        ) final String namespace
    ) {
        return mirrorMakerService.getMirrorMakerPods(namespace, mirrorMakerName);
    }

    /**
     * Get logs from KafkaMirrorMaker2 pods.
     *
     * @param mirrorMakerName the MM2 name
     * @param namespace       optional namespace
     * @param filter          optional log filter
     * @param keywords        optional keywords
     * @param sinceMinutes    optional time window
     * @param startTime       optional absolute start time
     * @param endTime         optional absolute end time
     * @param tailLines       optional line count
     * @param previous        optional previous container flag
     * @param container       optional container name to narrow log collection
     * @param progress        MCP progress tracking
     * @param cancellation    MCP cancellation checking
     * @return the logs response
     */
    @RunOnVirtualThread
    @WithSpan("tool.get_kafka_mirror_maker_logs")
    @MetaField(name = ToolMetaFields.TYPE, value = ToolMetaFields.Types.LOGS)
    @MetaField(name = ToolMetaFields.RESOURCE, value = StrimziToolResources.KAFKA_MIRROR_MAKER_2)
    @Tool(
        name = "get_kafka_mirror_maker_logs",
        structuredContent = true,
        description = "Get logs from KafkaMirrorMaker2 pods with error analysis."
            + " Supports filtering, time ranges, and keyword search.",
        annotations = @Tool.Annotations(
            readOnlyHint = true,
            destructiveHint = false,
            idempotentHint = true,
            openWorldHint = false
        )
    )
    @ToolGuardrails(
        input  = { LogRateLimitGuardrail.class, ArgumentSanitizationGuardrail.class },
        output = { LogRedactionGuardrail.class, ResponseSizeLimitGuardrail.class })
    public KafkaMirrorMaker2LogsResponse getKafkaMirrorMakerLogs(
        @NotBlank @ToolArg(description = StrimziToolsPrompts.MIRROR_MAKER_NAME_DESC) final String mirrorMakerName,
        @ToolArg(description = StrimziToolsPrompts.NS_DESC, required = false) final String namespace,
        @ToolArg(description = StrimziToolsPrompts.LOG_FILTER_DESC, required = false) final String filter,
        @ToolArg(description = StrimziToolsPrompts.KEYWORDS_DESC, required = false) final List<String> keywords,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.SINCE_MINUTES_DESC, required = false) final Integer sinceMinutes,
        @ToolArg(description = StrimziToolsPrompts.START_TIME_DESC, required = false) final String startTime,
        @ToolArg(description = StrimziToolsPrompts.END_TIME_DESC, required = false) final String endTime,
        @Min(1) @ToolArg(description = StrimziToolsPrompts.TAIL_LINES_DESC, required = false) final Integer tailLines,
        @ToolArg(description = StrimziToolsPrompts.PREVIOUS_DESC, required = false) final Boolean previous,
        @ToolArg(description = StrimziToolsPrompts.CONTAINER_DESC, required = false) final String container,
        final Progress progress,
        final Cancellation cancellation
    ) {
        TimeRangeValidator.validateTimeRangeParameters(sinceMinutes, startTime, endTime);
        LogCollectionParams options = LogCollectionParams.builder(tailLines != null ? tailLines : defaultTailLines)
            .filter(filter)
            .keywords(keywords)
            .sinceSeconds(sinceMinutes != null ? sinceMinutes * SECONDS_PER_MINUTE : null)
            .startTime(startTime)
            .endTime(endTime)
            .previous(Boolean.TRUE.equals(previous))
            .container(container)
            .cancelCheck(cancellation::skipProcessingIfCancelled)
            .progressCallback(progress.token().isPresent()
                ? (podName, completed, total) -> progress.notificationBuilder()
                    .setProgress(completed).setTotal(total)
                    .setMessage(String.format("Collecting logs from pod %s (%d/%d)", podName, completed, total))
                    .build().sendAndForget()
                : null)
            .build();
        return mirrorMakerService.getMirrorMakerLogs(namespace, mirrorMakerName, options);
    }
}
