/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import io.quarkiverse.mcp.server.ResourceManager;
import io.quarkiverse.mcp.server.ResourceResponse;
import io.quarkiverse.mcp.server.TextResourceContents;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import io.streamshub.mcp.strimzi.config.OperatorSelector;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaClusterResponse;
import io.streamshub.mcp.strimzi.dto.kafkanodepool.KafkaNodePoolResponse;
import io.streamshub.mcp.strimzi.dto.kafkatopic.KafkaTopicResponse;
import io.streamshub.mcp.strimzi.dto.kafkauser.KafkaUserResponse;
import io.streamshub.mcp.strimzi.dto.operator.StrimziOperatorResponse;
import io.streamshub.mcp.strimzi.service.kafka.KafkaService;
import io.streamshub.mcp.strimzi.service.kafkanodepool.KafkaNodePoolService;
import io.streamshub.mcp.strimzi.service.kafkatopic.KafkaTopicService;
import io.streamshub.mcp.strimzi.service.kafkauser.KafkaUserService;
import io.streamshub.mcp.strimzi.service.operator.StrimziOperatorService;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.nodepool.KafkaNodePool;
import io.strimzi.api.kafka.model.topic.KafkaTopic;
import io.strimzi.api.kafka.model.user.KafkaUser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
/**
 * Manages Kubernetes watches on Strimzi resources and sends MCP resource
 * update notifications to subscribed clients when resource status changes.
 *
 * <p>Watches Kafka CRs, KafkaNodePool CRs, KafkaTopic CRs, KafkaUser CRs, and Strimzi operator Deployments.
 * On each change, dynamically registers or updates the corresponding MCP resource
 * and notifies clients via {@link ResourceManager.ResourceInfo#sendUpdateAndForget()}.</p>
 */
@ApplicationScoped
public class ResourceSubscriptionManager implements Closeable {

    private static final Logger LOG = Logger.getLogger(ResourceSubscriptionManager.class);
    private static final String STRIMZI_URI_PREFIX = "strimzi://";
    private static final int URI_PART_NAMESPACE = 2;
    private static final int URI_PART_KIND = 3;
    private static final int URI_PART_NAME = 4;
    private static final int URI_MIN_PARTS = 5;

    @ConfigProperty(name = "mcp.watch.reconnect-initial-delay-ms", defaultValue = "1000")
    long reconnectInitialDelayMs;

    @ConfigProperty(name = "mcp.watch.reconnect-max-delay-ms", defaultValue = "60000")
    long reconnectMaxDelayMs;

    @ConfigProperty(name = "mcp.watch.reconnect-max-attempts", defaultValue = "10")
    int reconnectMaxAttempts;

    @Inject
    KubernetesClient kubernetesClient;

    @Inject
    ResourceManager resourceManager;

    @Inject
    KafkaService kafkaService;

    @Inject
    KafkaNodePoolService nodePoolService;

    @Inject
    KafkaTopicService topicService;

    @Inject
    KafkaUserService userService;

    @Inject
    StrimziOperatorService operatorService;

    @Inject
    OperatorSelector operatorSelector;

    @Inject
    ResourceJson resourceJson;

    @ConfigProperty(name = "mcp.resource-watches.enabled", defaultValue = "false")
    boolean watchesEnabled;

    private final List<Watch> activeWatches = new CopyOnWriteArrayList<>();
    private final Map<String, String> lastKnownState = new ConcurrentHashMap<>();
    private final Map<String, Boolean> watchHealthState = new ConcurrentHashMap<>();
    /** Watches that used up their reconnect attempts, with the starter that re-creates them. */
    private final Map<String, Supplier<Boolean>> exhaustedWatches = new ConcurrentHashMap<>();
    private volatile boolean shuttingDown;

    void addWatch(final Watch watch) {
        activeWatches.add(watch);
    }

    void clearWatches() {
        activeWatches.clear();
    }

    int watchCount() {
        return activeWatches.size();
    }

    void putState(final String uri, final String json) {
        lastKnownState.put(uri, json);
    }

