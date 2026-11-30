/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import io.fabric8.kubernetes.client.KubernetesClientException;

import java.net.HttpURLConnection;

/**
 * Thrown when a Kubernetes API query fails (e.g., RBAC denial,
 * network error, API server unavailable).
 */
public class KubernetesQueryException extends RuntimeException {

    /**
     * Creates a new query exception.
     *
     * @param message context about what was being queried
     * @param cause   the original exception from the Kubernetes client
     */
    public KubernetesQueryException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Whether the API server refused the query with 403 Forbidden, for example because RBAC does not
     * grant the verb. Reads the status code of the first {@link KubernetesClientException} in the
     * cause chain; timeouts, connection errors and other status codes are not forbidden.
     *
     * @return true when the query was forbidden
     */
    public boolean isForbidden() {
        for (Throwable t = getCause(); t != null; t = t.getCause()) {
            if (t instanceof KubernetesClientException kce) {
                return kce.getCode() == HttpURLConnection.HTTP_FORBIDDEN;
            }
        }
        return false;
    }
}
