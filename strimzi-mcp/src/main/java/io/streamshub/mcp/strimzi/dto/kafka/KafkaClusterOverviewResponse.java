/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.dto.kafka;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;
/**
 * Overview of a Kafka cluster and all related Strimzi resources.
 * Provides a dependency graph showing what operator manages the cluster,
 * which node pools, topics, users, and rebalances belong to it, and
 * which KafkaConnect/Bridge resources connect to it.
 *
 * @param cluster       the Kafka cluster identity and health
 * @param operator      the Strimzi operator managing this cluster (null if not found or not readable)
 * @param nodePools     the node pools belonging to this cluster
 * @param topics        topic count and readiness breakdown
 * @param users         user count and readiness breakdown
 * @param rebalances    rebalance count, active count, and state breakdown
 * @param kafkaConnects    KafkaConnect clusters connected to this Kafka cluster
 * @param kafkaMirrorMakers KafkaMirrorMaker2 instances connected to this Kafka cluster
 * @param kafkaBridges     KafkaBridge instances connected to this Kafka cluster
 * @param drainCleaner     Drain Cleaner readiness (null if not deployed or not readable)
 * @param warnings      sections that could not be read (lookup failed), as {@code "section: reason"};
 *                      a section that is simply absent is omitted without a warning
 * @param timestamp     when this overview was generated
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record KafkaClusterOverviewResponse(
    @JsonProperty("cluster") ClusterSummary cluster,
    @JsonProperty("operator") OperatorSummary operator,
    @JsonProperty("node_pools") List<NodePoolSummary> nodePools,
    @JsonProperty("topics") ResourceCount topics,
    @JsonProperty("users") ResourceCount users,
    @JsonProperty("rebalances") RebalanceSummary rebalances,
    @JsonProperty("kafka_connects") List<ConnectSummary> kafkaConnects,
    @JsonProperty("kafka_mirror_makers") List<MirrorMakerSummary> kafkaMirrorMakers,
    @JsonProperty("kafka_bridges") List<BridgeSummary> kafkaBridges,
    @JsonProperty("drain_cleaner") DrainCleanerSummary drainCleaner,
    @JsonProperty("warnings") @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> warnings,
    @JsonProperty("timestamp") Instant timestamp
) {

    /**
     * Kafka cluster identity and health summary.
     *
     * @param name                the cluster name
     * @param namespace           the Kubernetes namespace
     * @param kafkaVersion        the Kafka version
     * @param readiness           the cluster readiness status
     * @param expectedBrokers     expected broker replicas
     * @param readyBrokers        ready broker replicas
     * @param expectedControllers expected controller replicas
     * @param readyControllers    ready controller replicas
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClusterSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("kafka_version") String kafkaVersion,
        @JsonProperty("readiness") String readiness,
        @JsonProperty("expected_brokers") Integer expectedBrokers,
        @JsonProperty("ready_brokers") Integer readyBrokers,
        @JsonProperty("expected_controllers") Integer expectedControllers,
        @JsonProperty("ready_controllers") Integer readyControllers
    ) {
    }

    /**
     * Strimzi operator summary.
     *
     * @param name      the operator deployment name
     * @param namespace the operator namespace
     * @param version   the operator version
     * @param status    the operator status (Available, Progressing, etc.)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OperatorSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("version") String version,
        @JsonProperty("status") String status
    ) {
    }

    /**
     * KafkaNodePool summary.
     *
     * @param name          the node pool name
     * @param roles         the node roles (broker, controller)
     * @param replicas      total replicas
     * @param readyReplicas ready replicas
     * @param readiness     the readiness status
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NodePoolSummary(
        @JsonProperty("name") String name,
        @JsonProperty("roles") List<String> roles,
        @JsonProperty("replicas") Integer replicas,
        @JsonProperty("ready_replicas") Integer readyReplicas,
        @JsonProperty("readiness") String readiness
    ) {
    }

    /**
     * Count of resources with readiness breakdown.
     *
     * @param total    total resource count
     * @param ready    ready resources
     * @param notReady not-ready resources
     */
    public record ResourceCount(
        @JsonProperty("total") int total,
        @JsonProperty("ready") int ready,
        @JsonProperty("not_ready") int notReady
    ) {

        /**
         * Creates a resource count.
         *
         * @param total    total count
         * @param ready    ready count
         * @param notReady not-ready count
         * @return a new resource count
         */
        public static ResourceCount of(final int total, final int ready, final int notReady) {
            return new ResourceCount(total, ready, notReady);
        }
    }

    /**
     * Rebalance summary with state breakdown.
     *
     * @param total  total rebalance count
     * @param active active rebalances (New, PendingProposal, ProposalReady, Rebalancing, Stopped)
     * @param states count of rebalances per state
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RebalanceSummary(
        @JsonProperty("total") int total,
        @JsonProperty("active") int active,
        @JsonProperty("states") Map<String, Integer> states
    ) {
    }

    /**
     * KafkaConnect cluster summary.
     *
     * @param name           the Connect cluster name
     * @param namespace      the namespace
     * @param readiness      the readiness status
     * @param replicas       the replica count
     * @param connectorCount number of KafkaConnector resources deployed (null if they could not be listed)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConnectSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("readiness") String readiness,
        @JsonProperty("replicas") Integer replicas,
        @JsonProperty("connector_count") Integer connectorCount
    ) {
    }

    /**
     * KafkaBridge summary.
     *
     * @param name      the bridge name
     * @param namespace the namespace
     * @param readiness the readiness status
     * @param replicas  the replica count
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BridgeSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("readiness") String readiness,
        @JsonProperty("replicas") Integer replicas
    ) {
    }

    /**
     * KafkaMirrorMaker2 summary.
     *
     * @param name        the MM2 name
     * @param namespace   the namespace
     * @param readiness   the readiness status
     * @param replicas    the replica count
     * @param mirrorCount the number of mirror configurations
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MirrorMakerSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("readiness") String readiness,
        @JsonProperty("replicas") Integer replicas,
        @JsonProperty("mirror_count") int mirrorCount
    ) {
    }

    /**
     * Drain Cleaner summary.
     *
     * @param name      the drain cleaner deployment name
     * @param namespace the Kubernetes namespace
     * @param readiness the readiness status
     * @param replicas  the replica count
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DrainCleanerSummary(
        @JsonProperty("name") String name,
        @JsonProperty("namespace") String namespace,
        @JsonProperty("readiness") String readiness,
        @JsonProperty("replicas") Integer replicas
    ) {
    }
}
