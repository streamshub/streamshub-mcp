/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.HttpURLConnection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Common service for Kubernetes resource operations.
 */
@ApplicationScoped
public class KubernetesResourceService {

    private static final Logger LOG = Logger.getLogger(KubernetesResourceService.class);

    @Inject
    KubernetesClient kubernetesClient;

    KubernetesResourceService() {
    }

    /** Appended to a 403 on a query in one namespace or a cluster-scoped query. */
    static final String FORBIDDEN_HINT =
        "; grant the server's ServiceAccount read access (see the RBAC documentation)";

    /** Appended to a 403 on a query across all namespaces. */
    static final String FORBIDDEN_ALL_NAMESPACES_HINT =
        "; a query across all namespaces needs cluster-wide list access, so grant the server's"
            + " ServiceAccount read access (see the RBAC documentation)";

    private String formatStatusSuffix(final Exception e) {
        return formatStatusSuffix(e, FORBIDDEN_HINT);
    }

    private String formatAllNamespacesSuffix(final Exception e) {
        return formatStatusSuffix(e, FORBIDDEN_ALL_NAMESPACES_HINT);
    }

    private String formatStatusSuffix(final Exception e, final String forbiddenHint) {
        if (e instanceof KubernetesClientException kce && kce.getCode() > 0) {
            String reason = kce.getStatus() != null && kce.getStatus().getReason() != null
                ? kce.getStatus().getReason()
                : String.valueOf(kce.getCode());
            String suffix = " (" + kce.getCode() + " " + reason + ")";
            if (kce.getCode() == HttpURLConnection.HTTP_FORBIDDEN) {
                suffix += forbiddenHint;
            }
            return suffix;
        }
        return "";
    }

