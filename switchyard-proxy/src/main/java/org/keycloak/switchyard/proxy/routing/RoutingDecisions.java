// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DecisionAnswer;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.RateLimitedLog;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.freeze.OperatorRules;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.DecisionRecord;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The controller's routing decisions on the clusters (R-PRX-157, R-PRX-158, R-PRX-161, R-CAP-25, R-CAP-32).
 * It projects the state that the controller publishes onto the decision that the serving cluster stores, and commits that decision there before the
 * state reaches the proxies: a transition calls {@link #commit} under {@link CutoverRun#stateChange()} before it writes the state.
 * A regular pass resolves an uncertain proposal, commits a change of the route in use, which no state write carries, sends the conditional sleeps of
 * ended cycles, and reads both clusters for the capture barrier's confirmation of a sleep.
 * At the start of the controller it recovers the route from the state file and fresh reads of both clusters before anything is decided (R-PRX-100).
 */
@ApplicationScoped
public class RoutingDecisions {

    private static final Logger LOG = Logger.getLogger(RoutingDecisions.class);
    static final String DRAIN = "DRAIN";
    static final String CLOSING = "CLOSING";

    /** The wake's freeze is the capture barrier's, which every known proxy has acknowledged before the barrier asks for the commit (R-CAP-23). */
    private static final DecisionWriter.Freeze ACKNOWLEDGED = new DecisionWriter.Freeze() {
        @Override
        public CompletionStage<Void> stage() {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void restore() {
            // the capture barrier restores the freeze policy when it cancels the start
        }
    };

    /** The routing that a state publishes, without the generation and the epoch, which the decision adds. */
    record Target(ClusterName destination, CaptureState capture, CaptureRoute route, String drainPhase, ClusterName drainFrom, Long drainDeadline) {

        boolean matches(RoutingDecision d) {
            return d.destination() == destination && d.captureState() == capture && d.route() == route && Objects.equals(d.drainPhase(), drainPhase)
                    && d.drainFrom() == drainFrom && Objects.equals(d.drainDeadline(), drainDeadline);
        }

        RoutingDecision decision(long generation, RoutingDecision committed) {
            boolean recording = capture == CaptureState.RECORDING;
            String epoch = recording ? committed.recordingEpoch() : null;
            String ended = !recording && committed.captureState() == CaptureState.RECORDING ? committed.recordingEpoch() : null;
            return new RoutingDecision(generation, destination, capture, route, epoch, drainPhase, drainFrom, drainDeadline, ended);
        }
    }

    @Inject
    Vertx vertx;

    @Inject
    SwitchyardConfig config;

    @Inject
    StateStore states;

    @Inject
    ObjectMapper mapper;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    OperatorRules operatorRules;

    @Inject
    Clock clock;

    @Inject
    SwitchyardEventStore store;

    private final RateLimitedLog failures = new RateLimitedLog(LOG);
    private volatile DecisionWriter.Committer committer;
    private volatile DecisionWriter writer;
    private volatile boolean established;
    private volatile boolean fileAtStart;
    private ExecutorService executor;
    private CompletableFuture<Map<ClusterName, Optional<CaptureRecord>>> tail = CompletableFuture.completedFuture(Map.of());
    private volatile boolean closed;
    private volatile ReadsObserver readsObserver = (reads, regular) -> {
    };
    private volatile String epochAtStart;
    /** Whether the store follows an established epoch yet, and which one, guarded by {@code epochFollowing} (R-DLV-33). */
    private final Object epochFollowing = new Object();
    private boolean epochFollowed;
    private String followedEpoch;

    /** Starts the recovery and the regular pass; the controller role calls it once. */
    public synchronized void start() {
        if (writer != null) {
            return;
        }
        start(new HttpCommitter(vertx, config, mapper));
    }

    /** As {@link #start()} with another committer, for tests. */
    synchronized void start(DecisionWriter.Committer with) {
        committer = with;
        writer = new DecisionWriter(states, committer, (kind, decision) -> {
            LOG.infof("Routing generation %d committed on %s: %s %s%s, route %s%s", decision.generation(), decision.destination(), kind, decision.captureState(),
                    decision.recordingEpoch() == null ? "" : " in epoch " + decision.recordingEpoch(), decision.route().wireValue(),
                    decision.drainPhase() == null ? "" : ", " + decision.drainPhase() + " from " + decision.drainFrom());
            followEpoch();
        });
        StateStore.State state = states.current();
        epochAtStart = states.decisions().committed() == null ? null : states.decisions().committed().recordingEpoch();
        fileAtStart = state.capture() != null || state.mode().draining() || !states.decisions().equals(DecisionRecord.EMPTY);
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "switchyard-decisions");
            thread.setDaemon(true);
            return thread;
        });
        cutoverRun.observeCapturePush(this::pass);
        cutoverRun.observeDecisionCommit((mode, deadline, closing) -> commit(mode, CaptureState.RECORDING, deadline, closing));
        cutoverRun.observeEpoch(this::establishedEpoch);
        pass();
        vertx.setPeriodic(Math.max(1, config.readiness().interval().toMillis()), id -> {
            if (closed) {
                vertx.cancelTimer(id);
            } else {
                pass();
            }
        });
    }

    @PreDestroy
    synchronized void close() {
        closed = true;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** Whether the route stands: recovered, or committed for the first time (R-PRX-100). */
    public boolean established() {
        return established;
    }

    /** The decision the clusters committed last, or {@code null} while none is known. */
    public RoutingDecision committed() {
        return states.decisions().committed();
    }

    /**
     * Receives the fresh reads of each pass, after the pass released the state lock (R-ING-6, R-CAP-26).
     * {@code regular} is true for the periodic pass, which may wait; a pass that a change runs inline must not.
     */
    @FunctionalInterface
    public interface ReadsObserver {
        void reads(Map<ClusterName, Optional<CaptureRecord>> reads, boolean regular);
    }

    /** Sets the one observer of the passes' reads; the controller role sets it before {@link #start()}. */
    public void observeReads(ReadsObserver observer) {
        readsObserver = Objects.requireNonNull(observer);
    }

    /** The recording epoch of the decision that the state file held when this controller started, or {@code null}. */
    public String epochAtStart() {
        return epochAtStart;
    }

    /** The controller's established recording epoch, or {@code null} while it has none (R-ING-6). */
    public String establishedEpoch() {
        RoutingDecision committed = established ? committed() : null;
        return committed == null || committed.captureState() != CaptureState.RECORDING ? null : committed.recordingEpoch();
    }

    /**
     * Starts a regular pass after the passes before it, and completes with the fresh read of each cluster that answered; it never fails.
     * The capture barrier counts a cluster as stopped only by such a read (R-CAP-10).
     * A caller that holds {@link CutoverRun#stateChange()} gets the pass run in its own thread, as a queued pass would wait for that very lock.
     */
    public CompletionStage<Map<ClusterName, CaptureState>> pass() {
        if (Thread.holdsLock(cutoverRun.stateChange())) {
            return CompletableFuture.completedFuture(passNow());
        }
        return passQueued();
    }

    /**
     * As {@link #pass()}, but always queued behind the earlier passes, also when the caller holds {@link CutoverRun#stateChange()}:
     * for a caller that holds another lock, such as the capture barrier under the membership, which the status must not wait for while a cluster does not answer.
     * The caller must not wait for the result while it holds {@link CutoverRun#stateChange()}.
     */
    public CompletionStage<Map<ClusterName, CaptureState>> passQueued() {
        CompletableFuture<Map<ClusterName, Optional<CaptureRecord>>> next;
        synchronized (this) {
            if (executor == null || closed) {
                return CompletableFuture.completedFuture(Map.of());
            }
            next = tail.handle((previous, failure) -> null).thenApplyAsync(ignored -> passOnce(), executor);
            tail = next;
        }
        return next.handle((reads, failure) -> {
            Map<ClusterName, CaptureState> answered = new EnumMap<>(ClusterName.class);
            if (reads != null) {
                reads.forEach((cluster, read) -> answered.put(cluster, read.map(CaptureRecord::state).orElse(CaptureState.SLEEPING)));
            }
            return answered;
        });
    }

    /**
     * Commits the routing of the state that the caller is about to write, on the cluster it serves, before the caller publishes it (R-PRX-157);
     * empty when it is committed, otherwise why not. Call it under {@link CutoverRun#stateChange()}; it waits for the commit, so not on the event loop.
     *
     * @param closing whether the drain is in its closing step
     */
    public Optional<String> commit(Mode mode, CaptureState capture, Instant drainDeadline, boolean closing) {
        if (!established) {
            return Optional.of("the controller has not established the route yet (" + Objects.requireNonNullElse(unreadyReason, "recovering") + ")");
        }
        if (mode.draining() && drainDeadline == null) {
            return Optional.of("the drain has no deadline");
        }
        Target target = target(mode, capture, cutoverRun.routeInUse(states.current()), drainDeadline, closing);
        DecisionWriter.Result result = await(startTransition(target));
        if (result == null) {
            return Optional.of("the commit on " + target.destination() + " did not answer within " + waitLimit().toSeconds() + " seconds");
        }
        return switch (result.status()) {
            case COMMITTED, UNCHANGED -> Optional.empty();
            case REFUSED -> Optional.of(target.destination() + " refused routing generation " + result.decision().generation() + ", as it holds generation "
                    + (result.held() == null ? null : result.held().generation()));
            case UNCERTAIN -> Optional.of("the outcome of the commit on " + target.destination() + " is unknown; the controller resolves it by reading it again");
            case BLOCKED -> Optional.of("an earlier commit with an unknown outcome waits to be resolved");
            default -> Optional.of("the commit on " + target.destination() + " ended as " + result.status());
        };
    }

    /** As {@link #commit(Mode, CaptureState, Instant, boolean)} for a change of the capture state in the current mode, which the capture barrier asks for. */
    public boolean commitCapture(CaptureState capture) {
        StateStore.State state = states.current();
        Optional<String> refused = commit(state.mode(), capture, state.drainDeadline(), state.closing(clock.instant()));
        refused.ifPresent(reason -> failures.warn("capture " + capture, "Cannot commit the capture state %s yet: %s; the controller tries again", capture, reason));
        return refused.isEmpty();
    }

    static Target target(Mode mode, CaptureState capture, CaptureRoute route, Instant drainDeadline, boolean closing) {
        ClusterName serving = Routing.defaultCluster(mode);
        if (mode.draining()) {
            return new Target(serving, CaptureState.RECORDING, CaptureRoute.PROXY, closing ? CLOSING : DRAIN, serving.peer(), drainDeadline.toEpochMilli());
        }
        return new Target(serving, capture, route, null, null, null);
    }

    private volatile String unreadyReason;

    /** As {@link #pass()}, but in the calling thread, which may hold {@link CutoverRun#stateChange()}; it waits for the commits and reads. */
    public Map<ClusterName, CaptureState> passNow() {
        if (writer == null) {
            return Map.of();
        }
        Map<ClusterName, CaptureState> answered = new EnumMap<>(ClusterName.class);
        Map<ClusterName, Optional<CaptureRecord>> reads;
        synchronized (cutoverRun.stateChange()) {
            reads = passLocked();
        }
        // the caller may hold the state lock, so the observer must not wait for the active source's database here; the regular pass does
        observe(reads, false);
        reads.forEach((cluster, read) -> answered.put(cluster, read.map(CaptureRecord::state).orElse(CaptureState.SLEEPING)));
        return answered;
    }

    /**
     * One pass that never interleaves with a transition that a request or the cutover commits: it commits under the state-change boundary, but reads the
     * clusters outside it, as a cluster that does not answer holds the read for the wait limit and requests take that lock too.
     * Reads during which a decision was committed or attempted are no evidence, so the pass then returns none.
     */
    private Map<ClusterName, Optional<CaptureRecord>> passOnce() {
        Map<ClusterName, Optional<CaptureRecord>> reads = null;
        DecisionRecord before = null;
        synchronized (cutoverRun.stateChange()) {
            if (!established) {
                reads = passLocked();
            } else {
                try {
                    settle();
                    before = states.decisions();
                } catch (RuntimeException e) {
                    failures.warn("pass", "The routing pass failed: %s; the controller tries again", e.toString());
                    return Map.of();
                }
            }
        }
        if (before != null) {
            reads = reads();
            synchronized (cutoverRun.stateChange()) {
                // every transition commits a decision first, so an unchanged decision record means none ran during the reads
                if (!before.equals(states.decisions())) {
                    return Map.of();
                }
                try {
                    reads = sendSleeps(reads);
                } catch (RuntimeException e) {
                    failures.warn("pass", "The routing pass failed: %s; the controller tries again", e.toString());
                    return Map.of();
                }
            }
        }
        observe(reads, true);
        return reads;
    }

    /**
     * Has the store discard what it holds for a recording epoch that is no longer the established one, once the route is established and whenever the
     * established epoch changes, and logs one line per cluster with what it discarded (R-DLV-33).
     */
    private void followEpoch() {
        if (!established) {
            return;
        }
        synchronized (epochFollowing) {
            String epoch = establishedEpoch();
            if (epochFollowed && Objects.equals(followedEpoch, epoch)) {
                return;
            }
            String ended = followedEpoch;
            epochFollowed = true;
            followedEpoch = epoch;
            store.followEpoch(epoch).forEach((cluster, discarded) -> LOG.infof(
                    "Discarded what cluster %s waited for of recording epoch %s, which ended: %d batches%s and %d failed batches; "
                            + "their sources cleared them when the epoch ended",
                    cluster, Objects.requireNonNullElse(ended, "unknown"), discarded.count(),
                    discarded.fromSeqId() == null ? "" : ", seqId " + discarded.fromSeqId() + " to " + discarded.toSeqId(),
                    discarded.failedBatches()));
        }
    }

    private void observe(Map<ClusterName, Optional<CaptureRecord>> reads, boolean regular) {
        followEpoch();
        try {
            readsObserver.reads(reads, regular);
        } catch (RuntimeException e) {
            failures.warn("reads", "Following the recording epoch failed: %s; the controller tries again", e.toString());
        }
    }

    private Map<ClusterName, Optional<CaptureRecord>> passLocked() {
        try {
            if (!established) {
                recover();
                return established ? reads() : Map.of();
            }
            settle();
            return sendSleeps(reads());
        } catch (RuntimeException e) {
            failures.warn("pass", "The routing pass failed: %s; the controller tries again", e.toString());
            return Map.of();
        }
    }

    /** Resolves an earlier commit whose outcome is unknown, otherwise commits a transition the state needs; call it under the state-change boundary. */
    private void settle() {
        if (states.decisions().proposal() != null) {
            await(writer.resolve());
        } else {
            transition();
        }
    }

    /** Commits the routing of the current state when it differs from the committed decision, such as a change of the route in use, which no state write carries. */
    private void transition() {
        StateStore.State state = states.current();
        if (state.capture() == null || state.mode().draining() && state.drainDeadline() == null) {
            return;
        }
        await(startTransition(target(state.mode(), state.capture(), cutoverRun.routeInUse(state), state.drainDeadline(), state.closing(clock.instant()))));
    }

    private CompletionStage<DecisionWriter.Result> startTransition(Target target) {
        if (states.decisions().proposal() != null) {
            // an earlier commit's outcome is unknown: a read resolves it first
            await(writer.resolve());
        }
        RoutingDecision committed = committed();
        if (committed == null) {
            return CompletableFuture.completedFuture(new DecisionWriter.Result(DecisionWriter.Status.BLOCKED, null, null));
        }
        if (target.matches(committed)) {
            return CompletableFuture.completedFuture(new DecisionWriter.Result(DecisionWriter.Status.UNCHANGED, committed, null));
        }
        if (target.capture() == CaptureState.RECORDING && committed.captureState() == CaptureState.SLEEPING) {
            return writer.wake(target.destination(), target.route(), ACKNOWLEDGED);
        }
        if (target.capture() == CaptureState.SLEEPING && committed.captureState() == CaptureState.RECORDING) {
            return writer.sleep(target.destination(), target.route(), committed.recordingEpoch());
        }
        if (committed.drainPhase() != null && target.drainPhase() == null && target.destination() == committed.drainFrom()) {
            return writer.cancel(target.destination(), generation -> target.decision(generation, committed));
        }
        if (committed.drainPhase() != null || target.drainPhase() != null) {
            return writer.drain(target.destination(), generation -> target.decision(generation, committed));
        }
        return writer.route(target.destination(), generation -> target.decision(generation, committed));
    }

    /** Runs the restart recovery once, and executes its verdict (R-PRX-28, R-PRX-29, R-PRX-158, R-PRX-160, R-CAP-32). */
    private void recover() {
        Map<ClusterName, Optional<CaptureRecord>> reads = reads();
        StateStore.State state = states.current();
        ClusterName original = Routing.defaultCluster(config.initialMode());
        RouteRecovery.Verdict verdict = RouteRecovery.recover(fileAtStart ? states.decisions() : null, fileAtStart ? state : null, reads, original,
                clock.millis());
        DecisionWriter.Result result = null;
        switch (verdict.action()) {
            case RESTORE -> {
                // the file's decision stands
            }
            case RESOLVE -> result = await(writer.resolve());
            case INITIALIZE -> result = await(writer.initialize(verdict.decision(), original, state.route()));
            case FIRST_USE -> result = await(writer.initialize(null, original, state.route()));
            case ADOPT -> writer.adopt(verdict.decision(), verdict.decision().destination());
            case UNREADY -> {
                unreadyReason = verdict.reason();
                failures.warn("unready", "The controller cannot establish the route yet: %s; new proxies stay unready and it tries again", verdict.reason());
                return;
            }
        }
        if (result != null && result.status() == DecisionWriter.Status.HELD) {
            // a cluster holds a decision that this controller does not know: the next recovery adopts it rather than a first use
            fileAtStart = false;
        }
        RoutingDecision committed = committed();
        if (committed == null) {
            unreadyReason = verdict.action() + " ended as " + (result == null ? "nothing" : result.status());
            failures.warn("unready", "The controller cannot establish the route yet: %s; it tries again", unreadyReason);
            return;
        }
        if (!fileAtStart || state.capture() == null) {
            publishRecovered(committed);
        }
        sendSleeps(verdict.sleeps());
        unreadyReason = null;
        established = true;
        states.captureRoundDone();
        LOG.infof("The route stands at generation %d: %s %s on %s%s (%s)", committed.generation(), committed.captureState(), committed.route().wireValue(),
                committed.destination(), committed.drainPhase() == null ? "" : ", " + committed.drainPhase() + " from " + committed.drainFrom(),
                verdict.action());
        if (verdict.drainExpired()) {
            LOG.infof("The drain's deadline passed while the controller was down; it resumes in the closing step");
        }
    }

    /** Writes the recovered decision into the state that the proxies follow, as no intact state file held it (R-PRX-100, R-PRX-158). */
    private void publishRecovered(RoutingDecision decision) {
        StateStore.State state = states.current();
        Mode mode = decision.drainPhase() == null ? Mode.valueOf(decision.destination().name()) : Mode.valueOf("DRAINING_TO_" + decision.destination().name());
        if (state.mode() != mode) {
            Instant deadline = decision.drainDeadline() == null ? null : Instant.ofEpochMilli(decision.drainDeadline());
            states.compareAndSet(state.mode(), mode, "recovery", "recovery", null, deadline);
        }
        states.adoptCapture(decision.captureState(), "recovery", operatorRules == null ? null : operatorRules.hash().orElse(null));
        if (decision.drainPhase() == null && decision.route() != states.current().route()) {
            states.setRoute(decision.route());
        }
    }

    /** Sends the conditional sleeps and waits for their answers; returns whether it sent any. */
    /** Sends the conditional sleeps that the reads call for and returns the reads, read again after a sleep; call it under the state-change boundary. */
    private Map<ClusterName, Optional<CaptureRecord>> sendSleeps(Map<ClusterName, Optional<CaptureRecord>> reads) {
        RoutingDecision committed = committed();
        if (committed != null && states.decisions().proposal() == null && sendSleeps(RouteRecovery.sleeps(committed, reads))) {
            return reads();
        }
        return reads;
    }

    private boolean sendSleeps(List<RouteRecovery.ConditionalSleep> sleeps) {
        for (RouteRecovery.ConditionalSleep sleep : sleeps) {
            LOG.infof("%s still records the ended epoch %s; the controller puts it to sleep at generation %d", sleep.cluster(), sleep.decision().endedEpoch(),
                    sleep.decision().generation());
            DecisionAnswer answer = await(committer.commit(sleep.cluster(), sleep.decision(), DecisionWriter.Site.COPY));
            if (answer == null || answer.outcome() == null || !answer.outcome().stored()) {
                LOG.debugf("The conditional sleep of %s did not store: %s", sleep.cluster(), answer == null ? null : answer.outcome());
            }
        }
        return !sleeps.isEmpty();
    }

    /** The fresh read of each cluster that answered: empty for one that stores no decision. */
    private Map<ClusterName, Optional<CaptureRecord>> reads() {
        Map<ClusterName, CompletableFuture<Optional<CaptureRecord>>> started = new EnumMap<>(ClusterName.class);
        for (ClusterName cluster : ClusterName.values()) {
            started.put(cluster, committer.read(cluster).toCompletableFuture());
        }
        Map<ClusterName, Optional<CaptureRecord>> reads = new EnumMap<>(ClusterName.class);
        started.forEach((cluster, read) -> {
            try {
                reads.put(cluster, read.get(waitLimit().toMillis(), TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                LOG.debugf("Cannot read the decision of %s: %s", cluster, e.toString());
            }
        });
        return reads;
    }

    private <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(waitLimit().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof StateStore.StateWriteException failed) {
                throw failed;
            }
            LOG.debugf("A routing commit did not complete: %s", e.toString());
            return null;
        } catch (TimeoutException e) {
            LOG.debugf("A routing commit did not complete: %s", e.toString());
            return null;
        }
    }

    private Duration waitLimit() {
        return config.readiness().timeout().plusSeconds(1);
    }
}
