// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.keycloak.switchyard.common.ObligationCounts;
import org.keycloak.switchyard.spi.SwitchyardMetrics;

/**
 * The obligations this process committed and saw confirmed, per recording epoch, each counted once after its transaction committed (R-STA-45).
 * Retries, queue copies, dead letters and removals by an administrator or cleanup count nothing.
 * It also feeds the node's confirmed and dead-lettered outbox counters (R-MET-27).
 */
public final class ObligationCounter {

    private final UUID incarnation;
    private final Map<String, long[]> byEpoch = new HashMap<>();
    private volatile SwitchyardMetrics metrics = SwitchyardMetrics.NONE;

    public ObligationCounter(UUID incarnation) {
        this.incarnation = incarnation;
    }

    /** Counts obligations that a committed transaction recorded. */
    public synchronized void committed(String epoch, long count) {
        add(epoch, 0, count);
    }

    /** Counts obligations that a committed transaction retired as applied by the other cluster. */
    public synchronized void confirmed(String epoch, long count) {
        add(epoch, 1, count);
        if (count > 0) {
            metrics.outboxConfirmed(count);
        }
    }

    /** Counts obligations that a committed transaction made dead letters, for the metrics only. */
    public void deadLettered(long count) {
        if (count > 0) {
            metrics.outboxDeadLettered(count);
        }
    }

    public void metrics(SwitchyardMetrics metrics) {
        this.metrics = metrics;
    }

    private void add(String epoch, int index, long count) {
        if (epoch != null && count > 0) {
            byEpoch.computeIfAbsent(epoch, k -> new long[2])[index] += count;
        }
    }

    /** The counts of {@code epoch}, forgetting those of every other epoch; {@code null} without an epoch. */
    public synchronized ObligationCounts counts(String epoch) {
        if (epoch == null) {
            return null;
        }
        byEpoch.keySet().removeIf(other -> !other.equals(epoch));
        long[] counts = byEpoch.getOrDefault(epoch, new long[2]);
        return new ObligationCounts(incarnation, epoch, counts[0], counts[1]);
    }
}
