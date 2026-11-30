/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link KubernetesQueryException#isForbidden()}.
 */
class KubernetesQueryExceptionTest {

    KubernetesQueryExceptionTest() {
    }

    @Test
    void testForbiddenWhenCauseIs403() {
        assertTrue(new KubernetesQueryException("x",
            new KubernetesClientException("Forbidden", 403, null)).isForbidden());
    }

    @Test
    void testForbiddenWhen403IsDeeperInCauseChain() {
        assertTrue(new KubernetesQueryException("x",
            new RuntimeException(new KubernetesClientException("Forbidden", 403, null))).isForbidden());
    }

    @Test
    void testNotForbiddenForOtherStatusOrNoStatus() {
        assertFalse(new KubernetesQueryException("x",
            new KubernetesClientException("down", 503, null)).isForbidden());
        assertFalse(new KubernetesQueryException("x",
            new KubernetesClientException("unauth", 401, null)).isForbidden());
        assertFalse(new KubernetesQueryException("x", new SocketTimeoutException("timeout")).isForbidden());
        assertFalse(new KubernetesQueryException("x", null).isForbidden());
    }
}
