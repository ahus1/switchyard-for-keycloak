// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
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
        return store(batch, 0, Limits.inMemory(Long.MAX_VALUE), false, Context.root()).seqIdOrThrow();
    }

    /** As {@link #store(SwitchyardBatch, long, Limits, boolean, Context)} with no trace context. */
    default Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining) {
        return store(batch, size, limits, draining, Context.root());
    }

    /**
     * As {@link #store(SwitchyardBatch)}, unless the target's queue is at its limit in force (R-DLV-10), which {@code limits} gives: for a target that may spill,
     * all its queued bytes, in memory and in the spill, against the maximum; otherwise the bytes in memory against the memory size.
     * Then it stores nothing, counts the rejection and returns it with its reason.
     * A target that may spill takes a batch to the spill once the bytes in memory would pass the memory size, and keeps doing so until it has read the spill back,
     * so no batch passes another (R-PRX-68, R-PRX-78); the {@code seqId} is assigned and the batch handed to the target's writer under the queue's lock,
     * and the call returns without waiting for the write (R-PRX-86).
     * The batch's logouts drop the sessions they supersede from queued batches, and a stored session snapshot that
     * an open logout supersedes is dropped (R-PRX-24, R-PRX-25); the dropped items are counted per target (R-PRX-26).
     * If {@code draining}, each logout (session, user or grant revoke) is also queued for the source cluster (R-PRX-27, D-55).
     * The {@code context} is kept with the batch for its delivery spans (R-TRC-2).
     */
    Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context);

    /**
     * The limits of one {@link #store} call (D-223).
     *
     * @param memorySize the bytes of batches in memory per target; the limit in force of a target that may not spill
     * @param maxSize    the bytes of all queued batches, memory and spill, that a target that may spill takes
     * @param maySpill   whether the target may spill: the mode is stable, the target is the unserved cluster and the spill is on
     */
    record Limits(long memorySize, long maxSize, boolean maySpill) {

        /** The limits of a target that does not spill: {@code bytes} in memory. */
        public static Limits inMemory(long bytes) {
            return new Limits(bytes, bytes, false);
        }
    }

    /** Why {@link #store} refused a batch. */
    enum Rejection {
        /** The target's queue is at its limit in force (R-DLV-10). */
        QUEUE_FULL,
        /** The target's writer has too many batches waiting for it, because the spill's disk is behind (R-PRX-86). */
        WRITER_BEHIND
    }

    /** The result of {@link #store}: the {@code seqId} of the stored batch, or the reason it was refused. */
    record Stored(long seqId, Rejection rejection) {

        public static Stored accepted(long seqId) {
            return new Stored(seqId, null);
        }

        public static Stored rejected(Rejection rejection) {
            return new Stored(0, Objects.requireNonNull(rejection));
        }

        public boolean accepted() {
            return rejection == null;
        }

        public long seqIdOrThrow() {
            if (rejection != null) {
                throw new IllegalStateException("The batch was rejected: " + rejection);
            }
            return seqId;
        }
    }

    /** Called with the target after the spill's reader has added a batch to its memory, so its delivery picks the batch up; not under the queue's lock. */
    default void onReadBack(Consumer<ClusterName> listener) {
    }

    /** Called with each batch whose write to the spill failed, once it is counted as failed, so it logs its resync body (R-PRX-79); not under the queue's lock. */
    default void onWriteFailed(BiConsumer<ClusterName, FailedBatch> listener) {
    }

    /** Stops the spill's threads and deletes its files. */
    default void close() {
    }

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
