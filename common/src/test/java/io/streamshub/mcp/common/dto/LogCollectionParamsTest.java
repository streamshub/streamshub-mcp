/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests for the minutes-to-seconds conversion of {@link LogCollectionParams}.
 */
class LogCollectionParamsTest {

    LogCollectionParamsTest() {
    }

    @Test
    @DisplayName("Minutes are converted to seconds")
    void toSeconds_minutes_returnsSeconds() {
        assertEquals(1800, LogCollectionParams.toSeconds(30));
    }

    @Test
    @DisplayName("Null minutes stay null")
    void toSeconds_null_returnsNull() {
        assertNull(LogCollectionParams.toSeconds(null));
    }

    @Test
    @DisplayName("A window whose seconds overflow int is capped instead of turning negative")
    void toSeconds_overflowingMinutes_capsAtIntMax() {
        // 35,791,395 minutes * 60 = 2,147,483,700 > Integer.MAX_VALUE; int arithmetic gave -2,147,483,596.
        assertEquals(Integer.MAX_VALUE, LogCollectionParams.toSeconds(35_791_395));
        assertEquals(Integer.MAX_VALUE, LogCollectionParams.toSeconds(Integer.MAX_VALUE));
    }

    @Test
    @DisplayName("The builder's sinceMinutes sets sinceSeconds without overflow")
    void builderSinceMinutes_largeValue_setsCappedSinceSeconds() {
        assertEquals(Integer.MAX_VALUE,
            LogCollectionParams.builder(10).sinceMinutes(100_000_000).build().sinceSeconds());
        assertEquals(600, LogCollectionParams.builder(10).sinceMinutes(10).build().sinceSeconds());
    }
}