    boolean containsState(final String uri) {
        return lastKnownState.containsKey(uri);
    }

    // Package-private accessor used by tests to inspect the last known state of a resource URI.
    String getState(final String uri) {
        return lastKnownState.get(uri);
    }

    void clearState() {
        lastKnownState.clear();
    }

    boolean isShuttingDown() {
        return shuttingDown;
    }

    /**
     * Returns whether all resource watches are healthy.
     * A watch is unhealthy if it exhausted all reconnection attempts; the periodic
     * reconciliation retries it once per {@code mcp.watch.reconcile-interval}.
     * Returns {@code true} if watches are disabled or no watch has failed.
     *
     * @return {@code true} if all watches are healthy or watches are disabled
     */
    public boolean areWatchesHealthy() {
        if (!watchesEnabled) {
            return true;
        }
        return watchHealthState.values().stream().allMatch(Boolean::booleanValue);
    }

    /**
     * Returns the health state of each watch type.
     *
     * @return map of watch name to health state ({@code true} = healthy)
     */
    public Map<String, Boolean> getWatchHealthState() {
        return Map.copyOf(watchHealthState);
    }

    void clearHealthState() {
        watchHealthState.clear();
        exhaustedWatches.clear();
    }

    boolean isExhausted(final String watchName) {
        return exhaustedWatches.containsKey(watchName);
    }

    void setShuttingDown(final boolean shuttingDown) {
        this.shuttingDown = shuttingDown;
    }

    void setWatchesEnabled(final boolean watchesEnabled) {
        this.watchesEnabled = watchesEnabled;
    }

