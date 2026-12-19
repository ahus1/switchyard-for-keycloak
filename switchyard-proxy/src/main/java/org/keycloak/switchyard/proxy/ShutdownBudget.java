// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.time.Duration;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The public proxy's one shutdown deadline, shared by Quarkus's request wait and the departure that follows it (feature 038, R-PRX-147, R-PRX-50, D-354).
 * Quarkus waits its delay and then up to its timeout before it fires the shutdown event, so the pre-shutdown observation plus both is the latest moment of that event;
 * the time that passed since the observation, also in other callbacks and in a request wait that ended early or late, is not available again.
 * It measures with the monotonic clock and adds with saturation, and without an observation, an enabled timeout or time left it grants no departure time.
 */
final class ShutdownBudget {

    /** The longest departure wait, whatever the timeout (R-PRX-147). */
    static final Duration DEPARTURE_CAP = Duration.ofSeconds(20);
    private static final long SATURATED = Long.MAX_VALUE / 4;

    private record Deadline(long start, long span) {
    }

    private final LongSupplier nanoTime;
    private volatile Deadline deadline;

    ShutdownBudget(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /**
     * Records the pre-shutdown observation with the effective delay and timeout; a missing, zero or negative timeout leaves no deadline, as Quarkus then does not bound its wait.
     * The first observation counts.
     */
    void observe(Duration delay, Duration timeout) {
        if (deadline != null) {
            return;
        }
        long start = nanoTime.getAsLong();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return;
        }
        long delayNanos = delay == null || delay.isNegative() ? 0 : saturated(delay);
        deadline = new Deadline(start, Math.min(SATURATED, delayNanos + saturated(timeout)));
    }

    /** The time left for the departure: the rest of the shared deadline, at most {@link #DEPARTURE_CAP}, and zero when no deadline is known or it has passed. */
    Duration departureTime() {
        Deadline current = deadline;
        if (current == null) {
            return Duration.ZERO;
        }
        long left = current.span() - Math.max(0, nanoTime.getAsLong() - current.start());
        if (left <= 0) {
            return Duration.ZERO;
        }
        Duration remaining = Duration.ofNanos(left);
        return remaining.compareTo(DEPARTURE_CAP) < 0 ? remaining : DEPARTURE_CAP;
    }

    /**
     * Fixes the departure's one deadline now, the rest of the shared deadline capped at {@link #DEPARTURE_CAP}, and returns the time left against it, never negative.
     * Everything that works on the departure, such as logging, creating the client, the client's attempts and the wait for them, asks this one source instead of starting a clock of its own.
     */
    Supplier<Duration> departure() {
        long end = nanoTime.getAsLong() + departureTime().toNanos();
        return () -> Duration.ofNanos(Math.max(0, end - nanoTime.getAsLong()));
    }

    private static long saturated(Duration duration) {
        try {
            return Math.min(SATURATED, duration.toNanos());
        } catch (ArithmeticException e) {
            return SATURATED;
        }
    }
}
