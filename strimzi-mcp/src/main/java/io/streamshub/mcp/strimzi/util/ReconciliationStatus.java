/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.util;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.CustomResource;
import io.streamshub.mcp.common.config.KubernetesConstants;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.strimzi.api.ResourceAnnotations;
import io.strimzi.api.kafka.model.kafka.Status;

/**
 * Detects Strimzi resources whose {@code Ready} condition cannot be trusted because reconciliation is
 * paused or has not yet processed the latest spec.
 *
 * <p>Each service keeps its own {@code determineResourceStatus}; they call {@link #override} first and
 * fall back to their condition-based derivation when it returns {@code null}.</p>
 */
public final class ReconciliationStatus {

    private ReconciliationStatus() {
    }

    /**
     * Return the status that overrides the condition-derived one, if any.
     *
     * <p>Precedence: {@link KubernetesConstants.ResourceStatus#PAUSED} when the
     * {@code strimzi.io/pause-reconciliation=true} annotation is set or a {@code ReconciliationPaused}
     * condition is {@code True}; then {@link KubernetesConstants.ResourceStatus#RECONCILING} when
     * {@code metadata.generation} is greater than {@code status.observedGeneration}. An absent status
     * or an {@code observedGeneration} of {@code 0} (never observed) is not treated as stale.</p>
     *
     * @param resource the Strimzi custom resource
     * @return {@code Paused}, {@code Reconciling}, or {@code null} when neither applies
     */
    public static String override(final CustomResource<?, ? extends Status> resource) {
        ObjectMeta metadata = resource.getMetadata();
        Status status = resource.getStatus();

        boolean annotated = metadata != null && metadata.getAnnotations() != null
            && "true".equalsIgnoreCase(
                metadata.getAnnotations().get(ResourceAnnotations.ANNO_STRIMZI_IO_PAUSE_RECONCILIATION));
        boolean conditioned = status != null && status.getConditions() != null
            && status.getConditions().stream().anyMatch(c ->
                StrimziConstants.Conditions.RECONCILIATION_PAUSED.equals(c.getType())
                    && KubernetesConstants.Conditions.STATUS_TRUE.equals(c.getStatus()));
        if (annotated || conditioned) {
            return KubernetesConstants.ResourceStatus.PAUSED;
        }

        if (status != null && metadata != null && metadata.getGeneration() != null
            && status.getObservedGeneration() > 0
            && metadata.getGeneration() > status.getObservedGeneration()) {
            return KubernetesConstants.ResourceStatus.RECONCILING;
        }
        return null;
    }
}
