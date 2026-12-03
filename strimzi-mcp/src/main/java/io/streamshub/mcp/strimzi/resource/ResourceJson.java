/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.strimzi.resource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkiverse.mcp.server.CacheControl;
import io.quarkiverse.mcp.server.CacheScope;
import io.streamshub.mcp.common.guardrail.Redactor;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Serializes the content of MCP resources ({@code resources/read}) with the same redaction the
 * tool responses get from {@code LogRedactionGuardrail}. Resource templates and the dynamic
 * resources of {@link ResourceSubscriptionManager} do not pass through the tool guardrails, so
 * every resource body must be written with {@link #write(Object)}.
 */
@Singleton
public class ResourceJson {

    /** Cache hint of the dynamic resources: the same 30 seconds and private scope as the resource templates. */
    static final CacheControl DYNAMIC_RESOURCE_CACHE = new CacheControl(30000, CacheScope.PRIVATE);

    @Inject
    ObjectMapper objectMapper;

    @Inject
    Redactor redactor;

    ResourceJson() {
    }

    /**
     * Serialize a resource body to JSON after redacting sensitive values.
     *
     * @param data the response object to serialize; it is not modified
     * @return the redacted JSON text
     * @throws JsonProcessingException if serialization fails
     */
    public String write(final Object data) throws JsonProcessingException {
        return objectMapper.writeValueAsString(redactor.redactedCopy(objectMapper, data));
    }
}
