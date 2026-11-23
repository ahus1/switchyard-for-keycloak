// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.jboss.logging.Logger;

/** Logs a WARN line at most once per key per interval, so a caller that repeats a failure cannot flood the log (D-178). */
public class RateLimitedLog {

    static final int MAX_KEYS = 10_000;

    private final Logger log;
    private final Clock clock;
    private final Duration interval;
    private final Map<String, Instant> last = new HashMap<>();

    public RateLimitedLog(Logger log) {
        this(log, Clock.systemUTC(), Duration.ofMinutes(1));
    }

    RateLimitedLog(Logger log, Clock clock, Duration interval) {
        this.log = log;
        this.clock = clock;
        this.interval = interval;
    }

    /** Logs the message at WARN unless the key logged within the interval; returns whether it logged. */
    public boolean warn(String key, String format, Object... args) {
        if (!allow(key)) {
            return false;
        }
        log.warnf(format, args);
        return true;
    }

    synchronized boolean allow(String key) {
        Instant now = clock.instant();
        Instant previous = last.get(key);
        if (previous != null && now.isBefore(previous.plus(interval))) {
            return false;
        }
        if (last.size() >= MAX_KEYS) {
            last.values().removeIf(t -> !now.isBefore(t.plus(interval)));
            if (last.size() >= MAX_KEYS) {
                // every key is recent: stay bounded and log nothing new rather than grow
                return false;
            }
        }
        last.put(key, now);
        return true;
    }
}
