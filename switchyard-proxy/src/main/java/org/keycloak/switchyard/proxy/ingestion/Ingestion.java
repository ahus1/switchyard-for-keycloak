// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
import org.keycloak.switchyard.proxy.queue.Rates;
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
    private final RefusalPeriods refusals;
    private final Rates rates;
    @Inject
    NodeReports nodeReports;
    /** The limit each target's oversized batch was last warned about, so a limit that stays warns once (R-DLV-37). */
    private final Map<ClusterName, Long> warnedTooLarge = new EnumMap<>(ClusterName.class);
    private final Predicate<ClusterName> deliverable;

    /** The batch is larger than the target's limit in force, so it would not fit into an empty queue (R-DLV-37). */
    public static final class BatchTooLargeException extends RuntimeException {
        BatchTooLargeException(String message) {
            super(message, null, false, false);
        }
    }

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
            QueueMetrics metrics, SpillDirectory spill, Deliverable deliverable, Clock clock) {
        this(store, readiness, deliverer, worker, cutover, vertx, config, modes, tracing, metrics, spill, (Predicate<ClusterName>) deliverable, clock);
    }

    /** @param deliverable whether a batch may be delivered to a target before the answer, such as an {@code EpochGate} that also requires the target's epoch (R-ING-6) */
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, DeliveryWorker worker, CutoverRun cutover,
            Vertx vertx, SwitchyardConfig config, StateStore modes, Tracing tracing,
            QueueMetrics metrics, SpillDirectory spill, Predicate<ClusterName> deliverable) {
        this(store, readiness, deliverer, worker, cutover, vertx, config, modes, tracing, metrics, spill, deliverable, Clock.systemUTC());
    }

    /** @param clock the clock of the refusal periods, which a timer of a second ends (D-400) */
    public Ingestion(SwitchyardEventStore store, ReadinessMonitor readiness, Deliverer deliverer, DeliveryWorker worker, CutoverRun cutover,
            Vertx vertx, SwitchyardConfig config, StateStore modes, Tracing tracing,
            QueueMetrics metrics, SpillDirectory spill, Predicate<ClusterName> deliverable, Clock clock) {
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
        // R-STA-52: the rates toward a target cover the interval of the trend of the source that sends to it
        this.rates = new Rates(clock, target -> nodeReports == null ? NodeReports.RATE_WINDOW_MILLIS : nodeReports.window(target.peer()));
        this.refusals = new RefusalPeriods(clock, Duration.ofMillis(NodeReports.RATE_WINDOW_MILLIS), new RefusalPeriods.Lines() {
            @Override
            public void info(String line) {
                LOG.info(line);
            }

            @Override
            public void debug(String line) {
                LOG.debug(line);
            }
        });
        store.limitsInForce(target -> limits(this.modes.current().mode(), target.peer()));
        vertx.setPeriodic(1000, id -> tick());
        for (ClusterName cluster : ClusterName.values()) {
            synchronous.put(cluster, new AtomicInteger());
        }
    }

    /** The rates of the queue's counters, sampled by the timer of a second (D-400, D-401). */
    public Rates rates() {
        return rates;
    }

    /** Lets the periods end that the queue has left for a whole interval, which no ingest of the target need tell, and samples the counters of the rates. */
    void tick() {
        for (ClusterName target : ClusterName.values()) {
            refusals.accepting(target, store.accepting(target));
            rates.sample(target, metrics.acceptedTotal(target), metrics.deliveredTotal(target));
        }
        refusals.tick();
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
                spill.enabled() && mayBeSpilled(mode, target));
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
     * While draining, in the closing step and in an entry step toward the batch's target, it delivers the batch and answers with its outcome,
     * or with {@code QUEUED} once the forward timeout expires.
     * The future completes with the outcome known at that time and never fails for delivery reasons;
     * it fails with {@link QueueFullException} when the target's queue is at its limit in force or its spill's writer is behind (R-DLV-10, R-PRX-86).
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
        boolean beforeAnswer = draining || cutover.entering() == target;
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
            if (!stored.accepted()) {
                if (stored.rejection() == SwitchyardEventStore.Rejection.TOO_LARGE) {
                    boolean spills = limits.maySpill();
                    long limit = spills ? limits.maxSize() : limits.memorySize();
                    String option = "switchyard.queue." + (spills ? "max-size" : "memory-size");
                    String tooLarge = "the batch of " + size + " bytes is larger than the limit of the queue for " + target + " (" + option + " " + limit + " bytes)";
                    Long warned = warnedTooLarge.put(target, limit);
                    if (warned == null || warned != limit) {
                        LOG.warnf("%s, so the controller refuses it; the source's outbox keeps it and sends it again until the limit is raised", tooLarge);
                    }
                    tracing.endIngest(traced, "refused");
                    return Future.failedFuture(new BatchTooLargeException(tooLarge));
                }
                String reason;
                if (stored.rejection() == SwitchyardEventStore.Rejection.WRITER_BEHIND) {
                    reason = "the spill's disk for " + target + " is behind: too many batches wait for its writer";
                } else {
                    reason = "the queue for " + target + " is full (switchyard.queue." + (limits.maySpill() ? "max-size" : "memory-size") + ")";
                }
                refusals.refused(target, reason);
                metrics.received(target, false);
                tracing.endIngest(traced, "rejected");
                return Future.failedFuture(new QueueFullException(reason));
            }
            refusals.accepting(target, true);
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
            tracing.endIngest(traced, "queued");
            return Future.succeededFuture(new IngestResponse(seqId, DeliveryOutcome.QUEUED, queueId));
        }
        Promise<IngestResponse> promise = Promise.promise();
        long timer = vertx.setTimer(Math.max(1, config.forwardTimeout().toMillis()),
                id -> {
                    if (promise.tryComplete(new IngestResponse(seqId, DeliveryOutcome.QUEUED, queueId))) {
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
