// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.function.ToLongFunction;

import org.keycloak.switchyard.common.ClusterName;

/**
 * The rates per second at which each target's queue accepted batches and the controller delivered them, from samples of the two counters over a recent interval
 * (R-STA-52, D-401), the interval of the outbox's trend for the source that sends to the target (R-STA-45). A target's rates are unknown while it has fewer than two samples, after a start or a purge.
 */
public final class Rates {

    private record Sample(long millis, long accepted, long delivered) {
    }

    private final Clock clock;
    private final ToLongFunction<ClusterName> window;
    private final Map<ClusterName, Deque<Sample>> samples = new EnumMap<>(ClusterName.class);

    /** @param window the interval in milliseconds that a target's rates cover */
    public Rates(Clock clock, ToLongFunction<ClusterName> window) {
        this.clock = clock;
        this.window = window;
        for (ClusterName target : ClusterName.values()) {
            samples.put(target, new ArrayDeque<>());
        }
    }

    /** Adds the counters' current values and drops the samples older than the interval. */
    public void sample(ClusterName target, long accepted, long delivered) {
        long now = clock.millis();
        long windowMillis = window.applyAsLong(target);
        Deque<Sample> ring = samples.get(target);
        synchronized (ring) {
            ring.addLast(new Sample(now, accepted, delivered));
            while (ring.size() > 2 && ring.peekFirst().millis() < now - windowMillis) {
                ring.removeFirst();
            }
        }
    }

    /** Forgets the samples of the target, as a purge restarts its counting. */
    public void clear(ClusterName target) {
        Deque<Sample> ring = samples.get(target);
        synchronized (ring) {
            ring.clear();
        }
    }

    /** The batches per second that the target's queue accepted, empty while unknown. */
    public OptionalDouble accepted(ClusterName target) {
        return rate(target, false);
    }

    /** The batches per second that the controller delivered to the target, empty while unknown. */
    public OptionalDouble delivered(ClusterName target) {
        return rate(target, true);
    }

    /** The interval in milliseconds that the target's rates cover. */
    public long windowMillis(ClusterName target) {
        return window.applyAsLong(target);
    }

    private OptionalDouble rate(ClusterName target, boolean delivered) {
        Deque<Sample> ring = samples.get(target);
        synchronized (ring) {
            if (ring.size() < 2) {
                return OptionalDouble.empty();
            }
            Sample oldest = ring.peekFirst();
            Sample newest = ring.peekLast();
            long millis = newest.millis() - oldest.millis();
            if (millis <= 0) {
                return OptionalDouble.empty();
            }
            long count = delivered ? newest.delivered() - oldest.delivered() : newest.accepted() - oldest.accepted();
            return OptionalDouble.of(count * 1000.0 / millis);
        }
    }
}
