/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafka.ListenerInfo;
import io.streamshub.mcp.strimzi.dto.kafkamirrormaker2.KafkaMirrorMaker2Response;
import io.strimzi.api.kafka.model.kafka.KafkaResources;
import io.strimzi.api.kafka.model.kafka.listener.KafkaListenerType;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Decides whether a KafkaConnect, KafkaBridge or KafkaMirrorMaker2 points at one Kafka cluster, by resolving each
 * of its bootstrap addresses the way cluster DNS resolves it.
 *
 * <ul>
 *   <li>An unqualified Service name ({@code my-cluster-kafka-bootstrap:9092}) resolves in the client's own
 *       namespace.</li>
 *   <li>{@code <service>.<namespace>}, {@code <service>.<namespace>.svc} and {@code <service>.<namespace>.svc.<domain>}
 *       resolve in that namespace, whatever the cluster domain.</li>
 *   <li>Any other host (route, load balancer, node port, IP address) must equal a listener address of the cluster;
 *       when both sides carry a port, the ports must match too.</li>
 * </ul>
 *
 * <p>Service names are the cluster's bootstrap Service plus the Services in the status addresses of its
 * {@code internal} and {@code cluster-ip} listeners; they are compared whole, never as substrings. Addresses of
 * listeners exposed outside the Kubernetes cluster (node port, load balancer, route, ingress) are always matched as
 * external endpoints, even when a node host name looks like a Service name. Instances are immutable.
 */
public final class BootstrapMatcher {

    private static final String SERVICE_SUBDOMAIN = "svc";
    private static final Set<String> IN_CLUSTER_LISTENER_TYPES =
        Set.of(KafkaListenerType.INTERNAL.toValue(), KafkaListenerType.CLUSTER_IP.toValue());
    private static final int MAX_PORT = 65_535;

    private final String clusterNamespace;
    private final Set<String> serviceNames;
    private final Set<Endpoint> externalEndpoints;

    private BootstrapMatcher(final String clusterNamespace, final Set<String> serviceNames,
                             final Set<Endpoint> externalEndpoints) {
        this.clusterNamespace = clusterNamespace;
        this.serviceNames = serviceNames;
        this.externalEndpoints = externalEndpoints;
    }

    /**
     * Build the matcher for one Kafka cluster from its name, namespace and listener status addresses.
     *
     * @param cluster the cluster
     * @return the matcher
     */
    public static BootstrapMatcher forCluster(final KafkaClusterResponse cluster) {
        Set<String> serviceNames = new HashSet<>();
        serviceNames.add(KafkaResources.bootstrapServiceName(cluster.name()));
        Set<Endpoint> externalEndpoints = new HashSet<>();

        List<ListenerInfo> listeners = cluster.listeners() != null ? cluster.listeners() : List.of();
        for (ListenerInfo listener : listeners) {
            Optional<Endpoint> endpoint = Endpoint.parse(listener.bootstrapAddress());
            if (endpoint.isEmpty()) {
                continue;
            }
            Optional<ServiceRef> service = mayBeInClusterService(listener.type())
                ? ServiceRef.resolve(endpoint.get().host(), cluster.namespace())
                    .filter(ref -> ref.namespace().equals(cluster.namespace()))
                : Optional.empty();
            if (service.isPresent()) {
                serviceNames.add(service.get().service());
            } else {
                externalEndpoints.add(endpoint.get());
            }
        }
        return new BootstrapMatcher(cluster.namespace(), Set.copyOf(serviceNames), Set.copyOf(externalEndpoints));
    }

    /**
     * Check whether any entry of a comma-separated {@code bootstrapServers} list points at this cluster.
     *
     * @param clientNamespace  the namespace of the resource that uses the addresses (unqualified Service names
     *                         resolve there)
     * @param bootstrapServers the {@code spec.bootstrapServers} value
     * @return true if an entry resolves to this cluster
     */
    public boolean matches(final String clientNamespace, final String bootstrapServers) {
        if (bootstrapServers == null) {
            return false;
        }
        return Arrays.stream(bootstrapServers.split(","))
            .map(String::strip)
            .filter(entry -> !entry.isEmpty())
            .map(Endpoint::parse)
            .flatMap(Optional::stream)
            .anyMatch(endpoint -> matchesExternal(endpoint) || matchesService(clientNamespace, endpoint));
    }

