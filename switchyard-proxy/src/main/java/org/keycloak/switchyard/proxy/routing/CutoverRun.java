// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ResyncRequest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * The state machine of a cutover (D-173, R-PRX-42 … R-PRX-45).
 * Only the drain is a mode that the state file keeps, with its deadline; the closing step follows from the deadline, so a restarted proxy resumes
 * the drain, or the closing step if the deadline passed.
 * In the closing step the proxy routes nothing to the drained-from cluster, and the mode becomes the target's once the requests in flight
 * to the drained-from cluster have finished and the target's queue is empty.
 * Keycloak answers a request only after the extension's dispatch (A-63, D-176), so a request that has finished has its batches in the queue.
 */
@ApplicationScoped
public class CutoverRun {

    private static final Logger LOG = Logger.getLogger(CutoverRun.class);
    private static final long TICK_MILLIS = 50;
    /** How long the entry step waits for the batches queued at the request, and the age of a batch that refuses the request at once (R-DLV-13). */
    public static final Duration ENTRY_LIMIT = Duration.ofSeconds(10);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Decides the cluster of a request from the state at the moment it is counted. */
    @FunctionalInterface
    interface Router {
        ClusterName route(StateStore.State state, boolean closing);
    }

    /** A public request counted as in flight to a cluster until it is released. */
    static final class Admission {
        private final CutoverRun run;
        private final ClusterName cluster;
        private final StateStore.State state;
        private final AtomicBoolean released = new AtomicBoolean();

        private Admission(CutoverRun run, ClusterName cluster, StateStore.State state) {
            this.run = run;
            this.cluster = cluster;
            this.state = state;
        }

        ClusterName cluster() {
            return cluster;
        }

        /** The state that the request was routed under. */
        StateStore.State state() {
            return state;
        }

        void release() {
            if (released.compareAndSet(false, true)) {
                synchronized (run.routing) {
                    run.inFlight.merge(cluster, -1L, Long::sum);
                }
            }
        }
    }

    @Inject
    StateStore modes;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    SwitchyardConfig config;

    @Inject
    Clock clock;

    /** Serializes the changes of state, so a disk write never blocks the event loop and two changes never interleave. */
    private final Object stateChange = new Object();
    private final Object routing = new Object();
    private final Map<ClusterName, Long> inFlight = new EnumMap<>(ClusterName.class);
    private final RateLimitedLog failures = new RateLimitedLog(LOG);
    private volatile ForcedCutover forcedCutover;
    private volatile ClusterName entering;
    private volatile Duration entryLimit = ENTRY_LIMIT;
    private volatile Function<ClusterName, ObservedCapture> captures = c -> null;
    private volatile Runnable refreshCaptures = () -> {
    };
    private boolean captureRefreshDone;
    private long lastCaptureRefreshNanos;
    private ScheduledExecutorService ticker;

