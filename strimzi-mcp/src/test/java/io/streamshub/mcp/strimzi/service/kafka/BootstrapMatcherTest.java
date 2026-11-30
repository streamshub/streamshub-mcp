/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.ListenerInfo;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response.ClusterInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link BootstrapMatcher}: bootstrap addresses are resolved the way cluster DNS resolves them.
 */
class BootstrapMatcherTest {

    private static final BootstrapMatcher MATCHER = BootstrapMatcher.forCluster(cluster("my-cluster", "kafka", List.of(
        ListenerInfo.of("plain", "internal", "my-cluster-kafka-bootstrap.kafka.svc:9092"),
        ListenerInfo.of("int", "cluster-ip", "my-cluster-kafka-int-bootstrap.kafka.svc:9095"),
        ListenerInfo.of("route", "route", "bootstrap.example.com:443"),
        ListenerInfo.of("np", "nodeport", "10.0.0.5:31092"),
        ListenerInfo.of("lb", "loadbalancer", "[fd00::1]:9094"),
        ListenerInfo.of("pending", "loadbalancer", null))));

    BootstrapMatcherTest() {
    }

    private static KafkaClusterResponse cluster(final String name, final String namespace,
                                                final List<ListenerInfo> listeners) {
        return new KafkaClusterResponse(name, namespace, "Kafka", null, null, null, null, null, null,
            null, listeners, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static KafkaMirrorMaker2Response mm2(final String namespace, final ClusterInfo... clusters) {
        return KafkaMirrorMaker2Response.summary("mm2", namespace, "Ready", null, null, null,
            List.of(clusters), null, null);
    }

    @Test
    void testUnqualifiedServiceResolvesInClientNamespace() {
        assertTrue(MATCHER.matches("kafka", "my-cluster-kafka-bootstrap:9092"));
        assertFalse(MATCHER.matches("other", "my-cluster-kafka-bootstrap:9092"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"my-cluster-kafka-bootstrap.kafka:9092", "my-cluster-kafka-bootstrap.kafka.svc:9092",
        "my-cluster-kafka-bootstrap.kafka.svc.cluster.local:9092",
        "my-cluster-kafka-bootstrap.kafka.svc.corp.example:9092"})
    void testQualifiedServiceResolvesInNamedNamespace(final String address) {
        assertTrue(MATCHER.matches("other", address));
    }

    @Test
    void testQualifiedServiceInAnotherNamespaceDoesNotMatch() {
        assertFalse(MATCHER.matches("kafka", "my-cluster-kafka-bootstrap.other.svc:9092"));
        assertFalse(MATCHER.matches("kafka", "my-cluster-kafka-bootstrap.other:9092"));
    }

    @Test
    void testServiceNamesAreComparedWhole() {
        BootstrapMatcher a = BootstrapMatcher.forCluster(cluster("a", "kafka", List.of()));

        assertFalse(a.matches("kafka", "my-a-kafka-bootstrap:9092"));
        assertFalse(a.matches("kafka", "a-kafka-bootstrap-old:9092"));
        assertTrue(a.matches("kafka", "a-kafka-bootstrap:9092"));
    }

    @Test
    void testListenerServiceFromStatusMatches() {
        assertTrue(MATCHER.matches("kafka", "my-cluster-kafka-int-bootstrap:9095"));
        assertFalse(MATCHER.matches("other", "my-cluster-kafka-int-bootstrap:9095"));
    }

    @Test
    void testExternalEndpointMatchesHostAndPort() {
        assertTrue(MATCHER.matches("anywhere", "BOOTSTRAP.example.com.:443"));
        assertTrue(MATCHER.matches("anywhere", "bootstrap.example.com"));
        assertFalse(MATCHER.matches("anywhere", "bootstrap.example.com:9094"));
        assertFalse(MATCHER.matches("anywhere", "other.example.com:443"));
        assertTrue(MATCHER.matches("anywhere", "10.0.0.5:31092"));
        assertFalse(MATCHER.matches("anywhere", "10.0.0.5:31093"));
        assertTrue(MATCHER.matches("anywhere", "[FD00::1]:9094"));
        assertFalse(MATCHER.matches("anywhere", "[fd00::2]:9094"));
    }

    @Test
    void testAnyEntryInListMatches() {
        assertTrue(MATCHER.matches("kafka", " other:9092 ,  my-cluster-kafka-bootstrap:9092 "));
        assertFalse(MATCHER.matches("kafka", "other:9092,another:9092"));
    }

    @Test
    void testNullBlankAndMalformedDoNotMatch() {
        assertFalse(MATCHER.matches("kafka", null));
        assertFalse(MATCHER.matches("kafka", " "));
        assertFalse(MATCHER.matches("kafka", ",,"));
        assertFalse(MATCHER.matches("kafka", "my-cluster-kafka-bootstrap:notaport"));
        assertFalse(MATCHER.matches("kafka", "[fd00::1"));
        assertFalse(MATCHER.matches(null, "my-cluster-kafka-bootstrap:9092"));
    }

    @Test
    void testHostsWithEmptyLabelsDoNotMatchAndDoNotThrow() {
        assertFalse(MATCHER.matches("kafka", ".:9092"));
        assertFalse(MATCHER.matches("kafka", "..:9092"));
        assertFalse(MATCHER.matches("kafka", "...:9092"));
        assertFalse(MATCHER.matches("kafka", "my-cluster-kafka-bootstrap..kafka.svc:9092"));
        assertFalse(MATCHER.matches("kafka", ".my-cluster-kafka-bootstrap:9092"));
    }

    @Test
    void testNodePortHostIsExternalEvenWhenItLooksLikeAServiceName() {
        BootstrapMatcher a = BootstrapMatcher.forCluster(cluster("a", "kafka", List.of(
            ListenerInfo.of("np", "nodeport", "kind-control-plane:31092"))));
        BootstrapMatcher b = BootstrapMatcher.forCluster(cluster("b", "kafka", List.of(
            ListenerInfo.of("np", "nodeport", "kind-control-plane:31093"))));

        assertTrue(a.matches("kafka", "kind-control-plane:31092"));
        assertFalse(b.matches("kafka", "kind-control-plane:31092"));
        assertTrue(a.matches("other", "kind-control-plane:31092"));
    }

    @Test
    void testNodePortTwoLabelHostKeepsPortCheck() {
        BootstrapMatcher lab = BootstrapMatcher.forCluster(cluster("c", "lab", List.of(
            ListenerInfo.of("np", "nodeport", "worker-1.lab:31096"))));

        assertTrue(lab.matches("anywhere", "worker-1.lab:31096"));
        assertFalse(lab.matches("anywhere", "worker-1.lab:31097"));
    }

    @Test
    void testMirrorMakerMatchesByAnyClusterBootstrap() {
        assertTrue(MATCHER.matches(mm2("strimzi-mirror-maker",
            new ClusterInfo("target", "target-kafka-bootstrap:9092", null, null),
            new ClusterInfo("source", "my-cluster-kafka-bootstrap.kafka.svc:9093", null, true))));
        assertFalse(MATCHER.matches(mm2("strimzi-mirror-maker",
            new ClusterInfo("target", "target-kafka-bootstrap:9092", null, null))));
    }

    @Test
    void testMirrorMakerUnqualifiedAddressResolvesInMirrorMakerNamespace() {
        assertFalse(MATCHER.matches(mm2("strimzi-mirror-maker",
            new ClusterInfo("source", "my-cluster-kafka-bootstrap:9092", null, null))));
        assertTrue(MATCHER.matches(mm2("kafka",
            new ClusterInfo("source", "my-cluster-kafka-bootstrap:9092", null, null))));
    }

    @Test
    void testMirrorMakerAliasAloneDoesNotMatch() {
        KafkaMirrorMaker2Response aliasesOnly = KafkaMirrorMaker2Response.summary("mm2", "kafka", "Ready", null,
            "my-cluster", List.of("my-cluster"), null, null, null);

        assertFalse(MATCHER.matches(aliasesOnly));
    }
}
