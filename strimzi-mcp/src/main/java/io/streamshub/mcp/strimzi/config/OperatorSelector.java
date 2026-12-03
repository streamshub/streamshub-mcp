/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.config;

import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Label selector that identifies Strimzi Cluster Operator Deployments during discovery.
 *
 * <p>Configured with {@code mcp.strimzi.operator.selector}, a Kubernetes equality-based label
 * selector such as {@code app=strimzi} (the default) or {@code app.kubernetes.io/name=my-strimzi,team=kafka}.
 * Set-based syntax ({@code in}, {@code notin}, {@code !=}, bare keys) is rejected at startup,
 * as is an empty selector, which would match every Deployment.</p>
 */
@Startup
@Singleton
public class OperatorSelector {

    /** Configuration property that holds the selector. */
    public static final String PROPERTY = "mcp.strimzi.operator.selector";

    /** Default selector: the {@code app=strimzi} label of the Strimzi install files and Helm chart. */
    public static final String DEFAULT = "app=strimzi";

    private static final Logger LOG = Logger.getLogger(OperatorSelector.class);

    private static final int MAX_NAME_LENGTH = 63;
    private static final int MAX_PREFIX_LENGTH = 253;

    private static final Pattern LABEL_KEY = Pattern.compile(
        "([a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*/)?"
            + "[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?");
    private static final Pattern LABEL_VALUE = Pattern.compile("([A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?)?");

    @ConfigProperty(name = PROPERTY, defaultValue = DEFAULT)
    String selector;

    private Map<String, String> labels;

    OperatorSelector() {
    }

    /**
     * Parse and validate the configured selector, failing start-up when it is invalid.
     */
    @PostConstruct
    void init() {
        labels = parse(selector);
        LOG.infof("Discovering Strimzi Cluster Operator Deployments with label selector '%s'", asString());
    }

    /**
     * Labels a Deployment must carry to be discovered as a Strimzi Cluster Operator.
     *
     * @return an unmodifiable, ordered map of label keys to values
     */
    public Map<String, String> labels() {
        return labels;
    }

    /**
     * The selector in canonical {@code key=value,key=value} form, for messages and logs.
     *
     * @return the selector string
     */
    public String asString() {
        return labels.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .collect(Collectors.joining(","));
    }

    /**
     * Parse an equality-based Kubernetes label selector into its label map.
     *
     * @param selector the selector, e.g. {@code app=strimzi,team==kafka}
     * @return an unmodifiable, ordered map of label keys to values
     * @throws IllegalArgumentException when the selector is blank, uses set-based or inequality
     *                                  syntax, repeats a key, or contains an invalid label key or value
     */
    public static Map<String, String> parse(final String selector) {
        if (selector == null || selector.isBlank()) {
            throw invalid(selector, "it must not be empty");
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String requirement : selector.split(",", -1)) {
            String req = requirement.trim();
            if (req.contains("!=")) {
                throw invalid(selector, "inequality '" + req + "' is not supported; use key=value");
            }
            int eq = req.indexOf('=');
            if (eq < 0) {
                throw invalid(selector, "'" + req + "' is not key=value (set-based selectors are not supported)");
            }
            String key = req.substring(0, eq).trim();
            String value = req.substring(req.startsWith("==", eq) ? eq + 2 : eq + 1).trim();
            if (!LABEL_KEY.matcher(key).matches() || !keyLengthsValid(key)) {
                throw invalid(selector, "'" + key + "' is not a valid label key");
            }
            if (!LABEL_VALUE.matcher(value).matches() || value.length() > MAX_NAME_LENGTH) {
                throw invalid(selector, "'" + value + "' is not a valid label value");
            }
            if (result.putIfAbsent(key, value) != null) {
                throw invalid(selector, "label key '" + key + "' is repeated");
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static boolean keyLengthsValid(final String key) {
        int slash = key.indexOf('/');
        String name = key.substring(slash + 1);
        return name.length() <= MAX_NAME_LENGTH && (slash < 0 || slash <= MAX_PREFIX_LENGTH);
    }

    private static IllegalArgumentException invalid(final String selector, final String reason) {
        return new IllegalArgumentException(
            "Invalid " + PROPERTY + " '" + selector + "': " + reason);
    }
}
