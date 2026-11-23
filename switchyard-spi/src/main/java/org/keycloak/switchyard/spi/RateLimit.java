// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Allows one log line per key and interval, so a flood of failures leaves the log readable (D-178). */
public final class RateLimit {

    private static final int MAX_KEYS = 10_000;

    private final Duration interval;
    private final Clock clock;
    private final ConcurrentMap<String, Instant> lastAllowed = new ConcurrentHashMap<>();

    public RateLimit(Duration interval, Clock clock) {
        this.interval = interval;
        this.clock = clock;
    }

    /** Whether a line for the key may be logged now; if so, the next one may be logged after the interval. */
    public boolean allow(String key) {
        Instant now = clock.instant();
        if (lastAllowed.size() >= MAX_KEYS) {
            lastAllowed.values().removeIf(last -> !last.plus(interval).isAfter(now));
            if (lastAllowed.size() >= MAX_KEYS && !lastAllowed.containsKey(key)) {
                // every key is recent: stay bounded and log nothing new rather than grow
                return false;
            }
        }
        boolean[] allowed = {false};
        lastAllowed.compute(key, (k, last) -> {
            if (last == null || !last.plus(interval).isAfter(now)) {
                allowed[0] = true;
                return now;
            }
            return last;
        });
        return allowed[0];
    }
}
