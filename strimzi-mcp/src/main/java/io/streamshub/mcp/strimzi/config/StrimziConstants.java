/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.config;

import io.strimzi.api.ResourceAnnotations;

/**
 * Strimzi-specific constants.
 * Uses Strimzi API constants where available to avoid magic values.
 */
public final class StrimziConstants {

    private StrimziConstants() {
    }

    /**
     * Strimzi label keys not available in the Strimzi API ResourceLabels class.
     */
    public static final class Labels {
        /**
         * Strimzi label key identifying the node pool name.
         */
        public static final String POOL_NAME = "strimzi.io/pool-name";

        /**
         * Strimzi label key set to {@code "true"} on Kafka node pods that have the broker role.
         */
        public static final String BROKER_ROLE = "strimzi.io/broker-role";

        /**
         * Strimzi label key set to {@code "true"} on Kafka node pods that have the controller role.
         */
        public static final String CONTROLLER_ROLE = "strimzi.io/controller-role";

        private Labels() {
        }
    }

    /**
     * Strimzi annotation keys not exposed as named constants in the Strimzi API ResourceAnnotations class.
     */
    public static final class Annotations {
        /**
         * Strimzi annotation key ({@code strimzi.io/revision}) on pods recording the pod's revision.
         * The operator rolls a pod when its live revision differs from the desired revision in
         * {@code spec.pods}. Built from {@link ResourceAnnotations#STRIMZI_DOMAIN}.
         */
        public static final String REVISION = ResourceAnnotations.STRIMZI_DOMAIN + "revision";

        /**
         * Strimzi annotation key ({@code strimzi.io/managed}) on a KafkaTopic. A value of
         * {@code "false"} marks the topic as unmanaged (the Topic Operator ignores it);
         * absent or any other value means managed. Built from {@link ResourceAnnotations#STRIMZI_DOMAIN}.
         */
        public static final String MANAGED = ResourceAnnotations.STRIMZI_DOMAIN + "managed";

        private Annotations() {
        }
    }

    /**
     * Strimzi condition types not available as named constants in the shared Kubernetes constants.
     */
    public static final class Conditions {
        /**
         * Condition type set by the operator while {@code strimzi.io/pause-reconciliation=true}.
         */
        public static final String RECONCILIATION_PAUSED = "ReconciliationPaused";

        private Conditions() {
        }
    }

    /**
     * Values for the strimzi.io/kind label.
     */
    public static final class KindValues {
        /**
         * Kind value for Kafka clusters (used by the events tool).
         */
        public static final String KAFKA = "Kafka";

        /**
         * Kind label value for the Strimzi cluster operator.
         */
        public static final String CLUSTER_OPERATOR = "cluster-operator";

        /**
         * Kind value for the Strimzi operator (used by the events tool).
         */
        public static final String STRIMZI_OPERATOR = "StrimziOperator";

        /**
         * Kind value for Drain Cleaner (used by the events tool).
         */
        public static final String DRAIN_CLEANER = "DrainCleaner";

        /**
         * Kind label value for KafkaConnect pods.
         */
        public static final String KAFKA_CONNECT = "KafkaConnect";

        /**
         * Kind label value for KafkaBridge pods.
         */
        public static final String KAFKA_BRIDGE = "KafkaBridge";

        /**
         * Kind label value for KafkaMirrorMaker2 pods.
         */
        public static final String KAFKA_MIRROR_MAKER_2 = "KafkaMirrorMaker2";

        /**
         * Kind value for KafkaRebalance (used by the events tool).
         */
        public static final String KAFKA_REBALANCE = "KafkaRebalance";

        /**
         * Kind value for KafkaTopic (used for the topic diagnostic's events).
         */
        public static final String KAFKA_TOPIC = "KafkaTopic";

        private KindValues() {
        }
    }

    /**
     * Constants for the Strimzi entity operator deployment.
     * The entity operator runs as a single pod per Kafka cluster with two containers:
     * user-operator and topic-operator, each exposing metrics on a different port.
     */
    public static final class EntityOperator {
        /**
         * Value of the {@code app.kubernetes.io/name} label on entity operator pods.
         */
        public static final String APP_NAME_VALUE = "entity-operator";

        /**
         * Metrics port for the user-operator container.
         */
        public static final int USER_OPERATOR_PORT = 8081;

        /**
         * Metrics port for the topic-operator container.
         */
        public static final int TOPIC_OPERATOR_PORT = 8080;

        private EntityOperator() {
        }
    }

    /**
     * Kafka listener constants.
     */
    public static final class Listeners {
        /**
         * Authentication type reported for a listener that has no {@code authentication} block,
         * so an anonymous listener is explicit in responses rather than a missing field.
         */
        public static final String NO_AUTHENTICATION = "none";

        private Listeners() {
        }
    }

    /**
     * KafkaBridge-specific constants.
     */
    public static final class KafkaBridge {
        /**
         * Management port where the bridge exposes health and metrics endpoints.
         */
        public static final int MANAGEMENT_PORT = 8081;

        private KafkaBridge() {
        }
    }

    /**
     * Values for the strimzi.io/component-type label.
     */
    public static final class ComponentTypes {
        /**
         * Component type value for Kafka broker components.
         */
        public static final String KAFKA = "kafka";

        /**
         * Component type value for Kafka Exporter components.
         */
        public static final String KAFKA_EXPORTER = "kafka-exporter";

        /**
         * Component type value for Kafka Connect worker pods (the build pod is {@code kafka-connect-build}).
         */
        public static final String KAFKA_CONNECT = "kafka-connect";

