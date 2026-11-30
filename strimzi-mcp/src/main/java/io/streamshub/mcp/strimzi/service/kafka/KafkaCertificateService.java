/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.service.kafka;

import io.fabric8.kubernetes.api.model.Secret;
import io.streamshub.mcp.common.service.KubernetesQueryException;
import io.streamshub.mcp.common.service.KubernetesResourceService;
import io.streamshub.mcp.common.util.CertificateUtils;
import io.streamshub.mcp.common.util.InputUtils;
import io.streamshub.mcp.common.util.McpErrors;
import io.streamshub.mcp.strimzi.config.StrimziConstants;
import io.streamshub.mcp.strimzi.dto.kafka.KafkaCertificateResponse;
import io.strimzi.api.ResourceLabels;
import io.strimzi.api.kafka.model.common.CertificateAuthority;
import io.strimzi.api.kafka.model.common.CertificateExpirationPolicy;
import io.strimzi.api.kafka.model.kafka.Kafka;
import io.strimzi.api.kafka.model.kafka.listener.GenericKafkaListener;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
/**
 * Service for reading TLS certificate metadata and listener authentication
 * configuration from Strimzi-managed Kubernetes secrets.
 */
@ApplicationScoped
public class KafkaCertificateService {

    private static final Logger LOG = Logger.getLogger(KafkaCertificateService.class);
    private static final CertificateExpirationPolicy DEFAULT_EXPIRATION_POLICY =
        CertificateExpirationPolicy.RENEW_CERTIFICATE;

    private static final String CLUSTER_CA_TYPE = "cluster-ca";
    private static final String CLIENTS_CA_TYPE = "clients-ca";
    private static final int SAN_GENERAL_NAME_INDEX = 1;

    @Inject
    KubernetesResourceService k8sService;

    @Inject
    KafkaService kafkaService;

    KafkaCertificateService() {
    }

    /**
     * Get TLS certificate metadata and listener authentication configuration
     * for a Kafka cluster, optionally filtered by listener name.
     *
     * @param namespace    the namespace, or null for auto-discovery
     * @param clusterName  the Kafka cluster name
     * @param listenerName optional listener name to filter results
     * @return certificate and authentication response
     */
    public KafkaCertificateResponse getCertificates(final String namespace, final String clusterName,
                                                    final String listenerName) {
        String ns = InputUtils.normalizeInput(namespace);
        String normalizedName = InputUtils.normalizeInput(clusterName);
        String normalizedListener = InputUtils.normalizeInput(listenerName);

        if (normalizedName == null) {
            throw McpErrors.invalidParams("Cluster name is required");
        }

        InputUtils.validateK8sName(normalizedName, "cluster name");

        LOG.infof("Getting certificates for cluster=%s (namespace=%s, listener=%s)",
            normalizedName, ns != null ? ns : "auto",
            normalizedListener != null ? normalizedListener : "all");

        Kafka kafka = kafkaService.findKafkaCluster(ns, normalizedName);
        String resolvedNs = kafka.getMetadata().getNamespace();

        List<KafkaCertificateResponse.ListenerAuthInfo> listenerAuth =
            extractListenerAuthentication(kafka, normalizedListener);

        if (normalizedListener != null && listenerAuth.isEmpty()) {
            throw McpErrors.invalidParams(
                "Listener '" + normalizedListener + "' not found on cluster '" + normalizedName + "'");
        }

        List<String> errors = new ArrayList<>();
        List<KafkaCertificateResponse.CertificateInfo> certificates =
            fetchCertificateMetadata(resolvedNs, normalizedName, errors);

        CertificateAuthority clusterCa = kafka.getSpec() != null ? kafka.getSpec().getClusterCa() : null;
        CertificateAuthority clientsCa = kafka.getSpec() != null ? kafka.getSpec().getClientsCa() : null;
        KafkaCertificateResponse.CaPolicyInfo clusterCaPolicy = caPolicy(clusterCa, certificates, CLUSTER_CA_TYPE);
        KafkaCertificateResponse.CaPolicyInfo clientsCaPolicy = caPolicy(clientsCa, certificates, CLIENTS_CA_TYPE);

        return KafkaCertificateResponse.of(normalizedName, resolvedNs,
            clusterCaPolicy, clientsCaPolicy, certificates, listenerAuth, errors);
    }

