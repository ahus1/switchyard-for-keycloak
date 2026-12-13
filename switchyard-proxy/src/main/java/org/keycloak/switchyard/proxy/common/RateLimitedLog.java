// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongFunction;

import org.jboss.logging.Logger;

/**
 * Logs a line at most once per key per interval, so a caller that repeats a failure cannot flood the log (D-178);
 * the counted variants tell how many calls of the key the line stands for.
 */
public class RateLimitedLog {

    static final int MAX_KEYS = 10_000;

    private final Logger log;
    private final Clock clock;
    private final Duration interval;
    private final Map<String, Entry> last = new HashMap<>();

    private static final class Entry {
        Instant at;
        long pending;

        Entry(Instant at) {
            this.at = at;
        }
    }

    public RateLimitedLog(Logger log) {
        this(log, Clock.systemUTC(), Duration.ofMinutes(1));
    }

    public RateLimitedLog(Logger log, Clock clock, Duration interval) {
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

    /** Logs at WARN unless the key logged within the interval; the message gets the number of calls of the key since the last line, this one included. */
    public boolean warnCounted(String key, LongFunction<String> message) {
        long count = take(key);
        if (count == 0) {
            return false;
        }
        log.warn(message.apply(count));
        return true;
    }

    /** As {@link #warnCounted}, at ERROR, for a failure that needs an administrator. */
    public boolean errorCounted(String key, LongFunction<String> message) {
        long count = take(key);
        if (count == 0) {
            return false;
        }
        log.error(message.apply(count));
        return true;
    }

    /** As {@link #warnCounted}, at INFO. */
    public boolean infoCounted(String key, LongFunction<String> message) {
        long count = take(key);
        if (count == 0) {
            return false;
        }
        log.info(message.apply(count));
        return true;
    }

    /** Forgets every key, so the next line of each key logs at once. */
    public synchronized void reset() {
        last.clear();
    }

    synchronized boolean allow(String key) {
        return take(key) > 0;
    }

    /** The calls of the key since its last line, this one included, or 0 when the interval has not passed. */
    private synchronized long take(String key) {
        Instant now = clock.instant();
        Entry previous = last.get(key);
        if (previous != null) {
            previous.pending++;
            if (now.isBefore(previous.at.plus(interval))) {
                return 0;
            }
            long count = previous.pending;
            previous.pending = 0;
            previous.at = now;
            return count;
        }
        if (last.size() >= MAX_KEYS) {
            last.values().removeIf(e -> !now.isBefore(e.at.plus(interval)));
            if (last.size() >= MAX_KEYS) {
                // every key is recent: stay bounded and log nothing new rather than grow
                return 0;
            }
        }
        last.put(key, new Entry(now));
        return 1;
    }
}