        /**
         * Component type value for Kafka Bridge components.
         */
        public static final String KAFKA_BRIDGE = "kafka-bridge";

        /**
         * Component type value for Cruise Control components.
         */
        public static final String KAFKA_CRUISE_CONTROL = "cruise-control";

        /**
         * Component type value for Entity Operator (Topic and User Operator) components.
         */
        public static final String ENTITY_OPERATOR = "entity-operator";

        /**
         * Component types representing Kafka broker pods.
         */
        public static final java.util.Set<String> BROKER_TYPES =
            java.util.Set.of(KAFKA);

        private ComponentTypes() {
        }
    }

    /**
     * Strimzi Drain Cleaner constants for deployment and webhook discovery.
     */
    public static final class DrainCleaner {
        /**
         * Value of the app label on drain cleaner deployments.
         */
        public static final String APP_LABEL_VALUE = "strimzi-drain-cleaner";

        /**
         * Well-known name of the ValidatingWebhookConfiguration.
         */
        public static final String WEBHOOK_CONFIG_NAME = "strimzi-drain-cleaner";

        /**
         * Environment variable controlling eviction denial mode.
         * When true (default), evictions are denied (standard mode).
         * When false, evictions are allowed (legacy mode).
         */
        public static final String ENV_DENY_EVICTION = "STRIMZI_DENY_EVICTION";

        /**
         * Environment variable controlling Kafka pod draining.
         */
        public static final String ENV_DRAIN_KAFKA = "STRIMZI_DRAIN_KAFKA";

        /**
         * Environment variable restricting monitored namespaces.
         */
        public static final String ENV_DRAIN_NAMESPACES = "STRIMZI_DRAIN_NAMESPACES";

        /**
         * Mode value for standard eviction denial mode.
         */
        public static final String MODE_STANDARD = "standard";

        /**
         * Mode value for legacy mode (evictions allowed, relies on PDB).
         */
        public static final String MODE_LEGACY = "legacy";

        private DrainCleaner() {
        }
    }

    /**
     * Strimzi-managed secret name suffixes and data keys.
     */
    public static final class Secrets {
        /**
         * Suffix for the cluster CA certificate secret ({@code {cluster}-cluster-ca-cert}).
         */
        public static final String CLUSTER_CA_CERT_SUFFIX = "-cluster-ca-cert";

        /**
         * Suffix for the clients CA certificate secret ({@code {cluster}-clients-ca-cert}).
         */
        public static final String CLIENTS_CA_CERT_SUFFIX = "-clients-ca-cert";

        /**
         * Data key for the CA certificate PEM inside a Strimzi CA secret.
         */
        public static final String CA_CRT_KEY = "ca.crt";

        private Secrets() {
        }
    }

    /**
     * MCP resource URI templates and builders for Strimzi resources.
     * Template constants are used in {@code @ResourceTemplate} annotations,
     * and builder methods resolve them at runtime for resource registration
     * and subscription notifications.
     */
    public static final class ResourceUris {

        /** URI template for Kafka cluster status resources. */
        public static final String KAFKA_STATUS =
            "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkas/{name}/status";

        /** URI template for Kafka cluster topology resources. */
        public static final String KAFKA_TOPOLOGY =
            "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkas/{name}/topology";

        /** URI template for KafkaNodePool status resources. */
        public static final String NODEPOOL_STATUS =
            "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkanodepools/{name}/status";

        /** URI template for KafkaTopic status resources. */
        public static final String TOPIC_STATUS =
            "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkatopics/{name}/status";

        /** URI template for KafkaUser status resources. */
        public static final String USER_STATUS =
            "strimzi://kafka.strimzi.io/namespaces/{namespace}/kafkausers/{name}/status";

        /** URI template for Strimzi operator status resources. */
        public static final String OPERATOR_STATUS =
            "strimzi://operator.strimzi.io/namespaces/{namespace}/clusteroperator/{name}/status";

        private ResourceUris() {
        }

        /**
         * Build a resolved Kafka cluster status URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the Kafka cluster name
         * @return the resolved URI string
         */
        public static String kafkaStatus(final String namespace, final String name) {
            return resolve(KAFKA_STATUS, namespace, name);
        }

        /**
         * Build a resolved Kafka cluster topology URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the Kafka cluster name
         * @return the resolved URI string
         */
        public static String kafkaTopology(final String namespace, final String name) {
            return resolve(KAFKA_TOPOLOGY, namespace, name);
        }

        /**
         * Build a resolved KafkaNodePool status URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the KafkaNodePool name
         * @return the resolved URI string
         */
        public static String nodePoolStatus(final String namespace, final String name) {
            return resolve(NODEPOOL_STATUS, namespace, name);
        }

        /**
         * Build a resolved KafkaTopic status URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the KafkaTopic name
         * @return the resolved URI string
         */
        public static String topicStatus(final String namespace, final String name) {
            return resolve(TOPIC_STATUS, namespace, name);
        }

        /**
         * Build a resolved KafkaUser status URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the KafkaUser name
         * @return the resolved URI string
         */
        public static String userStatus(final String namespace, final String name) {
            return resolve(USER_STATUS, namespace, name);
        }

        /**
         * Build a resolved Strimzi operator status URI.
         *
         * @param namespace the Kubernetes namespace
         * @param name      the operator deployment name
         * @return the resolved URI string
         */
        public static String operatorStatus(final String namespace, final String name) {
            return resolve(OPERATOR_STATUS, namespace, name);
        }

        private static String resolve(final String template, final String namespace, final String name) {
            return template.replace("{namespace}", namespace).replace("{name}", name);
        }
    }

}
