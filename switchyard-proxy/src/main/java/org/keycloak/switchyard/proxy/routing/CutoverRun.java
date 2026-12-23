// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.QueuedBatch;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * The state machine of a cutover (D-173, R-PRX-42 … R-PRX-45).
 * Only the drain is a mode that the state file keeps, with its deadline; the closing step follows from the deadline, so a restarted proxy resumes
 * the drain, or the closing step if the deadline passed.
 * The closing step completes only once the check of the drained-from cluster is clear (R-PRX-159); a return or a moved deadline invalidates its cut.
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
    /**
     * Where the switch between the proxy and the direct route stands, kept in memory (R-PRX-114).
     * {@code EMPTYING} keeps the nodes on {@code proxy} until both queues are empty, {@code CONFIRMING} has told them {@code direct} and waits for their reports,
     * {@code DIRECT} is confirmed, and {@code LEAVING} has told them {@code proxy} and waits for their reports; {@code OFF} is any other time.
     */
    public enum RouteSwitch {
        OFF, EMPTYING, CONFIRMING, DIRECT, LEAVING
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
    ProxyMembership membership;

    @Inject
    ControllerHold controllerHold;

    @Inject
    DesiredStates desiredStates;

    @Inject
    Clock clock;

    @Inject
    Vertx vertx;

    @Inject
    ObjectMapper mapper;

    @Inject
    OutcomeLedger ledger;

    /** The pause before an entry or closing cut that a blocker holds is walked again. */
    static final Duration CUT_RETRY = Duration.ofMillis(200);

    /** Serializes the changes of state, so a disk write never blocks the event loop and two changes never interleave. */
    private final Object stateChange = new Object();
    private final RateLimitedLog failures = new RateLimitedLog(LOG);
    private volatile ForcedCutover forcedCutover;
    private volatile ClusterName entering;
    private volatile Duration entryLimit = ENTRY_LIMIT;
    private volatile Runnable refreshCaptures = () -> {
    };
    private volatile Runnable pushCaptures = () -> {
    };
    private volatile Function<CaptureRoute, List<String>> routeReports = route -> List.of();
    private volatile DecisionCommit decisionCommit = (mode, deadline, closing) -> Optional.of("the controller has not started its routing decisions");
    private final Object switching = new Object();
    private volatile RouteSwitch routeSwitch = RouteSwitch.OFF;
    private volatile Supplier<String> epoch = () -> null;
    private SwitchEntry.Sources cutSources;
    private CutClient cutClient;
    private SwitchEntry switchEntry;
    private ClosingCheck closingCheck;
    private volatile ClosingCheck.Verdict closingVerdict;
    private volatile boolean routeChangeWaiting;
    private ScheduledExecutorService ticker;

    /** Starts the controller's ticker; {@link RoleStartup} calls it in the controller role only. */
    public void start() {
        synchronized (stateChange) {
            resume();
        }
        synchronized (switching) {
            // a restarted proxy has no batch in flight toward the nodes' route, so one that chose direct need not tell them proxy first
            if (routeSwitchWanted(modes.current()) && queuesEmpty()) {
                routeSwitch = RouteSwitch.CONFIRMING;
            }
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
        synchronized (this) {
            if (cutClient != null) {
                cutClient.close();
            }
        }
    }

    /** Tells the switch the established recording epoch, without depending on the routing decisions; null while none is established. */
    public void observeEpoch(Supplier<String> established) {
        epoch = established;
    }

    /** The established recording epoch, whose obligations the entry and closing cuts hold, or null. */
    public String epoch() {
        return epoch.get();
    }

    /** Replaces the cut routes of the sources, for tests without clusters. */
    synchronized void useCutSources(SwitchEntry.Sources sources) {
        cutSources = sources;
        switchEntry = null;
        closingCheck = null;
    }

    private synchronized SwitchEntry.Sources cutSources() {
        if (cutSources == null) {
            cutClient = new CutClient(vertx, config, mapper, ENTRY_LIMIT);
            cutSources = cutClient;
        }
        return cutSources;
    }

    private SwitchEntry.Queues cutQueues() {
        return SwitchEntry.queues(store::queueId, ledger);
    }

    /** The entry of a cutover or rollback, which checks the backlog of both sources against the controller's queues (R-PRX-156, R-PRX-162). */
    public synchronized SwitchEntry switchEntry() {
        if (switchEntry == null) {
            switchEntry = new SwitchEntry(cutSources(), cutQueues(),
                    delay -> CompletableFuture.runAsync(() -> {
                    }, CompletableFuture.delayedExecutor(Math.max(1, delay.toNanos()), TimeUnit.NANOSECONDS)),
                    System::nanoTime, config.drain().maxBacklog(), entryLimit, CUT_RETRY);
        }
        return switchEntry;
    }

    private synchronized ClosingCheck closingCheck() {
        if (closingCheck == null) {
            closingCheck = new ClosingCheck(cutSources(), cutQueues(), System::nanoTime, CUT_RETRY, ENTRY_LIMIT);
        }
        return closingCheck;
    }

    private synchronized void cancelClosingCheck() {
        if (closingCheck != null && closingVerdict != null) {
            closingCheck.cancel();
        }
        closingVerdict = null;
    }

    /** Whether the check of the drained-from cluster holds the closing step of {@code state} now, beyond the requests in flight (R-PRX-159). */
    public boolean closingUnsettled(StateStore.State state, Instant now) {
        ClosingCheck.Verdict verdict = closingVerdict;
        return state.closing(now) && unsettled(verdict);
    }

    private static boolean unsettled(ClosingCheck.Verdict verdict) {
        return verdict != null && !verdict.clear() && verdict.waiting() != ClosingCheck.Waiting.REQUESTS;
    }

    private CutoverCoordination coordination;

    /** The controller's side of the cutover, which every known proxy takes part in through the shared membership. */
    public synchronized CutoverCoordination coordination() {
        if (coordination == null) {
            coordination = new CutoverCoordination(modes, membership, cluster -> store.stats(cluster), cluster -> readiness.isReady(cluster), controllerHold::releaseAll,
                    clock, config.hold().timeout());
        }
        return coordination;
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

    /** The requests in flight toward the cluster that the known proxies report in their latest samples, which the status shows. */
    public long inFlight(ClusterName cluster) {
        return coordination().reportedInFlight(cluster);
    }

    /** The deadline of a drain that begins or is moved now. */
    public Instant deadlineIn(Duration drain) {
        return clock.instant().plus(drain);
    }

    /** The batches queued toward the target now, which a forced request skips the wait for (R-PRX-46). */
    public List<QueuedBatch> pendingBatches(ClusterName target) {
        return store.open(target);
    }

    /**
     * Keeps the forced cutover for the status and logs the source outbox entries of its pending batches, with their users and sessions, by source, realm and epoch
     * (R-PRX-46, R-LOG-14); call it under {@link #stateChange()} once the request succeeded.
     */
    public void recordForced(String by, ClusterName target, List<QueuedBatch> pending, Map<ClusterName, SwitchEntry.Forced> outbox) {
        Map<List<Object>, Changes> groups = new LinkedHashMap<>();
        long omitted = 0;
        int listed = 0;
        for (QueuedBatch queued : pending) {
            SwitchyardBatch batch = queued.batch();
            BatchSummary summary = BatchSummary.of(batch.batchId(), batch.realm(), batch.items());
            int room = SwitchEntry.MAX_FORCED - listed;
            if (room <= 0) {
                omitted += summary.entries().size();
                continue;
            }
            Changes changes = groups.computeIfAbsent(Arrays.asList(batch.sourceCluster(), batch.realm(), batch.recordingEpoch()),
                    key -> new Changes(batch.sourceCluster(), batch.realm(), batch.recordingEpoch()));
            changes.users.addAll(summary.users());
            changes.sessions.addAll(summary.sessions());
            List<String> entries = summary.entries();
            changes.entries.addAll(entries.subList(0, Math.min(room, entries.size())));
            listed += Math.min(room, entries.size());
            omitted += Math.max(0, entries.size() - room);
        }
        List<ForcedCutover.Pending> changes = groups.values().stream().map(Changes::pending).toList();
        forcedCutover = new ForcedCutover(clock.instant(), by, target, pending.size(), changes, omitted, outbox);
        if (pending.isEmpty()) {
            LOG.infof("Forced cutover by %s to %s with no pending batches", by, target);
            return;
        }
        LOG.errorf("Forced cutover by %s to %s with %d pending batches; their changes can overwrite later ones of the same users and sessions on %s, "
                + "so check those it lists next on %s once delivered and correct them there", by, target, pending.size(), target, target);
        for (ForcedCutover.Pending change : changes) {
            LOG.errorf("Forced cutover by %s to %s did not wait for changes of cluster %s, realm %s, epoch %s: %s", by, target, change.source(),
                    LogValues.quote(change.realm(), 64), LogValues.quote(change.epoch(), 64), affected(change.users(), change.sessions(), change.entries()));
        }
        if (omitted > 0) {
            LOG.errorf("Forced cutover by %s to %s did not wait for %d more outbox entries, which it does not list", by, target, omitted);
        }
    }

    /** The changes of pending batches from one source, realm and epoch, while a forced cutover collects them. */
    private record Changes(ClusterName source, String realm, String epoch, Set<String> users, Set<String> sessions, List<String> entries) {

        Changes(ClusterName source, String realm, String epoch) {
            this(source, realm, epoch, new LinkedHashSet<>(), new LinkedHashSet<>(), new ArrayList<>());
        }

        ForcedCutover.Pending pending() {
            return new ForcedCutover.Pending(source, realm, epoch, List.copyOf(users), List.copyOf(sessions), entries);
        }
    }

    /** Users, sessions and outbox entries by ID, for a log line without payloads (R-LOG-14). */
    private static String affected(Collection<String> users, Collection<String> sessions, Collection<String> entries) {
        return "users " + quoted(users) + ", sessions " + quoted(sessions) + ", outbox entries " + quoted(entries);
    }

    private static String quoted(Collection<String> values) {
        return values.stream().map(value -> LogValues.quote(value, 64)).collect(Collectors.joining(", ", "[", "]"));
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
        if (entering != null || state.mode().draining()) {
            return CaptureRoute.PROXY;
        }
        RouteSwitch phase = routeSwitch;
        return state.route() == CaptureRoute.DIRECT && (phase == RouteSwitch.CONFIRMING || phase == RouteSwitch.DIRECT) ? CaptureRoute.DIRECT : CaptureRoute.PROXY;
    }

    public RouteSwitch routeSwitch() {
        return routeSwitch;
    }

    /** Whether the ingestion delivers each batch before it answers, toward either cluster, because the nodes switch between the routes (R-PRX-114). */
    public boolean switchingRoutes() {
        RouteSwitch phase = routeSwitch;
        return phase != RouteSwitch.OFF && phase != RouteSwitch.DIRECT;
    }

    /**
     * As {@link #switchingRoutes()} for the {@code state} the caller read: a stable mode whose chosen route is {@code direct} counts as switching while the switch has not begun,
     * so the batches accepted right after the closing step ends are still delivered before they are answered, without a gap (D-320).
     * An entry step that starts in that window does not end it: the nodes still use the proxy, so the batches toward either cluster stay synchronous until the switch begins or the route changes.
     * Read the state first and the phase once, as the phase only leaves {@code OFF} after the mode changed, so a caller never sees the new mode with a phase older than it.
     */
    public boolean switchingRoutes(StateStore.State state) {
        RouteSwitch phase = routeSwitch;
        return phase == RouteSwitch.OFF ? directChosen(state) : phase != RouteSwitch.DIRECT;
    }

    private static boolean directChosen(StateStore.State state) {
        return state.route() == CaptureRoute.DIRECT && !state.mode().draining();
    }

    private boolean routeSwitchWanted(StateStore.State state) {
        return entering == null && directChosen(state);
    }

    private boolean queuesEmpty() {
        return Arrays.stream(ClusterName.values()).map(store::stats).allMatch(stats -> stats.pending() + stats.inFlight() == 0);
    }

    /** The queued batches of each cluster that are pending or in flight, for the refusal of a switch that did not finish (R-PRX-114). */
    public Map<ClusterName, TargetStats> queues() {
        var queues = new EnumMap<ClusterName, TargetStats>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            queues.put(cluster, store.stats(cluster));
        }
        return queues;
    }

    /** What keeps the nodes from reporting {@code route} now, empty when every capture record and live node does (R-PRX-114). */
    public List<String> routeReportsUnmet(CaptureRoute route) {
        return routeReports.apply(route);
    }

    /**
     * Moves the switch on as far as the queues and the reports allow (R-PRX-114); the ticker and the route endpoint call it.
     * The nodes stay on {@code proxy} until neither queue has a batch, then learn {@code direct}, and are confirmed once every live node reports it;
     * a node that leaves {@code direct} is waited for the same way, as the proxy delivers before it answers until all use the route it names.
     */
    public void advanceRouteSwitch() {
        synchronized (switching) {
            RouteSwitch phase = routeSwitch;
            if (!routeSwitchWanted(modes.current())) {
                if (phase == RouteSwitch.CONFIRMING || phase == RouteSwitch.DIRECT) {
                    routeSwitch = phase = RouteSwitch.LEAVING;
                    LOG.info("The nodes switch to the proxy route: the proxy delivers each batch before it answers until every live node reports it");
                    pushCaptures.run();
                } else if (phase == RouteSwitch.EMPTYING) {
                    routeSwitch = phase = RouteSwitch.OFF;
                }
                if (phase == RouteSwitch.LEAVING && routeReports.apply(CaptureRoute.PROXY).isEmpty()) {
                    routeSwitch = RouteSwitch.OFF;
                    LOG.info("The nodes send through the proxy");
                }
                return;
            }
            if (phase == RouteSwitch.OFF || phase == RouteSwitch.LEAVING) {
                routeSwitch = phase = RouteSwitch.EMPTYING;
                LOG.info("The nodes switch to the direct route: the proxy delivers each batch before it answers and keeps the nodes on the proxy route until both queues are empty");
            }
            if (phase == RouteSwitch.EMPTYING && queuesEmpty()) {
                routeSwitch = phase = RouteSwitch.CONFIRMING;
                pushCaptures.run();
            }
            if (phase == RouteSwitch.CONFIRMING && routeReports.apply(CaptureRoute.DIRECT).isEmpty()) {
                routeSwitch = RouteSwitch.DIRECT;
                LOG.info("The nodes send directly");
            }
        }
    }

    /** Whether a choice of the route {@code direct} waits for the queues and the nodes; read it under {@link #stateChange()}. */
    public boolean routeChangeWaiting() {
        return routeChangeWaiting;
    }

    /** Marks that a choice of {@code direct} waits; call it under {@link #stateChange()}. */
    public void beginRouteChange() {
        routeChangeWaiting = true;
    }

    public void endRouteChange() {
        routeChangeWaiting = false;
    }

    /**
     * Logs a batch that the proxy answers as queued while the nodes use or move to the direct route, so a newer direct send can arrive before it, with its
     * source, realm, epoch, users, sessions and outbox entries, and the trace of its ingest (R-PRX-114, R-LOG-14, L-50).
     * The line is an {@code ERROR}, as checking these users and sessions on the target is the operator's to do.
     */
    public void warnAnsweredQueued(long seqId, ClusterName target, SwitchyardBatch batch, Context traced) {
        if (routeSwitch != RouteSwitch.CONFIRMING && routeSwitch != RouteSwitch.LEAVING) {
            return;
        }
        SpanContext span = traced == null ? SpanContext.getInvalid() : Span.fromContext(traced).getSpanContext();
        BatchSummary summary = BatchSummary.of(batch.batchId(), batch.realm(), batch.items());
        LOG.errorf("Batch %d (batch %s) of cluster %s, realm %s, epoch %s for %s was answered before it was applied while the nodes switch between the routes, "
                + "so a newer direct send can arrive before it%s; check these on %s and correct them there: %s", seqId, batch.batchId(), batch.sourceCluster(),
                LogValues.quote(batch.realm(), 64), LogValues.quote(batch.recordingEpoch(), 64), target, span.isValid() ? ", trace " + span.getTraceId() : "",
                target, affected(summary.users(), summary.sessions(), summary.entries()));
    }

    /** Starts the entry step toward {@code target}; call it under {@link #stateChange()}. Returns false when another one runs. */
    public boolean beginEntry(ClusterName target) {
        if (entering != null) {
            return false;
        }
        entering = target;
        advanceRouteSwitch();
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

    /** Tells the entry checks how to refresh the capture reports, without depending on the ingestion layer (R-PRX-113). */
    public void observeCaptureRefresh(Runnable refresh) {
        refreshCaptures = refresh;
    }

    /** Tells the switch how to push the capture state to both clusters, without depending on the ingestion layer (R-PRX-114). */
    public void observeCapturePush(Runnable push) {
        pushCaptures = push;
    }

    /** Commits the routing of a state before the cutover writes it; empty when committed, otherwise why not (R-PRX-157). */
    @FunctionalInterface
    public interface DecisionCommit {
        Optional<String> commit(Mode mode, Instant drainDeadline, boolean closing);
    }

    /** Tells the closing step how to commit its routing decisions, without depending on them (R-PRX-157). */
    public void observeDecisionCommit(DecisionCommit commit) {
        decisionCommit = commit;
    }

    /** Tells the switch how to read what keeps the nodes from reporting a route, without depending on the ingestion layer (R-PRX-114). */
    public void observeRouteReports(Function<CaptureRoute, List<String>> unmet) {
        routeReports = unmet;
    }

    /** Refreshes capture reports before the entry-time checks. */
    public void refreshCaptureReports() {
        refreshCaptures.run();
    }

    /** What the closing step waits for now, empty when it can switch (R-PRX-45). */
    List<StatusCode> waitingFor(StateStore.State state) {
        return coordination().waitingFor(state, 0, true);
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
        ClosingCheck.Verdict verdict = closing ? closingVerdict : null;
        if (closing) {
            codes.add(StatusCode.CLOSING);
            codes.addAll(waitingFor(state));
            if (unsettled(verdict)) {
                codes.add(StatusCode.OUTBOX_UNSETTLED);
            }
        } else {
            codes.add(StatusCode.DRAINING);
        }
        return new Cutover(target.peer(), target, closing ? "CLOSING" : "DRAIN", deadline,
                deadline == null || closing ? null : Duration.between(now, deadline).toMillis(), requests, stats.pending() + stats.inFlight(), codes,
                verdict == null ? null : Cutover.ClosingStatus.of(verdict, target.peer()));
    }

    /** Commits the completion on the drain's target, then writes it; under the state-change boundary and the membership (R-PRX-157). */
    private boolean completion(Mode drain, ClusterName target) {
        Mode steady = Mode.valueOf(target.name());
        Optional<String> uncommitted = decisionCommit.commit(steady, null, false);
        if (uncommitted.isPresent()) {
            failures.warn("completion", "The switch to %s waits: %s; it tries again", steady, uncommitted.get());
            return false;
        }
        return modes.compareAndSet(drain, steady, "cutover", "drain", counters());
    }

    private void tick() {
        try {
            advanceRouteSwitch();
            // a change of the mode, the capture state or the drain deadline reaches the proxies as a new version
            desiredStates.publishChange();
            synchronized (stateChange) {
                coordination().settleReturn();
            }
            if (!modes.current().closing(clock.instant())) {
                cancelClosingCheck();
                return;
            }
            synchronized (stateChange) {
                StateStore.State state = modes.current();
                if (!state.closing(clock.instant())) {
                    cancelClosingCheck();
                    return;
                }
                Mode drain = state.mode();
                ClusterName target = Routing.defaultCluster(drain);
                Optional<String> uncommitted = decisionCommit.commit(drain, state.drainDeadline(), true);
                if (uncommitted.isPresent()) {
                    failures.warn("closing", "The closing step of %s waits: %s; it tries again", drain, uncommitted.get());
                    return;
                }
                if (modes.recordClosing(drain, "drain")) {
                    LOG.infof("The drain %s ended: the closing step sends nothing to %s and waits for its requests in flight and the queue of %s",
                            drain, target.peer(), target);
                }
                CutoverCoordination coordination = coordination();
                StateStore.State closing = modes.current();
                coordination.beginClosing(closing, clock.instant());
                String recording = epoch.get();
                ClosingCheck.Verdict verdict = recording == null ? ClosingCheck.Verdict.of(ClosingCheck.Waiting.EPOCH, target.peer())
                        : closingCheck().poll(target.peer(), recording, coordination.waitingFor(closing, 0, true));
                closingVerdict = verdict;
                if (verdict.clear() && coordination.finishIfReady(closing, 0, true,
                        () -> completion(drain, target))) {
                    closingCheck().complete();
                    closingVerdict = null;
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
