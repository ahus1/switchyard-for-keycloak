// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;

/**
 * Queue of batches per target cluster (C-8, C-12).
 * An entry is pending, in flight (claimed) or finished.
 * A claim is granted only if none of the entry's users and sessions has an in-flight entry or a lower pending entry,
 * so batches that share a user or a session are delivered one at a time in increasing {@code seqId} order (D-25).
 */
public interface SwitchyardEventStore {

    /** Assigns the next {@code seqId} and queues the batch for the peer of its source cluster; the {@code seqId} order is the call order. */
    default long store(SwitchyardBatch batch) {
        return store(batch, 0, Long.MAX_VALUE, false, Context.root()).orElseThrow();
    }

    /** As {@link #store(SwitchyardBatch, long, long, boolean, Context)} with no trace context. */
    default OptionalLong store(SwitchyardBatch batch, long size, long maxBytes, boolean draining) {
        return store(batch, size, maxBytes, draining, Context.root());
    }

    /**
     * As {@link #store(SwitchyardBatch)}, unless the target's open batches already take {@code maxBytes} or more,
     * counted by the {@code size} given for each (R-DLV-10); then it stores nothing, counts the rejection and returns empty.
     * The batch's logouts drop the sessions they supersede from queued batches, and a stored session snapshot that
     * an open logout supersedes is dropped (R-PRX-24, R-PRX-25); the dropped items are counted per target (R-PRX-26).
     * If {@code draining}, each logout (session, user or grant revoke) is also queued for the source cluster (R-PRX-27, D-55).
     * The {@code context} is kept with the batch for its delivery spans (R-TRC-2).
     */
    OptionalLong store(SwitchyardBatch batch, long size, long maxBytes, boolean draining, Context context);

    /** Claims up to {@code limit} eligible batches of the target, lowest {@code seqId} first. */
    List<QueuedBatch> claimNext(ClusterName target, int limit);

    /** Claims one specific batch under the same rules as {@link #claimNext}; empty if it is not eligible. */
    Optional<QueuedBatch> claim(ClusterName target, long seqId);

    /**
     * Finishes a claimed batch: {@link DeliveryOutcome#APPLIED} counts it delivered,
     * {@link DeliveryOutcome#FAILED} keeps it visible in {@link #failed} with {@code reason}.
     *
     * @throws IllegalStateException    if the batch is not claimed
     * @throws IllegalArgumentException for any other outcome
     */
    void complete(long seqId, DeliveryOutcome outcome, String reason);

    /**
     * Returns a claimed batch to pending after a failed attempt.
     * It is not eligible for {@code backoff}, and until it is, later batches of its users and sessions wait.
     *
     * @throws IllegalStateException if the batch is not claimed
     */
    void release(long seqId, Duration backoff, String error);

    /**
     * Counts the time since the previous call toward the retry time of each of the target's batches that failed a delivery, only while the target was ready
     * at both calls, and moves those that are not claimed and have failed for longer than {@code maxRetryTime} to {@link #failed}; it returns them (R-DLV-5).
     */
    List<FailedBatch> expire(ClusterName target, boolean ready, Duration maxRetryTime);

    /** The {@code seqId}s of the target's batches that wait for a claim, including backed-off ones. */
    Set<Long> pendingSeqIds(ClusterName target);

    /** The {@code seqId}s of the target's batches that are claimed and not yet completed or released. */
    Set<Long> inFlightSeqIds(ClusterName target);

    /** The target's pending and in-flight batches in {@code seqId} order. */
    List<QueuedBatch> open(ClusterName target);

    /** Whether a pending or in-flight batch of the target has any of the {@code keys} (D-25, R-PRX-19). */
    boolean hasOpen(ClusterName target, Set<String> keys);

    /**
     * Removes the target's pending batches, backed-off ones included, and leaves those in flight alone (R-PRX-37).
     * Returns how many it removed and their {@code seqId} range.
     */
    Purged purge(ClusterName target);

    /** The outcome of {@link #purge}; the range is null when nothing was removed. */
    record Purged(long count, Long fromSeqId, Long toSeqId) {
    }

    TargetStats stats(ClusterName target);

    /** Failed batches of the target in {@code seqId} order. */
    List<FailedBatch> failed(ClusterName target);
}
