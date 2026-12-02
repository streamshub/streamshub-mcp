/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.auth;

import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Base JAX-RS client request filter that adds authentication headers to outgoing API calls.
 * Supports service account token, explicit bearer token, basic auth, and no-auth modes.
 * Basic auth and mTLS are handled natively by Quarkus REST client properties.
 *
 * <p>Subclasses provide the provider-specific configuration and can add
 * extra headers (e.g. tenant ID) via {@link #addProviderSpecificHeaders}.</p>
 */
public abstract class AbstractAuthFilter implements ClientRequestFilter {

    private static final Logger LOG = Logger.getLogger(AbstractAuthFilter.class);

    private final AtomicBoolean plainHttpWarned = new AtomicBoolean();

    /**
     * Returns the authentication configuration for this provider.
     *
     * @return the auth config
     */
    protected abstract AuthConfig authConfig();

    /**
     * Returns a human-readable provider name used in warning messages (e.g. "Loki", "Prometheus").
     *
     * @return the provider name
     */
    protected abstract String providerName();

    /**
     * Returns the full configuration property name for the bearer token,
     * used in warning messages when the token is missing (e.g. "mcp.log.loki.bearer-token").
     *
     * @return the bearer token property name
     */
    protected abstract String bearerTokenPropertyName();

    /**
     * Returns the authorization scheme for bearer tokens (e.g. "Bearer" for standard tokens,
     * "ApiKey" for OpenSearch API keys).
     * Default is "Bearer".
     *
     * @return the authorization scheme
     */
    protected String bearerTokenAuthScheme() {
        return "Bearer";
    }

    /**
     * Hook for subclasses to add provider-specific headers (e.g. tenant ID).
     * Default implementation does nothing.
     *
     * @param requestContext the outgoing request context
     */
    protected void addProviderSpecificHeaders(final ClientRequestContext requestContext) {
        // no-op by default
    }

    @Override
    public void filter(final ClientRequestContext requestContext) {
        addProviderSpecificHeaders(requestContext);
        addAuthentication(requestContext);
    }

    private void addAuthentication(final ClientRequestContext requestContext) {
        String authMode = authConfig().authMode().toLowerCase(Locale.ROOT);
        String authScheme = bearerTokenAuthScheme();

        switch (authMode) {
            case AuthHelper.AUTH_MODE_SA_TOKEN:
                warnOnceIfPlainHttp(requestContext.getUri());
                AuthHelper.readServiceAccountToken(authConfig().saTokenPath())
                    .ifPresent(token -> requestContext.getHeaders()
                        .putSingle("Authorization", authScheme + " " + token));
                break;
            case AuthHelper.AUTH_MODE_BEARER_TOKEN:
                AuthHelper.validateBearerToken(authConfig().bearerToken(), bearerTokenPropertyName())
                    .ifPresent(token -> requestContext.getHeaders()
                        .putSingle("Authorization", authScheme + " " + token));
                break;
            case AuthHelper.AUTH_MODE_BASIC:
                // Credentials are configured on the Quarkus REST client itself, not by this filter.
                break;
            case AuthHelper.AUTH_MODE_NONE:
                // Intentionally send no Authorization header.
                break;
            default:
                LOG.warnf("Unknown %s auth mode: '%s'. No authentication applied.",
                    providerName(), authMode);
                break;
        }
    }

    private void warnOnceIfPlainHttp(final URI uri) {
        String warning = plainHttpTokenWarning(providerName(), uri);
        if (warning != null && plainHttpWarned.compareAndSet(false, true)) {
            LOG.warn(warning);
        }
    }

    /**
     * Build the warning for a ServiceAccount token sent over a connection that is not TLS. The
     * request is still sent: plain {@code http} to an in-cluster backend is a common, deliberate
     * setup, but anyone on the network path can read the token.
     *
     * @param providerName the provider name used in the message (e.g. "Loki")
     * @param uri          the request URI (may be null)
     * @return the warning text, or {@code null} when the URI uses {@code https} or is unknown
     */
    static String plainHttpTokenWarning(final String providerName, final URI uri) {
        if (uri == null || uri.getScheme() == null || "https".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        return String.format("%s auth-mode=sa-token sends the server's ServiceAccount token over plain %s to %s;"
            + " use an https URL so the token is not readable on the network", providerName,
            uri.getScheme(), uri.getHost() + (uri.getPort() > 0 ? ":" + uri.getPort() : ""));
    }
}
