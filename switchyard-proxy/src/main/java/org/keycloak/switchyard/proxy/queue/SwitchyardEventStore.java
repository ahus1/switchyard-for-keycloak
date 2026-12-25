// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.opentelemetry.context.Context;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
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
     * The batch's logouts drop the sessions they supersede from queued batches, and a stored session snapshot that
     * an open logout supersedes is dropped (R-PRX-24, R-PRX-25); the dropped items are counted per target (R-PRX-26).
     * If {@code draining}, each logout (session, user or grant revoke) is also queued for the source cluster (R-PRX-27, D-55).
     * If {@code limits.sourceUnserved()} and the source cluster is behind its spill, the check and the split of the batch are one step under the queue's lock:
     * its snapshots are parked and its single-use puts dropped, its terminal and append-only items are queued, and its logouts, single-use removes and deletions
     * are also queued for the source cluster (R-PRX-82, R-PRX-83); a batch with items left is stored under its {@code seqId} and answered {@code 202} as any batch, and one left without items returns
     * {@link Stored#parkedAll()}, answered {@code 204} without a {@code seqId} (R-PRX-84).
     * A batch that needs an echo into a spilling source cluster whose writer is at its bound is refused with {@code WRITER_BEHIND}.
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
     *             fault, no key the source parked, and no attempt or outcome of the source that its acknowledgement has not settled (R-ING-11)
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
     * @param sourceUnserved whether the batch's source cluster is the unserved cluster of a stable mode with the spill on, so that the store splits its batch
     *                   if that cluster is behind its spill (R-PRX-82)
     */
    record Limits(long memorySize, long maxSize, boolean maySpill, boolean sourceUnserved) {

        public Limits(long memorySize, long maxSize, boolean maySpill) {
            this(memorySize, maxSize, maySpill, false);
        }

        /** The limits of a target that does not spill: {@code bytes} in memory. */
        public static Limits inMemory(long bytes) {
            return new Limits(bytes, bytes, false, false);
        }
    }

    /** Why {@link #store} refused a batch. */
    enum Rejection {
        /** The target's queue is at its limit in force (R-DLV-10). */
        QUEUE_FULL,
        /** The target's writer has too many batches waiting for it, because the spill's disk is behind (R-PRX-86). */
        WRITER_BEHIND,
        /** The controller has no established recording epoch, or the batch's epoch is absent or another (R-ING-7). */
        EPOCH,
        /** The batch's admission deadline is missing, malformed or past (R-ING-9). */
        DEADLINE,
        /** The batch's expected target queue incarnation is missing or not the current one (R-ING-10). */
        QUEUE_ID,
        /** The batch parks an item, and no slot is free for its outcome, as too many wait for the source's acknowledgement (R-DLV-31). */
        OUTCOMES_FULL
    }

    /**
     * The result of {@link #store}: the {@code seqId} of the stored batch, the reason it was refused, or {@code parked} for a batch from a cluster behind its
     * spill whose items the store parked or dropped all, which takes no {@code seqId} and no delivery (R-PRX-84).
     * The {@code queueId} is the target queue's incarnation that admitted or refused the batch through an {@link Admission}, and null without one.
     * {@code withheld} says the batch's attempt took its outcome slot at admission, as it parks an item: the source learns of it only by the callback, so
     * the answer says queued whatever its delivery does (R-DLV-30).
     */
    record Stored(long seqId, Rejection rejection, boolean parked, boolean withheld, String queueId) {

        public Stored(long seqId, Rejection rejection, boolean parked) {
            this(seqId, rejection, parked, false, null);
        }

        /** The same result under the queue incarnation {@code id}. */
        public Stored withQueueId(String id) {
            return new Stored(seqId, rejection, parked, withheld, id);
        }

        /** The same result, its outcome withheld for the callback when {@code held}. */
        public Stored withheld(boolean held) {
            return new Stored(seqId, rejection, parked, held, queueId);
        }

        public static Stored accepted(long seqId) {
            return new Stored(seqId, null, false);
        }

        public static Stored rejected(Rejection rejection) {
            return new Stored(0, Objects.requireNonNull(rejection), false);
        }

        public static Stored parkedAll() {
            return new Stored(0, null, true);
        }

        /** Whether the batch is queued, under a {@code seqId}. */
        public boolean accepted() {
            return rejection == null && !parked;
        }

        public long seqIdOrThrow() {
            if (rejection != null || parked) {
                throw new IllegalStateException("The batch was not queued: " + (parked ? "parked" : rejection));
            }
            return seqId;
        }
    }

    /** What the proxy did with an item of a cluster behind its spill (R-MET-24). */
    enum BehindAction {
        PARKED, DROPPED, FORWARDED, ECHOED
    }

    /** The key of a state snapshot that a cluster behind its spill wrote, parked for the resync after its catch-up (R-PRX-82, R-PRX-85); {@code sessionId} is null except for a session. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ParkedKey(String realm, String userId, String sessionId) {
    }

    /** The source learned the batch's outcome as applied or failed from the answer to its dispatch, so it needs no callback for it (R-DLV-31). */
    default void answeredDirectly(SwitchyardBatch batch) {
    }

    /** A resync request asks the cluster for the keys: their parked obligations wait for the resync batch that carries them (R-DLV-30). */
    default void expectResync(ClusterName cluster, Collection<ParkedKey> keys) {
    }

    /** The resync request for the keys was answered or given up: a parked obligation that no resync batch took has failed (R-RSY-9, R-SPI-113). */
    default void resyncAnswered(ClusterName cluster, Collection<ParkedKey> keys) {
    }

    /**
     * Whether the cluster is behind its spill: its queue spills, or its first batch in memory is one that it read back from the spill, or its spill was lost and not yet cleared (D-226).
     * It ends when the last batch read back is delivered; whoever waits for the end polls this.
     */
    default boolean behindSpill(ClusterName cluster) {
        return false;
    }

    /** Keys read from a key file and the generation of that file, which changes whenever a key file is retired or lost. */
    record ParkedKeys(long generation, List<ParkedKey> keys) {
    }

    /**
     * Reads the next up to {@code max} parked keys of the cluster from its key file, in the order they were parked, those the writer has written so far;
     * the one reader of the keys calls this, and a call continues where the previous one ended (R-PRX-85).
     * The generation is that of the key file at the time of the read: a reader that holds keys of an older generation holds keys of a file that is gone.
     * A key file that cannot be read is lost with its keys, which count as lost, and the call returns no keys.
     */
    default ParkedKeys readParkedKeys(ClusterName cluster, int max) {
        return new ParkedKeys(0, List.of());
    }

    /**
     * Counts {@code count} keys read from the key file of the {@code generation} as answered or given up; the key file is deleted once no parked key is left (R-PRX-85).
     * An answer for an older generation is ignored, as its keys have been counted when that file was lost.
     */
    default void answeredParkedKeys(ClusterName cluster, long generation, int count) {
    }

    /** The generation of the cluster's key file, as {@link ParkedKeys#generation()} gives it: a reader that holds keys of an older one holds keys of a file that is gone. */
    default long parkedKeysGeneration(ClusterName cluster) {
        return 0;
    }

    /**
     * What a shutdown discards of the target, for its line (R-DLV-9): the batches in memory, those in delivery, the spilled ones and the parked keys; empty when it has none.
     * It reads the counters and the ends of the queue and of the spill, no file and no batch.
     */
    default Optional<DiscardReport> discardReport(ClusterName target) {
        return Optional.empty();
    }

    /**
     * The batches of a target that a shutdown discards: all open ones in memory, of which {@code inDelivery} are claimed, and the spilled ones; {@code bytes} counts the batches in memory and the spilled ones,
     * and the range of {@code seqId}s and the time the oldest was queued cover all of them (null without any batch);
     * {@code echoes} of them carry no attempt, as the controller queued them back to the cluster that made the change (R-PRX-27, R-DLV-9).
     */
    record DiscardReport(long inMemory, long inDelivery, long spilled, long bytes, Long fromSeqId, Long toSeqId, java.time.Instant oldestQueuedAt, long parkedKeys,
            long echoes) {
    }

    /** Called with the target after the spill's reader has added a batch to its memory, so its delivery picks the batch up; not under the queue's lock. */
    default void onReadBack(Consumer<ClusterName> listener) {
    }

    /** Called with each batch whose write to the spill failed, once it is counted as failed, so it logs its resync body (R-PRX-79); not under the queue's lock. */
    default void onWriteFailed(BiConsumer<ClusterName, FailedBatch> listener) {
    }

    /** Called with the source cluster, the type and the action of items of a cluster behind its spill that the queue counted, once its lock is released, so a meter registers their series (R-MET-24). */
    default void onBehindItem(BiConsumer<ClusterName, TargetStats.ItemAction> listener) {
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
     * It also drops the parked keys of the target's cluster and its key file, resets the spill's accounting and clears its loss; the target's writer deletes the files,
     * outside the queue's lock.
     * It also empties the target's list of failed batches (R-PRX-37).
     * Returns how many batches it removed, their {@code seqId} range, how many parked keys it dropped, and how many failed batches it cleared.
     */
    Purged purge(ClusterName target);

    /**
     * Follows the controller's established recording epoch, or {@code null} while it has none (R-DLV-33): discards, without delivering them and without an
     * outcome, every target's pending batches of another epoch, those in its spill when it holds none of the established epoch, the parked keys and the failed
     * batches, as their sources cleared these obligations when the epoch ended (R-TST-35).
     * A batch in delivery finishes first; from then on the store discards a batch of another epoch whenever one would be claimed.
     * Returns per target what it discarded, as {@link #purge} does, only for the targets with something discarded; a repeated call with the same epoch discards nothing.
     */
    default Map<ClusterName, Purged> followEpoch(String established) {
        return Map.of();
    }

    /** The outcome of {@link #purge}; the range is null when no batch was removed. */
    record Purged(long count, Long fromSeqId, Long toSeqId, long parkedKeys, long failedBatches) {

        public Purged(long count, Long fromSeqId, Long toSeqId) {
            this(count, fromSeqId, toSeqId, 0, 0);
        }
    }

    TargetStats stats(ClusterName target);

    /** The latest failed batches of the target, at most 100, in the order they failed (R-STA-25). */
    List<FailedBatch> failed(ClusterName target);

    /** Empties the target's list of failed batches and its omitted count, keeps the count of all failures, and returns how many failed batches were open (R-PRX-107). */
    long clearFailed(ClusterName target);
}
