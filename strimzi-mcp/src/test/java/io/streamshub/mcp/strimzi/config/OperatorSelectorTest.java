/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.config;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link OperatorSelector} parsing and its default configuration.
 */
@QuarkusTest
class OperatorSelectorTest {

    @Inject
    OperatorSelector operatorSelector;

    OperatorSelectorTest() {
    }

    @Test
    @DisplayName("Default configuration selects app=strimzi")
    void labels_defaultConfiguration_appStrimzi() {
        Map<String, String> labels = operatorSelector.labels();

        assertEquals(Map.of("app", "strimzi"), labels);
        assertEquals(OperatorSelector.DEFAULT, operatorSelector.asString());
    }

    @Test
    @DisplayName("Multiple requirements, == and spaces are parsed in order")
    void parse_multipleRequirements_orderedMap() {
        Map<String, String> labels = OperatorSelector.parse(
            " app.kubernetes.io/name = my-strimzi ,team==kafka,tier=");

        assertEquals(List.of("app.kubernetes.io/name", "team", "tier"), List.copyOf(labels.keySet()));
        assertEquals("my-strimzi", labels.get("app.kubernetes.io/name"));
        assertEquals("kafka", labels.get("team"));
        assertEquals("", labels.get("tier"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "app!=strimzi", "app in (strimzi)", "app", "!app", "app=strimzi,",
        "app=strimzi,app=other", "app=bad value", "-app=strimzi", "app=strimzi,env notin (dev)"})
    @DisplayName("Empty, set-based, inequality and malformed selectors are rejected")
    void parse_invalidSelector_throwsWithPropertyName(final String selector) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> OperatorSelector.parse(selector));

        assertTrue(e.getMessage().contains(OperatorSelector.PROPERTY), e.getMessage());
    }
}
