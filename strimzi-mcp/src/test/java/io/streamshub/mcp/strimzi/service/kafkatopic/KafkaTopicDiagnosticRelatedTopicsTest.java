/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafkatopic;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.streamshub.mcp.strimzi.service.metrics.KafkaExporterMetricsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziEventsService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The related-topics step of the topic diagnostic is scoped to the resolved topic's namespace, so a
 * cluster name that exists in several namespaces does not fail the step with AMBIGUOUS.
 */
@QuarkusTest
class KafkaTopicDiagnosticRelatedTopicsTest {

    @InjectMock
    KafkaTopicService topicService;

    @InjectMock
    KafkaService kafkaService;

    @InjectMock
    StrimziEventsService eventsService;

    @InjectMock
    StrimziOperatorService operatorService;

    @InjectMock
    KafkaExporterMetricsService exporterMetricsService;

    @Inject
    KafkaTopicDiagnosticService topicDiagnosticService;

    KafkaTopicDiagnosticRelatedTopicsTest() {
    }

    @Test
    void testRelatedTopicsAreListedInTheResolvedTopicNamespace() {
        KafkaTopicResponse topic = KafkaTopicResponse.of(
            "orders", "topics-a", "my-cluster", 3, 3, "Ready", null, null, null, null, null, null, Boolean.TRUE);
        when(topicService.getTopic(isNull(), isNull(), eq("orders"))).thenReturn(topic);

        topicDiagnosticService.diagnose(null, "orders", null, null, null, null, null, null);

        verify(topicService).listTopics(eq("topics-a"), eq("my-cluster"), isNull(), isNull(), isNull(), isNull());
    }
}
