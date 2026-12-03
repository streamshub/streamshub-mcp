/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.api.model.storage.StorageClassBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link KubernetesResourceService} against a real fabric8 client talking to a mock API server,
 * so that API scoping and discovery behave as they do in production.
 */
@EnableKubernetesMockClient(crud = true)
class KubernetesResourceServiceMockServerTest {

    private static final String STORAGE_CLASS = "rook-ceph-block";

    KubernetesMockServer server;
    KubernetesClient client;

    private KubernetesResourceService k8s;

    KubernetesResourceServiceMockServerTest() {
    }

    @BeforeEach
    void setUp() {
        k8s = new KubernetesResourceService();
        k8s.kubernetesClient = client;
    }

    @Test
    void testGetClusterScopedResourceReadsStorageClass() {
        client.resource(new StorageClassBuilder()
            .withNewMetadata().withName(STORAGE_CLASS).endMetadata()
            .withProvisioner("rook-ceph.rbd.csi.ceph.com")
            .withAllowVolumeExpansion(true)
            .build()).create();

        StorageClass sc = k8s.getClusterScopedResource(StorageClass.class, STORAGE_CLASS);

        assertTrue(Boolean.TRUE.equals(sc.getAllowVolumeExpansion()));
    }

    @Test
    void testResourceExistsInNamespace() {
        createConfigMap("a", "x");

        assertTrue(k8s.resourceExists(ConfigMap.class, "a", "x"));
        assertFalse(k8s.resourceExists(ConfigMap.class, "a", "y"));
        assertFalse(k8s.resourceExists(ConfigMap.class, "b", "x"));
    }

    @Test
    void testResourceExistsAcrossNamespaces() {
        createConfigMap("a", "x");
        createConfigMap("b", "x");

        assertTrue(k8s.resourceExists(ConfigMap.class, null, "x"));
        assertFalse(k8s.resourceExists(ConfigMap.class, null, "y"));
    }

    @Test
    void testAllNamespaceListForbiddenIsReportedAsForbidden() {
        server.expect().get().withPath("/api/v1/configmaps")
            .andReturn(403, forbiddenStatus()).always();

        KubernetesQueryException e = assertThrows(KubernetesQueryException.class,
            () -> k8s.queryResourcesInAnyNamespace(ConfigMap.class));
        assertTrue(e.isForbidden());
        assertEquals("Failed to query ConfigMap across all namespaces (403 Forbidden); a query across all"
            + " namespaces needs cluster-wide list access, so grant the server's ServiceAccount read access"
            + " (see the RBAC documentation)",
            e.getMessage());
    }

    @Test
    void testGetResourceForbiddenIsReportedAsForbidden() {
        server.expect().get().withPath("/api/v1/namespaces/a/secrets/tls")
            .andReturn(403, forbiddenStatus()).always();

        KubernetesQueryException e = assertThrows(KubernetesQueryException.class,
            () -> k8s.getResource(Secret.class, "a", "tls"));
        assertTrue(e.isForbidden());
        assertEquals("Failed to get Secret 'tls' in namespace 'a' (403 Forbidden); grant the server's"
            + " ServiceAccount read access (see the RBAC documentation)", e.getMessage());
    }

    @Test
    @DisplayName("A failure other than 403 carries no RBAC hint")
    void testGetResourceServerErrorNoRbacHint() {
        server.expect().get().withPath("/api/v1/namespaces/a/secrets/tls")
            .andReturn(500, new StatusBuilder().withStatus("Failure").withReason("InternalError").withCode(500)
                .withMessage("etcd unavailable").build()).always();

        KubernetesQueryException e = assertThrows(KubernetesQueryException.class,
            () -> k8s.getResource(Secret.class, "a", "tls"));
        assertEquals("Failed to get Secret 'tls' in namespace 'a' (500 InternalError)", e.getMessage());
    }

    private static Status forbiddenStatus() {
        return new StatusBuilder().withStatus("Failure").withReason("Forbidden").withCode(403)
            .withMessage("forbidden").build();
    }

    private void createConfigMap(final String namespace, final String name) {
        client.resource(new ConfigMapBuilder()
            .withNewMetadata().withNamespace(namespace).withName(name).endMetadata()
            .build()).create();
    }
}
