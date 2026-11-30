/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util.metrics;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LabelValueRegexTest {

    LabelValueRegexTest() {
    }

    @Test
    void quoteMatchesTheValueExactly() {
        String regex = LabelValueRegex.quote("orders.v1");

        assertEquals("orders\\.v1", regex);
        assertTrue(Pattern.matches(regex, "orders.v1"));
        assertFalse(Pattern.matches(regex, "ordersXv1"));
    }

    @Test
    void anyOfJoinsTheQuotedValues() {
        String regex = LabelValueRegex.anyOf(List.of("data-0", "a|b"));

        assertEquals("data-0|a\\|b", regex);
        assertTrue(Pattern.matches(regex, "a|b"));
        assertFalse(Pattern.matches(regex, "a"));
    }
}
