/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.opensearch;

import io.streamshub.mcp.common.dto.LogCollectionParams;
import io.streamshub.mcp.common.dto.LogFetchRequest;
import io.streamshub.mcp.common.service.log.LogQueryException;
import io.streamshub.mcp.opensearch.config.OpenSearchConfig;
import io.streamshub.mcp.opensearch.service.OpenSearchClient;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Tests that a search OpenSearch rejects fails with OpenSearch's reason from the response body,
 * without the pod name.
 */
class OpenSearchLogProviderBackendErrorTest {

    private OpenSearchLogProvider provider;
    private OpenSearchClient client;

    OpenSearchLogProviderBackendErrorTest() {
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        OpenSearchConfig config = Mockito.mock(OpenSearchConfig.class);
        OpenSearchConfig.FieldConfig fields = Mockito.mock(OpenSearchConfig.FieldConfig.class);
        when(config.field()).thenReturn(fields);
        when(config.indexPattern()).thenReturn("kubernetes-*");
        when(config.filterLookback()).thenReturn(Duration.ofHours(1));
        when(fields.namespace()).thenReturn("kubernetes.namespace_name");
        when(fields.pod()).thenReturn("kubernetes.pod_name");
        when(fields.container()).thenReturn("kubernetes.container_name");
        when(fields.message()).thenReturn("message");
        when(fields.timestamp()).thenReturn("@timestamp");

        client = Mockito.mock(OpenSearchClient.class);
        Instance<OpenSearchClient> clientInstance = Mockito.mock(Instance.class);
        when(clientInstance.get()).thenReturn(client);

        provider = new OpenSearchLogProvider();
        provider.config = config;
        provider.opensearchClient = clientInstance;
    }

    @Test
    @DisplayName("A rejected search fails with the root cause reason from OpenSearch's error body")
    void testFetchLogsOpenSearchRejectsSearchMessageCarriesRootCauseReason() {
        String body = "{\"error\":{\"root_cause\":[{\"type\":\"illegal_argument_exception\","
            + "\"reason\":\"Result window is too large, from + size must be less than or equal to: [10000]\"}],"
            + "\"type\":\"search_phase_execution_exception\",\"reason\":\"all shards failed\"},\"status\":400}";
        when(client.search(anyString(), anyString())).thenThrow(new WebApplicationException(
            "Bad Request, status code 400", Response.status(400).entity(body).build()));

        LogQueryException ex = assertThrows(LogQueryException.class,
            () -> provider.fetchLogs(LogFetchRequest.from("kafka", "my-cluster-kafka-0",
                LogCollectionParams.builder(100).sinceSeconds(600).build())));

        assertEquals("OpenSearch query failed: Bad Request, status code 400:"
            + " Result window is too large, from + size must be less than or equal to: [10000]", ex.getMessage());
    }
}