    /**
     * Query resources in a namespace.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param namespace     the namespace
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResources(final Class<T> resourceClass, final String namespace) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inNamespace(namespace)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s in ns %s: %s",
                resourceClass.getSimpleName(),
                namespace, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s in namespace '%s'%s",
                    resourceClass.getSimpleName(), namespace, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Query resources across all namespaces.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResourcesInAnyNamespace(final Class<T> resourceClass) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inAnyNamespace()
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s in any ns: %s",
                resourceClass.getSimpleName(),
                e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s across all namespaces%s",
                    resourceClass.getSimpleName(), formatAllNamespacesSuffix(e)), e);
        }
    }

    /**
     * Query resources by label in a namespace.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param namespace     the namespace
     * @param labelKey      the label key
     * @param labelValue    the label value
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResourcesByLabel(final Class<T> resourceClass, final String namespace,
                                                                 final String labelKey, final String labelValue) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inNamespace(namespace)
                .withLabel(labelKey, labelValue)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s by %s=%s"
                    + " in ns %s: %s",
                resourceClass.getSimpleName(),
                labelKey, labelValue,
                namespace, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s by %s=%s in namespace '%s'%s",
                    resourceClass.getSimpleName(), labelKey, labelValue, namespace, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Query resources by label in all namespaces.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param labelKey      the label key
     * @param labelValue    the label value
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResourcesByLabelInAnyNamespace(final Class<T> resourceClass,
                                                                               final String labelKey,
                                                                               final String labelValue) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inAnyNamespace()
                .withLabel(labelKey, labelValue)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s by %s=%s: %s",
                resourceClass.getSimpleName(),
                labelKey, labelValue,
                e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s by %s=%s across all namespaces%s",
                    resourceClass.getSimpleName(), labelKey, labelValue, formatAllNamespacesSuffix(e)), e);
        }
    }

    /**
     * Query resources matching multiple labels in a namespace.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param namespace     the namespace
     * @param labels        the label key-value pairs to match
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResourcesByLabels(final Class<T> resourceClass,
                                                                   final String namespace,
                                                                   final Map<String, String> labels) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inNamespace(namespace)
                .withLabels(labels)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s by labels %s in ns %s: %s",
                resourceClass.getSimpleName(),
                labels, namespace, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s by labels %s in namespace '%s'%s",
                    resourceClass.getSimpleName(), labels, namespace, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Query resources matching multiple labels in all namespaces.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param labels        the label key-value pairs to match
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryResourcesByLabelsInAnyNamespace(final Class<T> resourceClass,
                                                                                final Map<String, String> labels) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inAnyNamespace()
                .withLabels(labels)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s by labels %s: %s",
                resourceClass.getSimpleName(),
                labels, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s by labels %s across all namespaces%s",
                    resourceClass.getSimpleName(), labels, formatAllNamespacesSuffix(e)), e);
        }
    }

    /**
     * Query cluster-scoped resources by label.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param labelKey      the label key
     * @param labelValue    the label value
     * @return list of resources found
     */
    public <T extends HasMetadata> List<T> queryClusterScopedResourcesByLabel(final Class<T> resourceClass,
                                                                              final String labelKey,
                                                                              final String labelValue) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .withLabel(labelKey, labelValue)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying cluster-scoped %s by %s=%s: %s",
                resourceClass.getSimpleName(),
                labelKey, labelValue,
                e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query cluster-scoped %s by %s=%s%s",
                    resourceClass.getSimpleName(), labelKey, labelValue, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Get a cluster-scoped resource by name (no namespace).
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param name          the resource name
     * @return the resource, or null if not found
     */
    public <T extends HasMetadata> T getClusterScopedResource(final Class<T> resourceClass, final String name) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .withName(name)
                .get();
        } catch (Exception e) {
            LOG.warnf(
                "Error getting cluster-scoped %s %s: %s",
                resourceClass.getSimpleName(),
                name, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to get cluster-scoped %s '%s'%s",
                    resourceClass.getSimpleName(), name, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Get a resource by name in a namespace.
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param namespace     the namespace
     * @param name          the resource name
     * @return the resource, or null if not found
     */
    public <T extends HasMetadata> T getResource(final Class<T> resourceClass, final String namespace, final String name) {
        try {
            return kubernetesClient
                .resources(resourceClass)
                .inNamespace(namespace)
                .withName(name)
                .get();
        } catch (Exception e) {
            LOG.warnf(
                "Error getting %s %s in ns %s: %s",
                resourceClass.getSimpleName(),
                name, namespace, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to get %s '%s' in namespace '%s'%s",
                    resourceClass.getSimpleName(), name, namespace, formatStatusSuffix(e)), e);
        }
    }

    /**
     * Check whether a resource with the given name exists. With a namespace this is a lookup by name;
     * without one, all namespaces are searched and a name found in several namespaces still counts as
     * existing (no ambiguity error).
     *
     * @param <T>           the resource type
     * @param resourceClass the resource class
     * @param namespace     the namespace, or null to search all namespaces
     * @param name          the resource name
     * @return true if at least one resource with that name exists
     * @throws KubernetesQueryException if the Kubernetes API call fails
     */
    public <T extends HasMetadata> boolean resourceExists(final Class<T> resourceClass, final String namespace,
                                                          final String name) {
        if (namespace != null) {
            return getResource(resourceClass, namespace, name) != null;
        }
        return queryResourcesInAnyNamespace(resourceClass).stream()
            .anyMatch(r -> r.getMetadata() != null && Objects.equals(r.getMetadata().getName(), name));
    }

    /**
     * Query generic (un-typed) resources by label in a namespace. Used for resources that have
     * no fabric8 model class on the classpath (for example OpenShift {@code build.openshift.io/v1}
     * Builds, which are read without an {@code openshift-client} dependency).
     * <p>
     * The resource is identified by an explicit {@link ResourceDefinitionContext} (group, version,
     * plural) rather than by API version and kind. A kind-based lookup takes the first discovery entry
     * with that kind, which can be a subresource that reuses the kind (on OpenShift,
     * {@code buildconfigs/webhooks} reports kind {@code Build} and is listed before {@code builds}).
     *
     * @param context    the resource definition (group, version, kind, plural, scope)
     * @param namespace  the namespace
     * @param labelKey   the label key
     * @param labelValue the label value
     * @return list of generic resources found
     */
    public List<GenericKubernetesResource> queryGenericResourcesByLabel(final ResourceDefinitionContext context,
                                                                        final String namespace, final String labelKey,
                                                                        final String labelValue) {
        try {
            return kubernetesClient
                .genericKubernetesResources(context)
                .inNamespace(namespace)
                .withLabel(labelKey, labelValue)
                .list()
                .getItems();
        } catch (Exception e) {
            LOG.warnf(
                "Error querying %s.%s by %s=%s in ns %s: %s",
                context.getPlural(), context.getGroup(), labelKey, labelValue, namespace, e.getMessage());
            throw new KubernetesQueryException(
                String.format("Failed to query %s.%s by %s=%s in namespace '%s'%s",
                    context.getPlural(), context.getGroup(), labelKey, labelValue, namespace,
                    formatStatusSuffix(e)), e);
        }
    }
}
