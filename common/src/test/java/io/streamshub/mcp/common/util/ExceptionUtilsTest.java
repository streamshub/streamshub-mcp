/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.util;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link ExceptionUtils}.
 */
class ExceptionUtilsTest {

    private static final String STATUS = "Bad Request, status code 400";

    ExceptionUtilsTest() {
    }

    // jakarta.ws.rs Response.status() needs a JAX-RS runtime, which this module does not have.
    // The provider modules test the same path through a real REST client.
    private static WebApplicationException httpError(final String body) {
        Response response = mock(Response.class);
        when(response.getStatus()).thenReturn(400);
        when(response.getEntity()).thenReturn(body);
        when(response.hasEntity()).thenReturn(body != null);
        return new WebApplicationException(STATUS, response);
    }

    @Test
    @DisplayName("A plain-text body is appended to the status message")
    void testBackendErrorMessagePlainTextBodyAppendsBody() {
        String message = ExceptionUtils.backendErrorMessage(httpError("max entries limit per query exceeded\n"));

        assertEquals(STATUS + ": max entries limit per query exceeded", message);
    }

    @Test
    @DisplayName("The Prometheus error field is taken from a JSON body")
    void testBackendErrorMessagePrometheusJsonBodyAppendsErrorField() {
        String body = "{\"status\":\"error\",\"errorType\":\"bad_data\",\"error\":\"invalid parameter \\\"step\\\"\"}";

        assertEquals(STATUS + ": invalid parameter \"step\"", ExceptionUtils.backendErrorMessage(httpError(body)));
    }

    @Test
    @DisplayName("The OpenSearch error reason is used when there is no root cause")
    void testBackendErrorMessageOpenSearchJsonWithoutRootCauseAppendsReason() {
        String body = "{\"error\":{\"type\":\"index_not_found_exception\",\"reason\":\"no such index [logs-x]\"},"
            + "\"status\":404}";

        assertEquals(STATUS + ": no such index [logs-x]", ExceptionUtils.backendErrorMessage(httpError(body)));
    }

    @Test
    @DisplayName("A JSON body with a message field contributes that message")
    void testBackendErrorMessageJsonMessageFieldAppendsMessage() {
        assertEquals(STATUS + ": quota exceeded",
            ExceptionUtils.backendErrorMessage(httpError("{\"message\":\"quota exceeded\"}")));
    }

    @Test
    @DisplayName("A multi-line body is reduced to one line")
    void testBackendErrorMessageMultiLineBodyCollapsesWhitespace() {
        assertEquals(STATUS + ": parse error at line 1: unexpected \"}\"",
            ExceptionUtils.backendErrorMessage(httpError("parse error\tat line 1:\r\n  unexpected \"}\"\n")));
    }

    @Test
    @DisplayName("A long body is cut to the maximum length")
    void testBackendErrorMessageLongBodyIsTruncated() {
        String message = ExceptionUtils.backendErrorMessage(httpError("x".repeat(1000)));

        assertEquals(STATUS + ": " + "x".repeat(ExceptionUtils.MAX_BACKEND_MESSAGE_LENGTH) + "...", message);
    }

    @Test
    @DisplayName("A blank body leaves the status message unchanged")
    void testBackendErrorMessageBlankBodyReturnsStatusMessage() {
        assertEquals(STATUS, ExceptionUtils.backendErrorMessage(httpError("  \n")));
    }

    @Test
    @DisplayName("An HTML error page is not appended to the status message")
    void testBackendErrorMessageHtmlBodyReturnsStatusMessage() {
        String html = "  <html><body><h1>502 Bad Gateway</h1></body></html>\n";

        assertEquals(STATUS, ExceptionUtils.backendErrorMessage(httpError(html)));
    }

    @Test
    @DisplayName("A response without an entity leaves the status message unchanged")
    void testBackendErrorMessageNoEntityReturnsStatusMessage() {
        WebApplicationException e = httpError(null);

        assertEquals(STATUS, ExceptionUtils.backendErrorMessage(e));
    }

    @Test
    @DisplayName("The HTTP error is found further down the cause chain")
    void testBackendErrorMessageWrappedHttpErrorAppendsBody() {
        RuntimeException wrapped = new RuntimeException("query failed", httpError("too many outstanding requests"));

        assertEquals(STATUS + ": too many outstanding requests", ExceptionUtils.backendErrorMessage(wrapped));
    }

    @Test
    @DisplayName("A failure without an HTTP response returns the root cause message")
    void testBackendErrorMessageNoHttpErrorReturnsRootCauseMessage() {
        RuntimeException e = new RuntimeException("outer", new IOException("Connection refused"));

        assertEquals("Connection refused", ExceptionUtils.backendErrorMessage(e));
    }

    @Test
    @DisplayName("Without a message the root cause's simple class name is returned")
    void testRootCauseMessageNullMessageReturnsSimpleClassName() {
        assertEquals("IllegalStateException",
            ExceptionUtils.rootCauseMessage(new RuntimeException("outer", new IllegalStateException())));
    }

    @Test
    @DisplayName("The message of the deepest cause is returned, without exception class names")
    void testRootCauseMessageNestedCausesReturnsDeepestMessageWithoutClassName() {
        IllegalStateException e = new IllegalStateException("outer",
            new RuntimeException("middle", new ConnectException("Connection refused")));

        String message = ExceptionUtils.rootCauseMessage(e);

        assertEquals("Connection refused", message);
        assertFalse(message.contains("java."), message);
    }

    @Test
    @DisplayName("A throwable without a cause returns its own message")
    void testRootCauseMessageNoCauseReturnsOwnMessage() {
        assertEquals("boom", ExceptionUtils.rootCauseMessage(new IllegalArgumentException("boom")));
    }
}