    void start(@Observes StartupEvent event) {
        synchronized (stateChange) {
            resume();
        }
        ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "switchyard-cutover");
            thread.setDaemon(true);
            return thread;
        });
        ticker.scheduleWithFixedDelay(this::tick, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (ticker != null) {
            ticker.shutdownNow();
        }
    }

    /** The lock of every change of state: a cutover, a capture change and a clearing of the timeline. */
    public Object stateChange() {
        return stateChange;
    }

    private void resume() {
        StateStore.State state = modes.current();
        if (!state.mode().draining()) {
            return;
        }
        Instant now = clock.instant();
        try {
            if (state.drainDeadline() == null) {
                modes.moveDrainDeadline(state.mode(), now.plus(config.drain().time()), "restart", "restart");
                LOG.infof("Resuming the drain %s from the state file, which has no deadline: it ends in %s", state.mode(), config.drain().time());
            } else if (state.closing(now)) {
                LOG.infof("Resuming %s in the closing step: the drain's deadline %s passed", state.mode(), state.drainDeadline());
            } else {
                LOG.infof("Resuming the drain %s until %s", state.mode(), state.drainDeadline());
            }
        } catch (StateStore.StateWriteException e) {
            LOG.warnf("Cannot give the drain %s a deadline: %s; it stays without one until a request names it", state.mode(), e.getMessage());
        }
    }

    /**
     * Routes a public request and counts it as in flight to the chosen cluster in one step, so the closing step never switches
     * while a request that it did not count is on its way to the drained-from cluster.
     */
    Admission admit(Router router) {
        synchronized (routing) {
            StateStore.State state = modes.current();
            ClusterName cluster = router.route(state, state.closing(clock.instant()));
            inFlight.merge(cluster, 1L, Long::sum);
            return new Admission(this, cluster, state);
        }
    }

    public long inFlight(ClusterName cluster) {
        synchronized (routing) {
            return inFlight.getOrDefault(cluster, 0L);
        }
    }

    /** The deadline of a drain that begins or is moved now. */
    public Instant deadlineIn(Duration drain) {
        return clock.instant().plus(drain);
    }

    /** The batches queued toward the target now, which a forced request skips the wait for (R-PRX-46). */
    public List<QueuedBatch> pendingBatches(ClusterName target) {
        return store.open(target);
    }

    /** Keeps the forced cutover for the status and logs the resync body of its pending batches; call it under {@link #stateChange()} once the request succeeded. */
    public void recordForced(String by, ClusterName target, List<QueuedBatch> pending) {
        var items = pending.stream().flatMap(queued -> queued.batch().items().stream()).toList();
        ResyncRequest resync = BatchSummary.of(null, null, items).resync();
        forcedCutover = new ForcedCutover(clock.instant(), by, target, pending.size(), resync);
        String body;
        try {
            body = MAPPER.writeValueAsString(resync);
        } catch (JsonProcessingException e) {
            body = "{}";
        }
        LOG.warnf("Forced cutover by %s to %s with %d pending batches; their changes can overwrite later ones of the same users, so to resync, send %s",
                by, target, pending.size(), body);
    }

    /** Changes the limit of the entry step, for tests that cannot wait 10 seconds. */
    void entryLimit(Duration limit) {
        entryLimit = limit;
    }

    public Duration entryLimit() {
        return entryLimit;
    }

    /**
     * The cluster that an entry step is delivering toward, or {@code null} while none runs (R-DLV-12).
     * While it is set, the ingestion of a batch for that cluster is to deliver it before it answers; it is memory only, as no mode keeps the entry step (D-173).
     */
    public ClusterName entering() {
        return entering;
    }

    /**
     * The route the nodes use now: the one the operator chose, except that the entry step and the drain, the closing step included, use {@code proxy},
     * so the chosen route returns when the mode becomes stable again (R-PRX-111, R-PRX-112).
     */
    public CaptureRoute routeInUse(StateStore.State state) {
        return entering != null || state.mode().draining() ? CaptureRoute.PROXY : state.route();
    }

    /** Starts the entry step toward {@code target}; call it under {@link #stateChange()}. Returns false when another one runs. */
    public boolean beginEntry(ClusterName target) {
        if (entering != null) {
            return false;
        }
        entering = target;
        return true;
    }

    /** Ends the entry step, whatever its result; call it under {@link #stateChange()}. */
    public void endEntry() {
        entering = null;
    }

    /** How many of the batches in {@code seqIds} are still pending or in flight toward {@code target}. */
    public long stillOpen(ClusterName target, Set<Long> seqIds) {
        return store.open(target).stream().filter(queued -> seqIds.contains(queued.seqId())).count();
    }

    /** Whether a batch queued toward {@code target} was accepted more than the entry step's age limit before {@code requestedAt}. */
    public boolean hasTooOldBatch(ClusterName target, Instant requestedAt) {
        return store.stats(target).oldestPendingAcceptedAt().filter(at -> at.plus(entryLimit).isBefore(requestedAt)).isPresent();
    }

    public Instant now() {
        return clock.instant();
    }

    /** A cutover that is not forced drops what the previous forced one kept. */
    public void clearForced() {
        forcedCutover = null;
    }

    public ForcedCutover forcedCutover() {
        return forcedCutover;
    }

    public Map<ClusterName, Timeline.Counters> counters() {
        var counters = new EnumMap<ClusterName, Timeline.Counters>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            TargetStats stats = store.stats(cluster);
            counters.put(cluster, new Timeline.Counters(stats.pending(), stats.delivered(), stats.failed(), stats.rejected()));
        }
        return counters;
    }

    /** Tells the closing step where to read the clusters' capture reports, which the capture monitor above this layer provides (R-PRX-112). */
    public void observeCaptures(Function<ClusterName, ObservedCapture> source) {
        captures = source;
    }

    /** Tells the closing step how to refresh the capture reports, without depending on the ingestion layer (R-PRX-113). */
    public void observeCaptureRefresh(Runnable refresh) {
        refreshCaptures = refresh;
    }

    /** Refreshes capture reports before the entry-time checks. */
    public void refreshCaptureReports() {
        refreshCaptures.run();
    }

    private boolean outboxNotEmpty() {
        return Arrays.stream(ClusterName.values()).map(captures).anyMatch(o -> o != null && o.outboxNotEmpty());
    }

    /** What the closing step waits for now, empty when it can switch (R-PRX-45). */
    List<StatusCode> waitingFor(StateStore.State state) {
        var waiting = new ArrayList<StatusCode>();
        ClusterName target = Routing.defaultCluster(state.mode());
        ClusterName origin = target.peer();
        if (inFlight(origin) > 0) {
            waiting.add(StatusCode.REQUESTS_IN_FLIGHT);
        }
        TargetStats stats = store.stats(target);
        if (!state.forced() && stats.pending() + stats.inFlight() > 0) {
            waiting.add(StatusCode.PENDING_BATCHES);
        }
        if (outboxNotEmpty()) {
            waiting.add(StatusCode.OUTBOX_NOT_EMPTY);
        }
        if (!readiness.isReady(target)) {
            waiting.add(StatusCode.NOT_READY);
        }
        return waiting;
    }

    /** The cutover in progress for the status, or {@code null} while the mode is {@code BLUE} or {@code GREEN}. */
    public Cutover view(StateStore.State state, Instant now) {
        if (!state.mode().draining()) {
            return null;
        }
        ClusterName target = Routing.defaultCluster(state.mode());
        Instant deadline = state.drainDeadline();
        boolean closing = state.closing(now);
        var codes = new ArrayList<StatusCode>();
        long requests = inFlight(target.peer());
        TargetStats stats = store.stats(target);
        if (closing) {
            codes.add(StatusCode.CLOSING);
            codes.addAll(waitingFor(state));
        } else {
            codes.add(StatusCode.DRAINING);
        }
        return new Cutover(target.peer(), target, closing ? "CLOSING" : "DRAIN", deadline,
                deadline == null || closing ? null : Duration.between(now, deadline).toMillis(), requests, stats.pending() + stats.inFlight(), codes);
    }

    private void tick() {
        try {
            if (!modes.current().closing(clock.instant())) {
                captureRefreshDone = false;
                return;
            }
            long now = System.nanoTime();
            if (!captureRefreshDone || now - lastCaptureRefreshNanos >= config.readiness().interval().toNanos()) {
                captureRefreshDone = true;
                lastCaptureRefreshNanos = now;
                refreshCaptures.run();
            }
            synchronized (stateChange) {
                StateStore.State state = modes.current();
                if (!state.closing(clock.instant())) {
                    return;
                }
                Mode drain = state.mode();
                ClusterName target = Routing.defaultCluster(drain);
                if (modes.recordClosing(drain, "drain")) {
                    LOG.infof("The drain %s ended: the closing step sends nothing to %s and waits for its requests in flight and the queue of %s",
                            drain, target.peer(), target);
                }
                if (waitingFor(modes.current()).isEmpty()
                        && modes.compareAndSet(drain, Mode.valueOf(target.name()), "cutover", "drain", counters())) {
                    LOG.infof("Cutover finished: %s -> %s", drain, target);
                }
            }
        } catch (StateStore.StateWriteException e) {
            failures.warn("state", "The closing step cannot write the state file: %s; it tries again", e.getMessage());
        } catch (RuntimeException e) {
            failures.warn("tick", "The closing step failed: %s; it tries again", e.toString());
        }
    }
}
