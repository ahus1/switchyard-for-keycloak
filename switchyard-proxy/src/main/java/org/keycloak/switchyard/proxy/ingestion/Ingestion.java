// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import io.opentelemetry.context.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.queue.Deliverable;
import org.keycloak.switchyard.proxy.queue.Deliverer;
import org.keycloak.switchyard.proxy.queue.DeliveryWorker;
import org.keycloak.switchyard.proxy.queue.QueueMetrics;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.state.StateStore;

/** Accepts validated batches from either cluster in every cutover mode and answers once queued outside a cutover and delivers before it answers during one (R-ING-1, R-ING-5, R-DLV-8). */
@ApplicationScoped
public class Ingestion {

    private static final Logger LOG = Logger.getLogger(Ingestion.class);

    /** The target's queue is full, and the batch was not stored (R-DLV-10). */
    public static final class QueueFullException extends RuntimeException {
        QueueFullException(String message) {
            super(message, null, false, false);
        }
    }

    /** The batch's cluster is behind its spill and not served, and the batch holds an item that the controller does not forward late; it was not stored (R-PRX-164). */
    public static final class BehindSpillException extends RuntimeException {
        BehindSpillException(String message) {
            super(message, null, false, false);
        }
    }

    private final SwitchyardEventStore store;
    private final Deliverer deliverer;
    private final DeliveryWorker worker;
    private final CutoverRun cutover;
    private final Vertx vertx;
    private final SwitchyardConfig config;
    private final StateStore modes;
    private final Tracing tracing;
    private final QueueMetrics metrics;
    private final SpillDirectory spill;
    private final Object claimLock;
    /** The batches under synchronous delivery (R-DLV-8) per target: from the moment the batch is stored until its delivery attempt ends, as {@code backlog} needs only the count (D-290). */
    private final Map<ClusterName, AtomicInteger> synchronous = new EnumMap<>(ClusterName.class);
    private final Set<ClusterName> full = EnumSet.noneOf(ClusterName.class);
    private final Predicate<ClusterName> deliverable;

    /** The controller refused the batch at admission, before it took a {@code seqId} or changed a queue (R-ING-7, R-ING-9, R-ING-10). */
    public static final class AdmissionRefusedException extends RuntimeException {
        private final SwitchyardEventStore.Rejection reason;
        private final String queueId;

        AdmissionRefusedException(SwitchyardEventStore.Rejection reason, String queueId) {
            super("The batch was refused at admission: " + reason, null, false, false);
            this.reason = reason;
            this.queueId = queueId;
        }

        public SwitchyardEventStore.Rejection reason() {
            return reason;
        }

        /** The current incarnation ID of the target queue, for the source to send its work under (R-ING-10). */
        public String queueId() {
            return queueId;
        }
    }

