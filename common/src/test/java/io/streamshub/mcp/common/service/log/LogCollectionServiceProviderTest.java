/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.log;

import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.quarkus.runtime.Startup;
import io.streamshub.mcp.common.dto.LogCollectionParams;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests that {@link LogCollectionService} reports a {@code mcp.log.provider} value that matches no
 * provider as one configuration error, instead of a CDI failure for every pod.
 */
@ExtendWith(MockitoExtension.class)
class LogCollectionServiceProviderTest {

    @Mock
    Instance<LogCollectorProvider> logProvider;

    private LogCollectionService service;

    LogCollectionServiceProviderTest() {
    }

    @BeforeEach
    void setUp() {
        service = new LogCollectionService();
        service.logProvider = logProvider;
        service.providerName = "streamshub-lokki";
    }

    @Test
    @DisplayName("collectLogs with no matching provider throws once, naming the property and the valid values")
    void testCollectLogsProviderUnsatisfiedThrowsConfigurationError() {
        when(logProvider.isUnsatisfied()).thenReturn(true);
        List<Pod> pods = List.of(pod("broker-0"), pod("broker-1"));
        LogCollectionParams params = LogCollectionParams.builder(100).build();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> service.collectLogs("kafka", pods, params));

        assertEquals("No log provider matches mcp.log.provider='streamshub-lokki'. Set it to one of the bundled"
            + " providers: streamshub-kubernetes, streamshub-loki, streamshub-opensearch.", ex.getMessage());
        assertFalse(ex.getMessage().contains("broker-0"), ex.getMessage());
        verify(logProvider, never()).get();
    }

    @Test
    @DisplayName("validateConfiguration does not fail startup when no provider matches")
    void testValidateConfigurationProviderUnsatisfiedDoesNotThrow() {
        when(logProvider.isUnsatisfied()).thenReturn(true);

        service.validateConfiguration();

        verify(logProvider, never()).get();
    }

    @Test
    @DisplayName("LogCollectionService is a startup bean, so validateConfiguration runs at boot")
    void testLogCollectionServiceIsStartupBean() {
        assertTrue(LogCollectionService.class.isAnnotationPresent(Startup.class));
    }

    private static Pod pod(final String name) {
        Pod pod = new Pod();
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        pod.setMetadata(meta);
        return pod;
    }
}