    /**
     * Check whether a KafkaMirrorMaker2 uses this cluster as its target or as one of its sources, by the bootstrap
     * servers of its clusters, resolved in the MirrorMaker2's namespace. Cluster aliases are only labels and are
     * not used.
     *
     * @param mirrorMaker the MirrorMaker2, with {@code clusters} populated
     * @return true if one of its clusters resolves to this cluster
     */
    public boolean matches(final KafkaMirrorMaker2Response mirrorMaker) {
        return mirrorMaker.clusters() != null && mirrorMaker.clusters().stream()
            .anyMatch(c -> matches(mirrorMaker.namespace(), c.bootstrapServers()));
    }

    /**
     * Whether a listener's status address can be an in-cluster Service: true for {@code internal} and
     * {@code cluster-ip} listeners, and for an unknown type, where the address shape decides.
     */
    private static boolean mayBeInClusterService(final String listenerType) {
        return listenerType == null || KubernetesConstants.UNKNOWN.equals(listenerType)
            || IN_CLUSTER_LISTENER_TYPES.contains(listenerType);
    }

    private boolean matchesExternal(final Endpoint endpoint) {
        return externalEndpoints.stream()
            .anyMatch(e -> e.host().equals(endpoint.host())
                && (endpoint.port() == null || Objects.equals(e.port(), endpoint.port())));
    }

    private boolean matchesService(final String clientNamespace, final Endpoint endpoint) {
        return ServiceRef.resolve(endpoint.host(), clientNamespace)
            .filter(ref -> ref.namespace().equals(clusterNamespace) && serviceNames.contains(ref.service()))
            .isPresent();
    }

    /**
     * One bootstrap address: a lower-cased host without a trailing dot, and an optional port.
     *
     * @param host the host name or IP address (IPv6 without brackets)
     * @param port the port, or null when the address has none
     */
    private record Endpoint(String host, Integer port) {

        /**
         * Parse {@code host}, {@code host:port}, {@code [ipv6]} or {@code [ipv6]:port}.
         *
         * @param address the address, may be null
         * @return the endpoint, or empty for a blank address, an empty host or an invalid port
         */
        static Optional<Endpoint> parse(final String address) {
            if (address == null || address.isBlank()) {
                return Optional.empty();
            }
            String value = address.strip();
            String host = value;
            String port = null;
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0) {
                    return Optional.empty();
                }
                host = value.substring(1, close);
                String rest = value.substring(close + 1);
                if (!rest.isEmpty()) {
                    if (!rest.startsWith(":")) {
                        return Optional.empty();
                    }
                    port = rest.substring(1);
                }
            } else if (value.indexOf(':') >= 0 && value.indexOf(':') == value.lastIndexOf(':')) {
                host = value.substring(0, value.indexOf(':'));
                port = value.substring(value.indexOf(':') + 1);
            }

            String normalizedHost = host.strip().toLowerCase(Locale.ROOT);
            if (normalizedHost.endsWith(".")) {
                normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
            }
            if (normalizedHost.isEmpty()) {
                return Optional.empty();
            }
            if (port == null) {
                return Optional.of(new Endpoint(normalizedHost, null));
            }
            try {
                int number = Integer.parseInt(port);
                return number > 0 && number <= MAX_PORT
                    ? Optional.of(new Endpoint(normalizedHost, number))
                    : Optional.empty();
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
    }

    /**
     * An in-cluster Service reference: a Service name and the namespace it resolves in.
     *
     * @param service   the Service name
     * @param namespace the namespace
     */
    private record ServiceRef(String service, String namespace) {

        /**
         * Resolve a host as cluster DNS does: {@code service} in the default namespace, {@code service.namespace},
         * or {@code service.namespace.svc[.domain]}. IP addresses, other host names and hosts with an empty label
         * are not Services.
         *
         * @param host             the normalized host
         * @param defaultNamespace the namespace an unqualified name resolves in, may be null
         * @return the Service reference, or empty when the host is not an in-cluster Service name
         */
        static Optional<ServiceRef> resolve(final String host, final String defaultNamespace) {
            String[] labels = host.split("\\.", -1);
            if (host.contains(":") || Arrays.stream(labels).anyMatch(String::isEmpty)) {
                return Optional.empty();
            }
            return switch (labels.length) {
                case 1 -> Optional.ofNullable(defaultNamespace).map(ns -> new ServiceRef(labels[0], ns));
                case 2 -> Optional.of(new ServiceRef(labels[0], labels[1]));
                default -> SERVICE_SUBDOMAIN.equals(labels[2])
                    ? Optional.of(new ServiceRef(labels[0], labels[1]))
                    : Optional.empty();
            };
        }
    }
}