    /**
     * Builds the effective CA policy, applying Strimzi defaults for values that are not set in the spec.
     * Unset values are listed in {@code defaulted_fields}.
     *
     * @param caOrNull     the CA configuration from the Kafka spec, or null when omitted
     * @param certificates the certificates already fetched, used to project the renewal date
     * @param certType     the certificate type ({@code cluster-ca} or {@code clients-ca})
     * @return the effective CA policy, never null
     */
    private KafkaCertificateResponse.CaPolicyInfo caPolicy(
            final CertificateAuthority caOrNull,
            final List<KafkaCertificateResponse.CertificateInfo> certificates, final String certType) {
        List<String> defaulted = new ArrayList<>();

        int validityDays = CertificateAuthority.DEFAULT_CERTS_VALIDITY_DAYS;
        if (caOrNull != null && caOrNull.getValidityDays() > 0) {
            validityDays = caOrNull.getValidityDays();
        } else {
            defaulted.add("validity_days");
        }

        int renewalDays = CertificateAuthority.DEFAULT_CERTS_RENEWAL_DAYS;
        if (caOrNull != null && caOrNull.getRenewalDays() > 0) {
            renewalDays = caOrNull.getRenewalDays();
        } else {
            defaulted.add("renewal_days");
        }

        boolean generateCa = caOrNull == null || caOrNull.isGenerateCertificateAuthority();
        if (caOrNull == null) {
            defaulted.add("generate_certificate_authority");
        }

        CertificateExpirationPolicy policy = DEFAULT_EXPIRATION_POLICY;
        if (caOrNull != null && caOrNull.getCertificateExpirationPolicy() != null) {
            policy = caOrNull.getCertificateExpirationPolicy();
        } else {
            defaulted.add("certificate_expiration_policy");
        }

        Instant calculatedRenewal = calculateRenewalDate(certificates, certType, renewalDays);
        return new KafkaCertificateResponse.CaPolicyInfo(renewalDays, validityDays, generateCa, crdValue(policy),
            calculatedRenewal, defaulted.isEmpty() ? null : defaulted);
    }

