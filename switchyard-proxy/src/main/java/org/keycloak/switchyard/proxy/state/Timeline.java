// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The latest changes of mode and capture state with their times, kept in the state file (R-STA-16).
 * It holds at most {@link #LIMIT} entries; the oldest go first, and {@code dropped} counts them since the last clearing.
 * Only an operator clears it (R-STA-17).
 */
public record Timeline(List<Entry> entries, long dropped) {

    public static final int LIMIT = 100;

    public enum Kind { MODE, CAPTURE, CLEARED, DEADLINE, CLOSING, REFUSED, RULES, START, STOP }

    /** The counters of one cluster's queue at a switch. */
    public record Counters(long pending, long delivered, long failed, long rejected) {
    }

    /**
     * One change; {@code from} and {@code to} are the mode or capture state and are null for a clearing, {@code by} is the caller's address
     * or the source of a change that no caller made.
     * {@code drainMillis} is on a change of mode out of a draining mode, and {@code counters} on every change of mode.
     * {@code deadline} is the drain's deadline on a change of mode into a draining mode and on a {@code DEADLINE} entry, which records a new request
     * that moved it; a {@code CLOSING} entry records that the drain ended and the closing step began, and both name the draining mode in {@code to}.
     * {@code forcedPending} is on a request that forced the cutover (R-PRX-46): the batches pending toward the target at that moment.
     * A {@code REFUSED} entry records a cutover that the entry step refused (R-DLV-13): {@code from} is the mode that stays, {@code to} the requested one,
     * and {@code pendingBatches} the batches queued toward the target that were not applied, or that included one too old.
     * {@code rulesHash} is the SHA-256 hash of the operator's rules file on a {@code RULES} entry, a {@code START} entry and a {@code CAPTURE} entry to {@code RECORDING}
     * (R-STA-21); a {@code START} entry also has the proxy's {@code version} and whether its {@code lastStopGraceful}, and a {@code STOP} entry the {@code counters}
     * of each cluster's queue (R-STA-22).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entry(Instant at, Kind kind, String from, String to, String by, Long drainMillis, Map<ClusterName, Counters> counters,
            Instant deadline, Long forcedPending, Long pendingBatches, String rulesHash, String version, Boolean lastStopGraceful) {

        public Entry(Instant at, Kind kind, String from, String to, String by, Long drainMillis, Map<ClusterName, Counters> counters,
                Instant deadline, Long forcedPending, Long pendingBatches) {
            this(at, kind, from, to, by, drainMillis, counters, deadline, forcedPending, pendingBatches, null, null, null);
        }

        public Entry(Instant at, Kind kind, String from, String to, String by, Long drainMillis, Map<ClusterName, Counters> counters,
                Instant deadline, Long forcedPending) {
            this(at, kind, from, to, by, drainMillis, counters, deadline, forcedPending, null);
        }

        public Entry(Instant at, Kind kind, String from, String to, String by, Long drainMillis, Map<ClusterName, Counters> counters,
                Instant deadline) {
            this(at, kind, from, to, by, drainMillis, counters, deadline, null, null);
        }

        public Entry(Instant at, Kind kind, String from, String to, String by, Long drainMillis, Map<ClusterName, Counters> counters) {
            this(at, kind, from, to, by, drainMillis, counters, null, null, null);
        }
    }

    public Timeline {
        entries = List.copyOf(entries);
        if (entries.size() > LIMIT) {
            dropped += entries.size() - LIMIT;
            entries = entries.subList(entries.size() - LIMIT, entries.size());
        }
    }

    public static Timeline empty() {
        return new Timeline(List.of(), 0);
    }

    public Timeline with(Entry entry) {
        var all = new ArrayList<>(entries);
        all.add(entry);
        return new Timeline(all, dropped);
    }
}