    @Inject
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, DeliveryWorker worker, CutoverRun cutover,
            Vertx vertx, SwitchyardConfig config, StateStore modes, Tracing tracing,
            QueueMetrics metrics, SpillDirectory spill, Deliverable deliverable) {
        this(store, readiness, deliverer, worker, cutover, vertx, config, modes, tracing, metrics, spill, (Predicate<ClusterName>) deliverable);
    }

    /** @param deliverable whether a batch may be delivered to a target before the answer, such as an {@code EpochGate} that also requires the target's epoch (R-ING-6) */
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, DeliveryWorker worker, CutoverRun cutover,
            Vertx vertx, SwitchyardConfig config, StateStore modes, Tracing tracing,
            QueueMetrics metrics, SpillDirectory spill, Predicate<ClusterName> deliverable) {
        this.deliverable = deliverable;
        this.store = store;
        this.deliverer = deliverer;
        this.worker = worker;
        this.cutover = cutover;
        this.vertx = vertx;
        this.config = config;
        this.modes = modes;
        this.tracing = tracing;
        this.metrics = metrics;
        this.spill = spill;
        this.claimLock = deliverer.claimLock();
        for (ClusterName cluster : ClusterName.values()) {
            synchronous.put(cluster, new AtomicInteger());
        }
    }

    private static boolean refusedAtAdmission(SwitchyardEventStore.Rejection rejection) {
        return rejection == SwitchyardEventStore.Rejection.EPOCH || rejection == SwitchyardEventStore.Rejection.DEADLINE
                || rejection == SwitchyardEventStore.Rejection.QUEUE_ID;
    }

    /** The unserved cluster of a stable mode, the only one that may spill (R-PRX-68, D-223). */
    private static boolean mayBeSpilled(Mode mode, ClusterName target) {
        return mode == Mode.BLUE && target == ClusterName.GREEN || mode == Mode.GREEN && target == ClusterName.BLUE;
    }

    private SwitchyardEventStore.Limits limits(Mode mode, ClusterName source) {
        ClusterName target = source.peer();
        return new SwitchyardEventStore.Limits(config.queue().memorySize().asLongValue(), config.queue().maxSize().asLongValue(),
                spill.enabled() && mayBeSpilled(mode, target), spill.enabled() && mayBeSpilled(mode, source));
    }

    /**
     * The batches queued for {@code target} that count as backlog in the advice: every pending batch and every in-flight batch not under synchronous delivery.
     * A pending batch always counts, also one whose synchronous attempt failed and is not yet out of the set.
     */
    public long backlog(ClusterName target) {
        synchronized (claimLock) {
            TargetStats stats = store.stats(target);
            int synchronousToward = synchronous.get(target).get();
            return Math.max(0, stats.pending() + stats.inFlight() - synchronousToward);
        }
    }

    /**
     * Stores the batch for the peer of its source cluster, which assigns its {@code seqId} (R-ING-2, A-8),
     * and answers at once in the modes {@code BLUE} and {@code GREEN}, leaving the delivery to the background worker (R-DLV-8).
     * While draining, in the closing step, in an entry step toward the batch's target and while the nodes switch between the routes (R-PRX-114), it delivers the batch and answers with its outcome,
     * or with {@code QUEUED} once the forward timeout expires.
     * The future completes with the outcome known at that time and never fails for delivery reasons;
     * it fails with {@link QueueFullException} when the target's queue is at its limit in force or its spill's writer is behind (R-DLV-10, R-PRX-86).
     * It completes with the {@code seqId} 0 and the outcome {@code APPLIED} for a batch whose items the rules of R-PRX-25 dropped all (R-PRX-84), and fails with
     * {@link BehindSpillException} for a batch that holds a state snapshot, a single-use put or an item of an unknown type from a cluster behind its spill and not
     * served (R-PRX-164); the check happens in the store, under its lock.
     *
     * @param size the size of the batch's JSON, which counts towards the queue's limit
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch, long size) {
        return ingest(batch, size, Context.root());
    }

    /**
     * As {@link #ingest(SwitchyardBatch, long)}, recording the span {@code switchyard ingest} under {@code parent} while tracing is enabled (R-TRC-2).
     * The span ends when the response is known.
     */
    public Future<IngestResponse> ingest(SwitchyardBatch batch, long size, Context parent) {
        return ingest(batch, size, parent, null);
    }

    /**
     * As {@link #ingest(SwitchyardBatch, long, Context)}, once {@code admission} has passed under the store's lock (R-ING-7, R-ING-9, R-ING-10).
     * A refused batch fails the future with {@link AdmissionRefusedException}, which carries the target queue's current incarnation ID; it took no {@code seqId}
     * and changed no queue.
     * An accepted batch is answered with the incarnation ID that accepted it (R-ING-8).
     */
    public Future<IngestResponse> admit(SwitchyardBatch batch, long size, Context parent, SwitchyardEventStore.Admission admission) {
        return ingest(batch, size, parent, Objects.requireNonNull(admission));
    }

    private Future<IngestResponse> ingest(SwitchyardBatch batch, long size, Context parent, SwitchyardEventStore.Admission admission) {
        Context traced = tracing.startIngest(batch, parent);
        ClusterName target = batch.sourceCluster().peer();
        long seqId;
        Optional<QueuedBatch> claimed = Optional.empty();
        StateStore.State state = modes.current();
        Mode mode = state.mode();
        boolean draining = mode.draining();
        boolean beforeAnswer = draining || cutover.entering() == target || cutover.switchingRoutes(state);
        SwitchyardEventStore.Limits limits = limits(mode, batch.sourceCluster());
        String queueId;
        SwitchyardEventStore.Stored stored;
        synchronized (claimLock) {
            stored = admission == null
                    ? store.store(batch, size, limits, draining, traced)
                    : store.store(batch, size, limits, draining, traced, admission);
            queueId = stored.queueId();
            if (refusedAtAdmission(stored.rejection())) {
                tracing.endIngest(traced, "refused");
                return Future.failedFuture(new AdmissionRefusedException(stored.rejection(), queueId));
            }
            if (stored.rejection() == SwitchyardEventStore.Rejection.BEHIND_SPILL) {
                metrics.receivedRefused(target);
                tracing.endIngest(traced, "refused");
                return Future.failedFuture(new BehindSpillException("cluster " + batch.sourceCluster() + " is behind its spill, so the controller takes no state snapshot, "
                        + "single-use put or unknown item from it until it has caught up"));
            }
            if (stored.superseded()) {
                metrics.receivedSuperseded(target);
                tracing.endIngest(traced, "superseded");
                // R-DLV-30: nothing of the batch is left to deliver, so its source learns the outcome from this answer
                store.answeredDirectly(batch);
                return Future.succeededFuture(new IngestResponse(0, DeliveryOutcome.APPLIED, queueId));
            }
            if (!stored.accepted()) {
                String reason;
                if (stored.rejection() == SwitchyardEventStore.Rejection.WRITER_BEHIND) {
                    reason = "the spill's disk for " + target + " is behind: too many batches wait for its writer";
                } else {
                    reason = "the queue for " + target + " is full (switchyard.queue." + (limits.maySpill() ? "max-size" : "memory-size") + ")";
                }
                if (full.add(target)) {
                    LOG.warnf("%s, and the proxy rejects batches; the sources' outboxes keep them and send them again", reason);
                }
                metrics.received(target, false);
                tracing.endIngest(traced, "rejected");
                return Future.failedFuture(new QueueFullException(reason));
            }
            if (full.remove(target)) {
                LOG.infof("The queue for %s accepts batches again", target);
            }
            metrics.received(target, true);
            seqId = stored.seqId();
            tracing.setSeqId(traced, seqId);
            if (beforeAnswer) {
                synchronous.get(target).incrementAndGet();
            }
            if (beforeAnswer && deliverable.test(target) && deliverer.acquireSlots(target, 1) == 1) {
                claimed = store.claim(target, seqId);
                if (claimed.isEmpty()) {
                    deliverer.releaseSlots(target, 1);
                }
            }
            if (beforeAnswer && claimed.isEmpty()) {
                synchronous.get(target).decrementAndGet();
            }
        }
        if (claimed.isEmpty()) {
            if (!beforeAnswer) {
                worker.wake(target);
            }
            // toward a cluster that is not ready, a direct send fails as well, so it cannot overtake the batch
            if (beforeAnswer && deliverable.test(target)) {
                cutover.warnAnsweredQueued(seqId, target, batch, traced);
            }
            tracing.endIngest(traced, "queued");
            return Future.succeededFuture(new IngestResponse(seqId, DeliveryOutcome.QUEUED, queueId));
        }
        Promise<IngestResponse> promise = Promise.promise();
        long timer = vertx.setTimer(Math.max(1, config.forwardTimeout().toMillis()),
                id -> {
                    if (promise.tryComplete(new IngestResponse(seqId, DeliveryOutcome.QUEUED, queueId))) {
                        cutover.warnAnsweredQueued(seqId, target, batch, traced);
                        tracing.endIngest(traced, "queued");
                    }
                });
        deliverer.send(target, claimed.get()).onSuccess(outcome -> {
            synchronous.get(target).decrementAndGet();
            vertx.cancelTimer(timer);
            if (promise.tryComplete(new IngestResponse(seqId, outcome, queueId))) {
                if (outcome != DeliveryOutcome.QUEUED) {
                    store.answeredDirectly(batch);
                }
                tracing.endIngest(traced, outcome.name().toLowerCase(Locale.ROOT));
            }
        });
        return promise.future();
    }
}
