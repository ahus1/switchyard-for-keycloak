// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.opentelemetry.context.Context;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.QueuedBatch;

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
     * The {@code context} is kept with the batch for its delivery spans (R-TRC-2).
     */
    Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context);

    /**
     * As {@link #store(SwitchyardBatch, long, Limits, boolean, Context)}, once {@code admission} has passed under the queue's lock, immediately before the store
     * splits, sequences or changes anything (R-ING-7, R-ING-9, R-ING-10).
     * A refusal stores nothing, takes no {@code seqId}, changes no queue and counts no rejection of the queue.
     * The result carries the target queue's incarnation ID that admitted or refused the batch, checked in the same step, so a concurrent purge cannot admit work
     * checked against the previous queue into its replacement.
     */
    default Stored store(SwitchyardBatch batch, long size, Limits limits, boolean draining, Context context, Admission admission) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no admission fence");
    }

    /**
     * Whether the target's queue accepts batches: it does not while it refuses for lack of room until its bytes fall below three quarters of the limit in
     * force at this moment, nor while its spill's writer is behind (R-DLV-36); it changes nothing else.
     */
    default boolean accepting(ClusterName target) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no admission state");
    }

    /**
     * The target's admission with the time since when it refuses and the time of its last refusal, for the status (R-STA-51); it judges as {@link #accepting} does.
     *
     * @param accepting whether the queue accepts batches
     * @param refusingSince when the queue began to refuse, null while it accepts
     * @param lastRefusal when it last refused a batch, null if it did not since it was created or purged
     */
    record QueueAdmission(boolean accepting, Instant refusingSince, Instant lastRefusal) {
    }

    default QueueAdmission admission(ClusterName target) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no admission state");
    }

    /** Sets the limits in force per target, which {@link #accepting} judges the watermark by; the limits of the last batch offered apply until then. */
    default void limitsInForce(java.util.function.Function<ClusterName, Limits> limits) {
    }

    /**
     * The current incarnation ID of the target's queue: fresh for each target when the store is created, before it accepts work, and replaced by each purge of
     * that target alone (R-DLV-29, R-PRX-37).
     */
    default String queueId(ClusterName target) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no queue incarnations");
    }

    /**
     * The direction from a source to its peer, sampled at once.
     *
     * @param queueId the current incarnation of the peer's queue
     * @param idle whether that incarnation holds nothing of the direction that is unresolved: no batch in memory, in delivery or in the spill, no spill
     *             fault, and no attempt or outcome of the source that its acknowledgement has not settled (R-ING-11)
     */
    record Direction(String queueId, boolean idle) {
    }

    /** The direction from {@code source}, from one consistent view of the queue and the outcomes it tracks; it changes nothing (R-ING-8, R-ING-11). */
    default Direction direction(ClusterName source) {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no queue incarnations");
    }

    /** The check of {@link #store(SwitchyardBatch, long, Limits, boolean, Context, Admission)} that runs under the queue's lock. */
    @FunctionalInterface
    interface Admission {

        /** The reason to refuse the batch, or null to admit it; {@code queueId} is the current incarnation ID of the batch's target queue. */
        Rejection check(String queueId);
    }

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
        /** The batch is larger than the target's limit in force, so it would not fit into an empty queue (R-DLV-37). */
        TOO_LARGE,
        /** The target's writer has too many batches waiting for it, because the spill's disk is behind (R-PRX-86). */
        WRITER_BEHIND,
        /** The controller has no established recording epoch, or the batch's epoch is absent or another (R-ING-7). */
        EPOCH,
        /** The batch's admission deadline is missing, malformed or past (R-ING-9). */
        DEADLINE,
        /** The batch's expected target queue incarnation is missing or not the current one (R-ING-10). */
        QUEUE_ID
    }

    /**
     * The result of {@link #store}: the {@code seqId} of the stored batch or the reason it was refused.
     * The {@code queueId} is the target queue's incarnation that admitted or refused the batch through an {@link Admission}, and null without one.
     */
    record Stored(long seqId, Rejection rejection, String queueId) {

        /** The same result under the queue incarnation {@code id}. */
        public Stored withQueueId(String id) {
            return new Stored(seqId, rejection, id);
        }

        public static Stored accepted(long seqId) {
            return new Stored(seqId, null, null);
        }

        public static Stored rejected(Rejection rejection) {
            return new Stored(0, Objects.requireNonNull(rejection), null);
        }

        /** Whether the batch is queued, under a {@code seqId}. */
        public boolean accepted() {
            return rejection == null;
        }

        public long seqIdOrThrow() {
            if (rejection != null) {
                throw new IllegalStateException("The batch was not queued: " + rejection);
            }
            return seqId;
        }
    }

    /** The source learned the batch's outcome as applied or failed from the answer to its dispatch, so it needs no callback for it (R-DLV-31). */
    default void answeredDirectly(SwitchyardBatch batch) {
    }

    /** Called with the target after the spill's reader has added a batch to its memory, so its delivery picks the batch up; not under the queue's lock. */
    default void onReadBack(Consumer<ClusterName> listener) {
    }

    /** Called with each batch whose write to the spill failed, once it is counted as failed, so it logs its diagnostics (R-PRX-79); not under the queue's lock. */
    default void onWriteFailed(BiConsumer<ClusterName, FailedBatch> listener) {
    }

    /** Called with the target and the nanoseconds of each write of a batch to the spill, failed ones too; not under the queue's lock (R-MET-23). */
    default void onSpillWrite(BiConsumer<ClusterName, Long> listener) {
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
     * {@link DeliveryOutcome#FAILED} counts it failed, with {@code reason} as the last error.
     *
     * @throws IllegalStateException    if the batch is not claimed
     * @throws IllegalArgumentException for any other outcome
     */
    void complete(long seqId, DeliveryOutcome outcome, String reason);

    /** Finishes a claimed batch as applied and hands the target's lists of its answer to the batch's outcome (R-APL-42). */
    void applied(long seqId, List<ApplyAnswer.Listing> listed);

    /**
     * Finishes a claimed batch that the target refused with {@code CROSSING_CHANGE}: it leaves the queue without a retry, counts neither as delivered nor as
     * failed, and its outcome names the refusal (R-DLV-34).
     *
     * @throws IllegalStateException if the batch is not claimed
     */
    void returned(long seqId, List<CrossingChange> changes);

    /**
     * Finishes a claimed batch that the target returned with {@code missing_reference}: it leaves the queue without a retry, counts neither as delivered nor as
     * failed, and its outcome carries the code and the missing object (R-DLV-35).
     *
     * @throws IllegalStateException if the batch is not claimed
     */
    void returned(long seqId, MissingReference.Refusal refusal);

    /**
     * Returns a claimed batch to pending after a failed attempt.
     * It is not eligible for {@code backoff}, and until it is, later batches of its users and sessions wait.
     *
     * @throws IllegalStateException if the batch is not claimed
     */
    void release(long seqId, Duration backoff, String error);

    /**
     * Counts the time since the previous call toward the retry time of each of the target's batches that failed a delivery, only while the target was ready
     * at both calls, and gives up those that are not claimed and have failed for longer than {@code maxRetryTime}, counts them failed and returns them (R-DLV-5).
     */
    List<FailedBatch> expire(ClusterName target, boolean ready, Duration maxRetryTime);

    /** The target's pending and in-flight batches in {@code seqId} order. */
    List<QueuedBatch> open(ClusterName target);

    /**
     * The stage of the latest pending or in-flight batch of the target that has any of the {@code keys} (D-25, R-PRX-19), which completes with the end of that batch
     * and never with a failed attempt (R-PRX-96); empty when no batch has one.
     * The stage completes after the store has left its lock (R-PRX-97), on the thread that ended the batch.
     * A batch before it may still be queued, so a caller that needs none asks again on each completion.
     */
    Optional<CompletionStage<Void>> blocking(ClusterName target, Set<String> keys);

    /** The ingest span contexts of up to {@code max} of the batches that {@link #blocking} could wait for, the latest first, for the links of a hold's span (R-TRC-8). */
    default List<Context> blockingContexts(ClusterName target, Set<String> keys, int max) {
        return List.of();
    }

    /**
     * Removes the target's pending batches, backed-off ones included, those in its spill too, and leaves those in flight alone (R-PRX-37).
     * It also resets the spill's accounting and clears its loss; the target's writer deletes the files, outside the queue's lock.
     * Returns how many batches it removed and their {@code seqId} range.
     */
    Purged purge(ClusterName target);

    /**
     * Follows the controller's established recording epoch, or {@code null} while it has none (R-DLV-33): discards, without delivering them and without an
     * outcome, every target's pending batches of another epoch and those in its spill when it holds none of the established epoch,
     * as their sources cleared these obligations when the epoch ended (R-TST-35).
     * A batch in delivery finishes first; from then on the store discards a batch of another epoch whenever one would be claimed.
     * Returns per target what it discarded, as {@link #purge} does, only for the targets with something discarded; a repeated call with the same epoch discards nothing.
     */
    default Map<ClusterName, Purged> followEpoch(String established) {
        return Map.of();
    }

    /** The outcome of {@link #purge}; the range is null when no batch was removed. */
    record Purged(long count, Long fromSeqId, Long toSeqId) {
    }

    TargetStats stats(ClusterName target);
}