    private final ScheduledExecutorService reconnectExecutor =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "watch-reconnect");
            t.setDaemon(true);
            return t;
        });

    ResourceSubscriptionManager() {
    }

    /**
     * Start Kubernetes watches on application startup.
     *
     * @param event the startup event
     */
    void onStart(@Observes final StartupEvent event) {
        if (!watchesEnabled) {
            LOG.info("Resource watches disabled (mcp.resource-watches.enabled=false)");
            return;
        }
        LOG.info("Starting Strimzi resource watches for MCP subscriptions");
        startAllWatches();
    }

    /**
     * Stop all Kubernetes watches on application shutdown.
     *
     * @param event the shutdown event
     */
    void onStop(@Observes final ShutdownEvent event) {
        close();
    }

    @Override
    public void close() {
        LOG.info("Closing Strimzi resource watches");
        shuttingDown = true;
        reconnectExecutor.shutdownNow();
        for (Watch watch : activeWatches) {
            try {
                watch.close();
            } catch (Exception e) {
                LOG.warnf("Error closing watch: %s", e.getMessage());
            }
        }
        activeWatches.clear();
        lastKnownState.clear();
    }

    // ---- Watch starters ----

    /**
     * Start all Strimzi resource watches. Any watch that fails to start is
     * recorded as unhealthy and scheduled for reconnection, so a never-started
     * watch is visible to {@link #areWatchesHealthy()} rather than silently absent.
     */
    void startAllWatches() {
        startWatchWithRetry("Kafka", this::startKafkaWatch);
        startWatchWithRetry("KafkaNodePool", this::startKafkaNodePoolWatch);
        startWatchWithRetry("KafkaTopic", this::startKafkaTopicWatch);
        startWatchWithRetry("KafkaUser", this::startKafkaUserWatch);
        startWatchWithRetry("Operator", this::startOperatorWatch);
    }

    /**
     * Start a single watch and, if it fails to start, record it as unhealthy and
     * schedule a reconnect. A successful start records its own healthy state inside
     * the starter.
     *
     * @param name    the watch name used as the health-state key
     * @param starter the watch starter, returning {@code true} on success
     */
    void startWatchWithRetry(final String name, final Supplier<Boolean> starter) {
        if (!starter.get()) {
            watchHealthState.put(name, false);
            scheduleReconnect(name, starter, 1);
        }
    }

    private boolean startKafkaWatch() {
        try {
            final AtomicReference<Watch> watchRef = new AtomicReference<>();
            watchRef.set(kubernetesClient.resources(Kafka.class)
                .inAnyNamespace()
                .watch(new Watcher<>() {
                    @Override
                    public void eventReceived(final Action action, final Kafka kafka) {
                        try {
                            handleKafkaEvent(action, kafka);
                        } catch (Exception e) {
                            LOG.warnf("Error processing Kafka %s event: %s",
                                action, e.getMessage());
                        }
                    }

                    @Override
                    public void onClose() {
                        // fabric8 also calls this from inside watch() when the handshake fails;
                        // the starter handles that failure, so reconnect only an established watch
                        if (watchRef.get() == null) {
                            return;
                        }
                        onWatchClosed("Kafka", watchRef.get(), ResourceSubscriptionManager.this::startKafkaWatch,
                            "closed without an error");
                    }

                    @Override
                    public void onClose(final WatcherException cause) {
                        onWatchClosed("Kafka", watchRef.get(), ResourceSubscriptionManager.this::startKafkaWatch,
                            cause != null ? cause.getMessage() : "closed with an error");
                    }
                }));
            activeWatches.add(watchRef.get());
            watchHealthState.put("Kafka", true);
            LOG.info("Started watch on Kafka resources");
            return true;
        } catch (Exception e) {
            LOG.warnf("Could not start Kafka watch: %s", e.getMessage());
            return false;
        }
    }

    private boolean startKafkaNodePoolWatch() {
        try {
            final AtomicReference<Watch> watchRef = new AtomicReference<>();
            watchRef.set(kubernetesClient.resources(KafkaNodePool.class)
                .inAnyNamespace()
                .watch(new Watcher<>() {
                    @Override
                    public void eventReceived(final Action action, final KafkaNodePool nodePool) {
                        try {
                            handleNodePoolEvent(action, nodePool);
                        } catch (Exception e) {
                            LOG.warnf("Error processing KafkaNodePool %s event: %s",
                                action, e.getMessage());
                        }
                    }

                    @Override
                    public void onClose() {
                        // fabric8 also calls this from inside watch() when the handshake fails;
                        // the starter handles that failure, so reconnect only an established watch
                        if (watchRef.get() == null) {
                            return;
                        }
                        onWatchClosed("KafkaNodePool", watchRef.get(), ResourceSubscriptionManager.this::startKafkaNodePoolWatch,
                            "closed without an error");
                    }

                    @Override
                    public void onClose(final WatcherException cause) {
                        onWatchClosed("KafkaNodePool", watchRef.get(), ResourceSubscriptionManager.this::startKafkaNodePoolWatch,
                            cause != null ? cause.getMessage() : "closed with an error");
                    }
                }));
            activeWatches.add(watchRef.get());
            watchHealthState.put("KafkaNodePool", true);
            LOG.info("Started watch on KafkaNodePool resources");
            return true;
        } catch (Exception e) {
            LOG.warnf("Could not start KafkaNodePool watch: %s", e.getMessage());
            return false;
        }
    }

    private boolean startKafkaTopicWatch() {
        try {
            final AtomicReference<Watch> watchRef = new AtomicReference<>();
            watchRef.set(kubernetesClient.resources(KafkaTopic.class)
                .inAnyNamespace()
                .watch(new Watcher<>() {
                    @Override
                    public void eventReceived(final Action action, final KafkaTopic topic) {
                        try {
                            handleTopicEvent(action, topic);
                        } catch (Exception e) {
                            LOG.warnf("Error processing KafkaTopic %s event: %s",
                                action, e.getMessage());
                        }
                    }

                    @Override
                    public void onClose() {
                        // fabric8 also calls this from inside watch() when the handshake fails;
                        // the starter handles that failure, so reconnect only an established watch
                        if (watchRef.get() == null) {
                            return;
                        }
                        onWatchClosed("KafkaTopic", watchRef.get(), ResourceSubscriptionManager.this::startKafkaTopicWatch,
                            "closed without an error");
                    }

                    @Override
                    public void onClose(final WatcherException cause) {
                        onWatchClosed("KafkaTopic", watchRef.get(), ResourceSubscriptionManager.this::startKafkaTopicWatch,
                            cause != null ? cause.getMessage() : "closed with an error");
                    }
                }));
            activeWatches.add(watchRef.get());
            watchHealthState.put("KafkaTopic", true);
            LOG.info("Started watch on KafkaTopic resources");
            return true;
        } catch (Exception e) {
            LOG.warnf("Could not start KafkaTopic watch: %s", e.getMessage());
            return false;
        }
    }

    private boolean startKafkaUserWatch() {
        try {
            final AtomicReference<Watch> watchRef = new AtomicReference<>();
            watchRef.set(kubernetesClient.resources(KafkaUser.class)
                .inAnyNamespace()
                .watch(new Watcher<>() {
                    @Override
                    public void eventReceived(final Action action, final KafkaUser user) {
                        try {
                            handleUserEvent(action, user);
                        } catch (Exception e) {
                            LOG.warnf("Error processing KafkaUser %s event: %s",
                                action, e.getMessage());
                        }
                    }

                    @Override
                    public void onClose() {
                        // fabric8 also calls this from inside watch() when the handshake fails;
                        // the starter handles that failure, so reconnect only an established watch
                        if (watchRef.get() == null) {
                            return;
                        }
                        onWatchClosed("KafkaUser", watchRef.get(), ResourceSubscriptionManager.this::startKafkaUserWatch,
                            "closed without an error");
                    }

                    @Override
                    public void onClose(final WatcherException cause) {
                        onWatchClosed("KafkaUser", watchRef.get(), ResourceSubscriptionManager.this::startKafkaUserWatch,
                            cause != null ? cause.getMessage() : "closed with an error");
                    }
                }));
            activeWatches.add(watchRef.get());
            watchHealthState.put("KafkaUser", true);
            LOG.info("Started watch on KafkaUser resources");
            return true;
        } catch (Exception e) {
            LOG.warnf("Could not start KafkaUser watch: %s", e.getMessage());
            return false;
        }
    }

    private boolean startOperatorWatch() {
        try {
            final AtomicReference<Watch> watchRef = new AtomicReference<>();
            watchRef.set(kubernetesClient.apps().deployments()
                .inAnyNamespace()
                .withLabels(operatorSelector.labels())
                .watch(new Watcher<>() {
                    @Override
                    public void eventReceived(final Action action, final Deployment deployment) {
                        try {
                            handleOperatorEvent(action, deployment);
                        } catch (Exception e) {
                            LOG.warnf("Error processing Operator %s event: %s",
                                action, e.getMessage());
                        }
                    }

                    @Override
                    public void onClose() {
                        // fabric8 also calls this from inside watch() when the handshake fails;
                        // the starter handles that failure, so reconnect only an established watch
                        if (watchRef.get() == null) {
                            return;
                        }
                        onWatchClosed("Operator", watchRef.get(), ResourceSubscriptionManager.this::startOperatorWatch,
                            "closed without an error");
                    }

                    @Override
                    public void onClose(final WatcherException cause) {
                        onWatchClosed("Operator", watchRef.get(), ResourceSubscriptionManager.this::startOperatorWatch,
                            cause != null ? cause.getMessage() : "closed with an error");
                    }
                }));
            activeWatches.add(watchRef.get());
            watchHealthState.put("Operator", true);
            LOG.info("Started watch on Strimzi operator Deployments");
            return true;
        } catch (Exception e) {
            LOG.warnf("Could not start operator watch: %s", e.getMessage());
            return false;
        }
    }

    // ---- Reconnection ----

    /**
     * Handle a closed watch: drop it from the active list and, unless the server is shutting
     * down, reconnect it. fabric8 reconnects dropped connections itself and calls
     * {@code onClose(WatcherException)} when it gives up; the no-error {@code onClose()} comes from a
     * client-side close (for example a closed client during fabric8's own reconnect). Both are
     * reconnected while the server is running.
     *
     * @param watchName the watch name used as the health-state key
     * @param watch     the closed watch
     * @param starter   the watch starter, returning {@code true} on success
     * @param reason    why the watch closed, for the log
     */
    void onWatchClosed(final String watchName, final Watch watch, final Supplier<Boolean> starter,
                       final String reason) {
        activeWatches.remove(watch);
        if (shuttingDown) {
            return;
        }
        LOG.warnf("%s watch closed unexpectedly: %s", watchName, reason);
        scheduleReconnect(watchName, starter, 1);
    }

    void scheduleReconnect(final String watchName, final Supplier<Boolean> starter, final int attempt) {
        if (shuttingDown) {
            return;
        }
        if (attempt > reconnectMaxAttempts) {
            LOG.errorf("%s watch reconnection failed after %d attempts; retrying at the next"
                + " reconciliation (mcp.watch.reconcile-interval)", watchName, reconnectMaxAttempts);
            watchHealthState.put(watchName, false);
            exhaustedWatches.put(watchName, starter);
            return;
        }
        long delay = Math.min(
            reconnectInitialDelayMs << (attempt - 1),
            reconnectMaxDelayMs);
        LOG.infof("Scheduling %s watch reconnect (attempt %d/%d, delay %dms)",
            watchName, attempt, reconnectMaxAttempts, delay);
        reconnectExecutor.schedule(() -> {
            if (shuttingDown) {
                return;
            }
            if (starter.get()) {
                LOG.infof("%s watch reconnected successfully", watchName);
                watchHealthState.put(watchName, true);
            } else {
                scheduleReconnect(watchName, starter, attempt + 1);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    // ---- Reconciliation ----

    @Scheduled(every = "${mcp.watch.reconcile-interval:5m}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void reconcileState() {
        if (!watchesEnabled || shuttingDown) {
            return;
        }
        restartExhaustedWatches();
        LOG.debug("Running periodic lastKnownState reconciliation");
        int removed = 0;
        for (String uri : lastKnownState.keySet()) {
            if (shuttingDown) {
                return;
            }
            try {
                if (!resourceExistsInCluster(uri)) {
                    lastKnownState.remove(uri);
                    resourceManager.removeResource(uri);
                    removed++;
                    LOG.infof("Reconciliation: removed orphaned entry %s", uri);
                }
            } catch (Exception e) {
                LOG.warnf("Reconciliation: could not verify %s: %s", uri, e.getMessage());
            }
        }
        if (removed > 0) {
            LOG.infof("Reconciliation complete: removed %d orphaned entries", removed);
        }
    }

    /**
     * Try once to start every watch that used up its reconnect attempts. A watch that starts is
     * healthy again (the readiness check recovers); one that still fails stays unhealthy and is
     * retried at the next reconciliation.
     */
    void restartExhaustedWatches() {
        for (Map.Entry<String, Supplier<Boolean>> entry : exhaustedWatches.entrySet()) {
            if (shuttingDown) {
                return;
            }
            String watchName = entry.getKey();
            boolean started;
            try {
                started = entry.getValue().get();
            } catch (Exception e) {
                LOG.warnf("Could not restart %s watch: %s", watchName, e.getMessage());
                started = false;
            }
            if (started) {
                exhaustedWatches.remove(watchName);
                watchHealthState.put(watchName, true);
                LOG.infof("%s watch restarted after exhausting its reconnect attempts", watchName);
            } else {
                LOG.warnf("%s watch is still down; retrying at the next reconciliation", watchName);
            }
        }
    }

    boolean resourceExistsInCluster(final String uri) {
        if (!uri.startsWith(STRIMZI_URI_PREFIX)) {
            return true;
        }
        String path = uri.substring(STRIMZI_URI_PREFIX.length());
        String[] parts = path.split("/");
        if (parts.length < URI_MIN_PARTS) {
            return true;
        }
        String namespace = parts[URI_PART_NAMESPACE];
        String kind = parts[URI_PART_KIND];
        String name = parts[URI_PART_NAME];

        return switch (kind) {
            case "kafkas" ->
                kubernetesClient.resources(Kafka.class)
                    .inNamespace(namespace).withName(name).get() != null;
            case "kafkanodepools" ->
                kubernetesClient.resources(KafkaNodePool.class)
                    .inNamespace(namespace).withName(name).get() != null;
            case "kafkatopics" ->
                kubernetesClient.resources(KafkaTopic.class)
                    .inNamespace(namespace).withName(name).get() != null;
            case "kafkausers" ->
                kubernetesClient.resources(KafkaUser.class)
                    .inNamespace(namespace).withName(name).get() != null;
            case "clusteroperator" ->
                kubernetesClient.apps().deployments()
                    .inNamespace(namespace).withName(name).get() != null;
            default -> true;
        };
    }

    // ---- Event handlers ----

    private void handleKafkaEvent(final Watcher.Action action, final Kafka kafka) {
        String name = kafka.getMetadata().getName();
        String namespace = kafka.getMetadata().getNamespace();
        String statusUri = StrimziConstants.ResourceUris.kafkaStatus(namespace, name);
        String topologyUri = StrimziConstants.ResourceUris.kafkaTopology(namespace, name);

        LOG.debugf("Kafka %s event: %s/%s", action, namespace, name);

        if (action == Watcher.Action.DELETED) {
            resourceManager.removeResource(statusUri);
            resourceManager.removeResource(topologyUri);
            lastKnownState.remove(statusUri);
            lastKnownState.remove(topologyUri);
            return;
        }

        notifyClusterStatus(statusUri, namespace, name);
        notifyClusterTopology(topologyUri, namespace, name);
    }

    private void handleNodePoolEvent(final Watcher.Action action, final KafkaNodePool nodePool) {
        String name = nodePool.getMetadata().getName();
        String namespace = nodePool.getMetadata().getNamespace();
        String clusterName = nodePool.getMetadata().getLabels() != null
            ? nodePool.getMetadata().getLabels().get(ResourceLabels.STRIMZI_CLUSTER_LABEL)
            : null;

        LOG.debugf("KafkaNodePool %s event: %s/%s (cluster=%s)",
            action, namespace, name, clusterName);

        String nodePoolUri = StrimziConstants.ResourceUris.nodePoolStatus(namespace, name);

        if (action == Watcher.Action.DELETED) {
            resourceManager.removeResource(nodePoolUri);
            lastKnownState.remove(nodePoolUri);
        } else {
            notifyNodePoolStatus(nodePoolUri, namespace, name);
        }

        if (clusterName != null) {
            String topologyUri = StrimziConstants.ResourceUris.kafkaTopology(namespace, clusterName);
            notifyClusterTopology(topologyUri, namespace, clusterName);
        }
    }

    private void handleTopicEvent(final Watcher.Action action, final KafkaTopic topic) {
        String name = topic.getMetadata().getName();
        String namespace = topic.getMetadata().getNamespace();
        String topicUri = StrimziConstants.ResourceUris.topicStatus(namespace, name);

        LOG.debugf("KafkaTopic %s event: %s/%s", action, namespace, name);

        if (action == Watcher.Action.DELETED) {
            resourceManager.removeResource(topicUri);
            lastKnownState.remove(topicUri);
            return;
        }

        notifyTopicStatus(topicUri, namespace, name);
    }

    private void handleUserEvent(final Watcher.Action action, final KafkaUser user) {
        String name = user.getMetadata().getName();
        String namespace = user.getMetadata().getNamespace();
        String userUri = StrimziConstants.ResourceUris.userStatus(namespace, name);

        LOG.debugf("KafkaUser %s event: %s/%s", action, namespace, name);

        if (action == Watcher.Action.DELETED) {
            resourceManager.removeResource(userUri);
            lastKnownState.remove(userUri);
            return;
        }

        notifyUserStatus(userUri, namespace, name);
    }

    private void handleOperatorEvent(final Watcher.Action action, final Deployment deployment) {
        String name = deployment.getMetadata().getName();
        String namespace = deployment.getMetadata().getNamespace();
        String operatorUri = StrimziConstants.ResourceUris.operatorStatus(namespace, name);

        LOG.debugf("Operator %s event: %s/%s", action, namespace, name);

        if (action == Watcher.Action.DELETED) {
            resourceManager.removeResource(operatorUri);
            lastKnownState.remove(operatorUri);
            return;
        }

        notifyOperatorStatus(operatorUri, namespace, name);
    }

    // ---- Notification helpers ----

    private void notifyClusterStatus(final String uri, final String namespace, final String name) {
        try {
            KafkaClusterResponse cluster = kafkaService.getCluster(namespace, name);
            String json = resourceJson.write(cluster);
            registerAndNotify(uri, "Kafka cluster " + namespace + "/" + name + " status", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize cluster status for %s/%s: %s", namespace, name, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update cluster status resource %s: %s", uri, e.getMessage());
        }
    }

    private void notifyClusterTopology(final String uri, final String namespace, final String clusterName) {
        try {
            List<KafkaNodePoolResponse> nodePools = nodePoolService.listNodePools(namespace, clusterName);
            String json = resourceJson.write(nodePools);
            registerAndNotify(uri, "Kafka cluster " + namespace + "/" + clusterName + " topology", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize topology for %s/%s: %s", namespace, clusterName, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update topology resource %s: %s", uri, e.getMessage());
        }
    }

    private void notifyNodePoolStatus(final String uri, final String namespace, final String name) {
        try {
            KafkaNodePoolResponse nodePool = nodePoolService.getNodePool(namespace, null, name);
            String json = resourceJson.write(nodePool);
            registerAndNotify(uri, "KafkaNodePool " + namespace + "/" + name + " status", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize node pool status for %s/%s: %s", namespace, name, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update node pool status resource %s: %s", uri, e.getMessage());
        }
    }

    private void notifyTopicStatus(final String uri, final String namespace, final String name) {
        try {
            KafkaTopicResponse topic = topicService.getTopic(namespace, null, name);
            String json = resourceJson.write(topic);
            registerAndNotify(uri, "KafkaTopic " + namespace + "/" + name + " status", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize topic status for %s/%s: %s", namespace, name, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update topic status resource %s: %s", uri, e.getMessage());
        }
    }

    private void notifyUserStatus(final String uri, final String namespace, final String name) {
        try {
            KafkaUserResponse user = userService.getUser(namespace, name);
            String json = resourceJson.write(user);
            registerAndNotify(uri, "KafkaUser " + namespace + "/" + name + " status", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize KafkaUser status for %s/%s: %s", namespace, name, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update KafkaUser status resource %s: %s", uri, e.getMessage());
        }
    }

    private void notifyOperatorStatus(final String uri, final String namespace, final String name) {
        try {
            StrimziOperatorResponse operator = operatorService.getOperator(namespace, name);
            String json = resourceJson.write(operator);
            registerAndNotify(uri, "Strimzi operator " + namespace + "/" + name + " status", json);
        } catch (JsonProcessingException e) {
            LOG.warnf("Failed to serialize operator status for %s: %s", namespace, e.getMessage());
        } catch (Exception e) {
            LOG.warnf("Could not update operator status resource %s: %s", uri, e.getMessage());
        }
    }

    private void registerAndNotify(
        final String uri,
        final String description,
        final String json
    ) {
        AtomicBoolean changed = new AtomicBoolean();
        lastKnownState.compute(uri, (key, previous) -> {
            changed.set(!json.equals(previous));
            return json;
        });

        if (!changed.get()) {
            LOG.debugf(
                "No change detected for resource: %s", uri);
            return;
        }

        ResourceManager.ResourceInfo existing =
            resourceManager.getResource(uri);

        if (existing != null) {
            existing.sendUpdateAndForget();
            LOG.debugf("Resource changed, sent update: %s", uri);
        } else {
            resourceManager.newResource(uri)
                .setDescription(description)
                .setUri(uri)
                .setMimeType("application/json")
                .setCacheControl(ResourceJson.DYNAMIC_RESOURCE_CACHE)
                .setHandler(args ->
                    new ResourceResponse(
                        TextResourceContents.create(uri,
                            lastKnownState
                                .getOrDefault(uri, ""))))
                .register();
            LOG.debugf(
                "Registered new dynamic resource: %s", uri);
        }
    }
}
