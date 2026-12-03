/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;

import java.util.regex.Pattern;

/**
 * Utility methods for exception handling.
 */
public final class ExceptionUtils {

    /** Longest backend error text kept in a message, in characters. */
    static final int MAX_BACKEND_MESSAGE_LENGTH = 300;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern WHITESPACE_OR_CONTROL = Pattern.compile("[\\s\\p{Cntrl}]+");

    private ExceptionUtils() {
    }

    /**
     * Walks the cause chain to the root cause and returns its message.
     * Falls back to the root cause's simple class name if the message is null.
     *
     * @param t the throwable to extract the root cause message from
     * @return the root cause message, or simple class name if no message
     */
    public static String rootCauseMessage(final Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }

    /**
     * Returns the root cause message followed by the error text from the HTTP response body, when the
     * cause chain holds a {@link WebApplicationException} whose response has a readable body. REST
     * client failures otherwise only say {@code Bad Request, status code 400}, while the body holds
     * the reason, such as Loki's {@code max entries limit per query exceeded} or Prometheus's
     * {@code exceeded maximum resolution of 11,000 points per timeseries}.
     *
     * <p>The body text is reduced to one line of at most {@value #MAX_BACKEND_MESSAGE_LENGTH}
     * characters. From a JSON body only the error text is kept: the {@code error} string
     * (Prometheus), {@code error.root_cause[0].reason} or {@code error.reason} (OpenSearch), or
     * {@code message}.</p>
     *
     * @param t the throwable
     * @return the root cause message, with the backend's error text appended when there is one
     */
    public static String backendErrorMessage(final Throwable t) {
        String message = rootCauseMessage(t);
        String body = responseErrorText(t);
        if (body == null || message.contains(body)) {
            return message;
        }
        return message + ": " + body;
    }

    /**
     * Finds the first {@link WebApplicationException} in the cause chain and returns its response
     * body's error text, reduced to one bounded line.
     *
     * @param t the throwable
     * @return the error text, or null when there is no readable, non-blank body
     */
    static String responseErrorText(final Throwable t) {
        Throwable current = t;
        while (current != null) {
            if (current instanceof WebApplicationException wae && wae.getResponse() != null) {
                return summarize(readBody(wae.getResponse()));
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return null;
    }

    private static String readBody(final Response response) {
        try {
            if (response.getEntity() instanceof String text) {
                return text;
            }
            if (!response.hasEntity()) {
                return null;
            }
            response.bufferEntity();
            return response.readEntity(String.class);
        } catch (RuntimeException e) {
            // The body was already consumed or cannot be read as text: keep the status message only.
            return null;
        }
    }

    private static String summarize(final String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String text = body.strip();
        if (text.startsWith("<")) {
            // An HTML or XML error page from a proxy or gateway: no readable error text.
            return null;
        }
        if (text.startsWith("{")) {
            String fromJson = jsonErrorText(text);
            if (fromJson != null) {
                text = fromJson;
            }
        }
        text = WHITESPACE_OR_CONTROL.matcher(text).replaceAll(" ").strip();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > MAX_BACKEND_MESSAGE_LENGTH) {
            text = text.substring(0, MAX_BACKEND_MESSAGE_LENGTH) + "...";
        }
        return text;
    }

    private static String jsonErrorText(final String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
        JsonNode error = root.path("error");
        if (error.isTextual()) {
            return error.asText();
        }
        JsonNode reason = error.path("root_cause").path(0).path("reason");
        if (!reason.isTextual()) {
            reason = error.path("reason");
        }
        if (reason.isTextual()) {
            return reason.asText();
        }
        JsonNode message = root.path("message");
        return message.isTextual() ? message.asText() : null;
    }
}
