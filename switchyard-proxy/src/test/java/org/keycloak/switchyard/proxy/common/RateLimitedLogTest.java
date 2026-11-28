// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;

class RateLimitedLogTest {

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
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
    }

    @Test
    void logsOncePerKeyPerMinute() {
        var clock = new MutableClock();
        var log = new RateLimitedLog(Logger.getLogger(RateLimitedLogTest.class), clock, Duration.ofMinutes(1));
        assertTrue(log.warn("a", "first %s", "a"));
        assertFalse(log.warn("a", "again %s", "a"));
        assertTrue(log.warn("b", "first %s", "b"), "another key logs independently");
        clock.now = clock.now.plusSeconds(59);
        assertFalse(log.warn("a", "again %s", "a"));
        clock.now = clock.now.plusSeconds(1);
        assertTrue(log.warn("a", "after a minute %s", "a"));
        assertFalse(log.warn("a", "again %s", "a"));
    }

    @Test
    void staysBoundedAndEvictsExpiredKeys() {
        var clock = new MutableClock();
        var log = new RateLimitedLog(Logger.getLogger(RateLimitedLogTest.class), clock, Duration.ofMinutes(1));
        for (int i = 0; i < RateLimitedLog.MAX_KEYS; i++) {
            assertTrue(log.allow("k" + i));
        }
        assertFalse(log.allow("overflow"), "no new key while every entry is recent");
        clock.now = clock.now.plusSeconds(60);
        assertTrue(log.allow("overflow"), "expired entries make room");
    }

    @Test
    void countsTheCallsEachLineStandsFor() {
        var clock = new MutableClock();
        var log = new RateLimitedLog(Logger.getLogger(RateLimitedLogTest.class), clock, Duration.ofMinutes(1));
        var counts = new java.util.ArrayList<Long>();
        assertTrue(log.infoCounted("a", count -> { counts.add(count); return "a"; }));
        assertFalse(log.infoCounted("a", count -> "never"));
        assertFalse(log.warnCounted("a", count -> "never"));
        assertTrue(log.warnCounted("b", count -> { counts.add(count); return "b"; }));
        clock.now = clock.now.plusSeconds(60);
        assertTrue(log.warnCounted("a", count -> { counts.add(count); return "a"; }));
        assertEquals(java.util.List.of(1L, 1L, 3L), counts, "the line after the interval stands for the two suppressed calls and itself");
    }

    @Test
    void resetMakesTheNextLineOfEveryKeyLogAtOnce() {
        var log = new RateLimitedLog(Logger.getLogger(RateLimitedLogTest.class), new MutableClock(), Duration.ofMinutes(1));
        assertTrue(log.warn("a", "first"));
        assertFalse(log.warn("a", "again"));
        log.reset();
        assertTrue(log.warn("a", "after the reset"));
    }
}
