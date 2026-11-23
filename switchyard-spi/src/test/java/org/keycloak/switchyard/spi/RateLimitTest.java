// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class RateLimitTest {

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private final RateLimit limit = new RateLimit(Duration.ofMinutes(1), new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    });

    @Test
    void allowsOneLinePerKeyAndMinute() {
        assertTrue(limit.allow("10.0.0.5"));
        now = now.plusSeconds(59);
        assertFalse(limit.allow("10.0.0.5"));
        assertTrue(limit.allow("10.0.0.6"));
        now = now.plusSeconds(1);
        assertTrue(limit.allow("10.0.0.5"));
    }
}
