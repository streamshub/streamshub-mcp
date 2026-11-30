/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util.metrics;

import java.util.Collection;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Builds regex label matchers that match literal label values exactly, under both pod scraping
 * (Java regex) and Prometheus (RE2).
 */
public final class LabelValueRegex {

    private static final Pattern REGEX_META = Pattern.compile("[.\\\\+*?\\[\\]^$(){}|]");

    private LabelValueRegex() {
    }

    /**
     * Escapes the regex metacharacters in a label value, so a regex matcher matches the value
     * exactly. Uses only escapes that both Java regex and PromQL (RE2) accept, unlike
     * {@link Pattern#quote}.
     *
     * @param value the literal label value, for example a topic name such as {@code orders.v1}
     * @return the value with each metacharacter escaped
     */
    public static String quote(final String value) {
        return REGEX_META.matcher(value).replaceAll("\\\\$0");
    }

    /**
     * Builds a regex that matches any of the literal values exactly.
     *
     * @param values the literal label values
     * @return the escaped values joined with {@code |}
     */
    public static String anyOf(final Collection<String> values) {
        return values.stream().map(LabelValueRegex::quote).collect(Collectors.joining("|"));
    }
}