    /**
     * The value the Kafka CRD uses for a certificate expiration policy ({@code renew-certificate},
     * {@code replace-key}); the Strimzi API enum has no accessor for it.
     *
     * @param policy the policy
     * @return the CRD value
     */
    private static String crdValue(final CertificateExpirationPolicy policy) {
        return policy.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private Instant calculateRenewalDate(
            final List<KafkaCertificateResponse.CertificateInfo> certificates, final String type, final int renewalDays) {
        return certificates.stream()
            .filter(c -> type.equals(c.type()) && !c.expired())
            .map(c -> c.notAfter().minus(java.time.Duration.ofDays(renewalDays)))
            .findFirst()
            .orElse(null);
    }

    private List<KafkaCertificateResponse.CertificateInfo> fetchCertificateMetadata(
            final String namespace, final String clusterName, final List<String> errors) {

        List<KafkaCertificateResponse.CertificateInfo> result = new ArrayList<>();

        fetchAndParseCert(namespace, clusterName,
            StrimziConstants.Secrets.CLUSTER_CA_CERT_SUFFIX, CLUSTER_CA_TYPE, result, errors);

        fetchAndParseCert(namespace, clusterName,
            StrimziConstants.Secrets.CLIENTS_CA_CERT_SUFFIX, CLIENTS_CA_TYPE, result, errors);

        return result;
    }

    private void fetchAndParseCert(final String namespace, final String clusterName,
                                   final String secretSuffix, final String certType,
                                   final List<KafkaCertificateResponse.CertificateInfo> result,
                                   final List<String> errors) {
        String secretName = clusterName + secretSuffix;
        Secret secret;
        try {
            secret = k8sService.getResource(Secret.class, namespace, secretName);
        } catch (KubernetesQueryException e) {
            LOG.warnf("Unable to read %s certificate secret %s in namespace %s: %s",
                certType, secretName, namespace, e.getMessage());
            errors.add(String.format("Unable to read %s certificate secret '%s': %s",
                certType, secretName, e.getMessage()));
            return;
        }

        if (secret == null) {
            LOG.debugf("Secret %s not found in namespace %s (RBAC may not be configured)",
                secretName, namespace);
            return;
        }

        if (!isStrimziSecret(secret, clusterName)) {
            LOG.debugf("Secret %s does not have expected strimzi.io/cluster label for cluster %s",
                secretName, clusterName);
            return;
        }

        Map<String, String> data = secret.getData();
        if (data == null || !data.containsKey(StrimziConstants.Secrets.CA_CRT_KEY)) {
            LOG.debugf("Secret %s does not contain key %s", secretName,
                StrimziConstants.Secrets.CA_CRT_KEY);
            return;
        }

        String encodedCert = data.get(StrimziConstants.Secrets.CA_CRT_KEY);
        List<X509Certificate> certs = parseCertificates(encodedCert, secretName);
        for (X509Certificate cert : certs) {
            result.add(buildCertificateInfo(secretName, certType, cert));
        }
    }

    private boolean isStrimziSecret(final Secret secret, final String clusterName) {
        Map<String, String> labels = secret.getMetadata().getLabels();
        if (labels == null) {
            return false;
        }
        return clusterName.equals(labels.get(ResourceLabels.STRIMZI_CLUSTER_LABEL));
    }

    private List<X509Certificate> parseCertificates(final String base64Encoded, final String secretName) {
        List<X509Certificate> certs = CertificateUtils.parseCertificates(base64Encoded);
        if (certs.isEmpty()) {
            LOG.debugf("No certificates parsed from secret %s", secretName);
        }
        return certs;
    }

    private KafkaCertificateResponse.CertificateInfo buildCertificateInfo(
            final String secretName, final String certType, final X509Certificate cert) {
        Instant notBefore = cert.getNotBefore().toInstant();
        Instant notAfter = cert.getNotAfter().toInstant();
        long daysUntilExpiry = CertificateUtils.calculateDaysUntilExpiry(cert);
        boolean expired = CertificateUtils.isExpired(cert);

        List<String> sans = extractSans(cert);

        return KafkaCertificateResponse.CertificateInfo.of(
            secretName,
            certType,
            cert.getSubjectX500Principal().getName(),
            cert.getIssuerX500Principal().getName(),
            notBefore,
            notAfter,
            daysUntilExpiry,
            expired,
            sans.isEmpty() ? null : sans
        );
    }

    private List<String> extractSans(final X509Certificate cert) {
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans == null) {
                return List.of();
            }
            return sans.stream()
                .map(san -> String.valueOf(san.get(SAN_GENERAL_NAME_INDEX)))
                .toList();
        } catch (CertificateParsingException e) {
            LOG.debugf("Failed to extract SANs: %s", e.getMessage());
            return List.of();
        }
    }

    private List<KafkaCertificateResponse.ListenerAuthInfo> extractListenerAuthentication(
            final Kafka kafka, final String listenerName) {
        if (kafka.getSpec() == null || kafka.getSpec().getKafka() == null
            || kafka.getSpec().getKafka().getListeners() == null) {
            return List.of();
        }

        return kafka.getSpec().getKafka().getListeners().stream()
            .filter(l -> listenerName == null || listenerName.equals(l.getName()))
            .map(this::buildListenerAuthInfo)
            .toList();
    }

    private KafkaCertificateResponse.ListenerAuthInfo buildListenerAuthInfo(
            final GenericKafkaListener listener) {
        String listenerName = listener.getName();
        String listenerType = listener.getType() != null
            ? listener.getType().toValue() : null;
        boolean tlsEnabled = listener.isTls();
        String authType = listener.getAuth() != null
            ? listener.getAuth().getType() : StrimziConstants.Listeners.NO_AUTHENTICATION;

        return KafkaCertificateResponse.ListenerAuthInfo.of(
            listenerName, listenerType, tlsEnabled, authType);
    }
}
