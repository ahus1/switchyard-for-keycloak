// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.state.ControllerState.PendingCapture;

/**
 * The controller's distributed write freeze around recording (feature 027, R-CAP-23, R-CAP-24, R-STA-35, R-STA-36, R-CAP-7, R-CAP-10, D-315).
 * A start persists a pending operation and a new desired-state version that freezes writes, and recording begins only once every known proxy has applied that
 * version and the current rules, or is safely gone.
 * A stop keeps the freeze, as a pending operation targeting {@code SLEEPING}, until every cluster answered a push that started after the stop and so after any
 * earlier push, and only then publishes the release.
 * Registration, barrier evaluation, cancellation and the start of each push run under {@link ProxyMembership#serialized}, so a cancellation cannot release the
 * freeze between the decision to record and its push, and a proxy joining before the transition is waited for.
 * No lock is held while a push is in flight: the push seam returns at once, and its completion only records what the clusters answered, without any file write.
 * The release is persisted by the next {@link #evaluate()}, which the caller runs under its state-change boundary when {@link Result#push()} completes and on each report.
 * The caller also holds the controller's state-change boundary.
 * Before it persists a new capture state it commits the routing decision on the serving cluster, still under {@link ProxyMembership#serialized}, so no proxy
 * joins between the commit and the publication (R-PRX-157); a commit that fails leaves the operation pending, and the next evaluation tries again.
 * The persisted capture state {@code RECORDING} is the point where the start has begun: a pending start whose capture state is already {@code RECORDING}, left
 * by a crash or a failed write, is finished, never cancelled.
 * A cluster counts as stopped only by the answer of such a push; an earlier report, a failed push and an absent answer are no evidence, also after a restart,
 * where the unfinished stop sends a new push.
 * The pending operation and the version of the latest freeze release are persisted, so a restarted controller resumes the operation and warns about a release
 * that proxies have not acknowledged since the restart; nothing here asserts that requests admitted before the freeze finished.
 */
public final class CaptureBarrier {

    public enum Kind {
        /** The barrier is complete and the capture state is now {@code RECORDING}; the push is started. */
        RECORDING,
        /** The start waits for the proxies named in {@code blockers}. */
        PENDING,
        /** The pending start was cancelled and the unfrozen state is published. */
        CANCELLED,
        /** Recording was requested to stop; the freeze holds until the clusters named in {@code blockers} answered a push of the stop. */
        STOPPING,
        /** Recording stopped and the release is published. */
        RELEASED,
        /** Nothing is pending and the capture state is not {@code RECORDING}. */
        IDLE,
        /** Recording stays on: the proxies named in {@code blockers} have not applied the return from a drain, and may still route by the drain (D-317). */
        RETURN_PENDING
    }

    /**
     * What a call decided; {@code blockers} are the proxies or clusters it waits for, and {@code version} the desired-state version of the operation.
     * {@code push} completes when the push this call started finished and its answers were processed, or is {@code null} if it started none; it is for the caller to wait on outside every lock.
     */
    public record Result(Kind kind, List<String> blockers, long version, CompletionStage<Void> push) {

        public Result {
            blockers = List.copyOf(blockers);
        }

        Result(Kind kind, List<String> blockers, long version) {
            this(kind, blockers, version, null);
        }
    }

    private final StateStore store;
    private final ProxyMembership membership;
    private final LongSupplier rulesRevision;
    private final Supplier<String> rulesHash;
    private final Supplier<CompletionStage<Map<ClusterName, CaptureState>>> push;
    private final Predicate<CaptureState> commit;
    private final Clock clock;
    private long pushSequence;
    // the first push of the stop in progress, so only answers of pushes that started after the stop count; 0 while no stop push started in this process
    private long stopFrom;
    private long lastAnswer;
    private boolean stopPushInFlight;
    private Map<ClusterName, CaptureState> confirmed = Map.of();

    /**
     * @param rulesRevision the desired-state version that every proxy must apply for the validated rules to be in force
     * @param rulesHash     the hash of the rules in force, or {@code null} without custom rules, for the timeline entry of the recording start
     * @param push          starts sending the desired capture state to the clusters and returns at once; it must read the desired state when called, queue behind
     *                      earlier pushes to a cluster, and complete with the state each cluster answered that very push with, leaving out a cluster that did not answer
     * @param commit        commits the routing decision with the given capture state on the serving cluster and waits for it; false when it is not committed
     */
    public CaptureBarrier(StateStore store, ProxyMembership membership, LongSupplier rulesRevision, Supplier<String> rulesHash,
            Supplier<CompletionStage<Map<ClusterName, CaptureState>>> push, Predicate<CaptureState> commit, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.membership = Objects.requireNonNull(membership);
        this.rulesRevision = Objects.requireNonNull(rulesRevision);
        this.rulesHash = Objects.requireNonNull(rulesHash);
        this.push = Objects.requireNonNull(push);
        this.commit = Objects.requireNonNull(commit);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Whether the desired state freezes writes: while recording, while its start or stop is pending, and while the capture state is unknown. */
    public static boolean frozen(StateStore.State state) {
        return state.capture() == CaptureState.RECORDING || !state.captureDecided() || state.controller().pendingCapture() != null;
    }

    /** Whether the start has begun: the capture state {@code RECORDING} is persisted, so the monitor may already push it. */
    static boolean begun(StateStore.State state) {
        PendingCapture pending = state.controller().pendingCapture();
        return pending != null && pending.target() == CaptureState.RECORDING && state.capture() == CaptureState.RECORDING;
    }

    /**
     * Requests recording: persists the pending start and its freezing version before returning, and moves on to recording at once when no proxy blocks.
     *
     * @throws StateStore.StateWriteException if the pending start could not be persisted; nothing changed then
     */
    public Result requestStart(String by) {
        return membership.serialized(() -> {
            StateStore.State state = store.current();
            PendingCapture pending = state.controller().pendingCapture();
            if (pending == null && state.capture() == CaptureState.RECORDING) {
                return new Result(Kind.RECORDING, List.of(), state.controller().desiredVersion());
            }
            if (pending == null || pending.target() == CaptureState.SLEEPING) {
                // a stop that still holds the freeze becomes the start, which waits for the new version
                replace(new PendingCapture(CaptureState.RECORDING, 0, clock.instant(), by), true);
            }
            return evaluate(by);
        });
    }

    /**
     * Cancels a start that has not begun recording, persists it and publishes the unfrozen state.
     * Once the capture state {@code RECORDING} is persisted, nothing is cancelled: the start is finished and this returns {@link Kind#RECORDING};
     * the caller then stops recording with {@link #requestStop}.
     */
    public Result cancel() {
        return membership.serialized(() -> {
            StateStore.State state = store.current();
            PendingCapture pending = state.controller().pendingCapture();
            if (pending == null || pending.target() != CaptureState.RECORDING) {
                return status(state);
            }
            if (begun(state)) {
                return finishStart(pending);
            }
            return new Result(Kind.CANCELLED, List.of(), release());
        });
    }

    /**
     * Requests that recording stops: a pending start that has not begun is cancelled; otherwise, while a known proxy has not applied the return from a drain
     * the request is refused with {@link Kind#RETURN_PENDING} and nothing changes; otherwise the capture state becomes {@code SLEEPING} while the freeze stays,
     * and the freeze is released once every cluster answered a push after the stop.
     */
    public Result requestStop(String by) {
        return membership.serialized(() -> {
            StateStore.State state = store.current();
            PendingCapture pending = state.controller().pendingCapture();
            if (pending != null && pending.target() == CaptureState.RECORDING && !begun(state)) {
                return new Result(Kind.CANCELLED, List.of(), release());
            }
            if (pending == null && state.capture() != CaptureState.RECORDING) {
                return status(state);
            }
            if (pending == null || pending.target() == CaptureState.RECORDING) {
                List<String> stale = membership.returnPending();
                if (!stale.isEmpty()) {
                    return new Result(Kind.RETURN_PENDING, stale, store.current().controller().returnBarrier().version());
                }
                // persisted before the capture state changes, so a crash between the two keeps the freeze; it also ends a begun start
                replace(new PendingCapture(CaptureState.SLEEPING, state.controller().desiredVersion(), clock.instant(), by), false);
            }
            return evaluate(by);
        });
    }

    /**
     * Decides a pending operation from the current acknowledgements and push answers; call it on each report and regularly, and after a restart to resume.
     * A stop whose push failed or did not start sends another.
     */
    public Result evaluate() {
        return membership.serialized(() -> evaluate(null));
    }

    private Result evaluate(String by) {
        StateStore.State state = store.current();
        PendingCapture pending = state.controller().pendingCapture();
        if (pending == null) {
            return status(state);
        }
        if (pending.target() == CaptureState.RECORDING) {
            if (!begun(state)) {
                long needed = Math.max(pending.version(), rulesRevision.getAsLong());
                List<String> blockers = membership.unacknowledged(needed);
                if (!blockers.isEmpty()) {
                    return new Result(Kind.PENDING, blockers, pending.version());
                }
                if (!commit.test(CaptureState.RECORDING)) {
                    return new Result(Kind.PENDING, List.of(), pending.version());
                }
                store.setCapture(CaptureState.RECORDING, "capture", by == null ? pending.by() : by, rulesHash.get());
            }
            return finishStart(pending);
        }
        if (state.capture() != CaptureState.SLEEPING) {
            if (!commit.test(CaptureState.SLEEPING)) {
                return new Result(Kind.STOPPING, notStopped(), pending.version());
            }
            store.setCapture(CaptureState.SLEEPING, "capture", pending.by());
        }
        if (stopFrom != 0 && notStopped().isEmpty()) {
            return new Result(Kind.RELEASED, List.of(), release());
        }
        CompletionStage<Void> started = null;
        if (stopFrom == 0 || !stopPushInFlight && !notStopped().isEmpty()) {
            started = startStopPush();
            // a push answered at once is released now, still under the boundary
            if (!confirmed.isEmpty() && notStopped().isEmpty()) {
                return new Result(Kind.RELEASED, List.of(), release(), started);
            }
        }
        return new Result(Kind.STOPPING, notStopped(), pending.version(), started);
    }

    /** Clears the begun start and starts its push; a crash before the clearing resumes here. */
    private Result finishStart(PendingCapture pending) {
        replace(null, false);
        return new Result(Kind.RECORDING, List.of(), pending.version(), startPush());
    }

    private CompletionStage<Void> startPush() {
        pushSequence++;
        CompletableFuture<Void> done = new CompletableFuture<>();
        start().whenComplete((answers, error) -> done.complete(null));
        return done;
    }

    private CompletionStage<Void> startStopPush() {
        long sequence = ++pushSequence;
        if (stopFrom == 0) {
            stopFrom = sequence;
        }
        stopPushInFlight = true;
        CompletableFuture<Void> done = new CompletableFuture<>();
        start().whenComplete((answers, error) -> {
            try {
                // only remembers the answers: no file is written here, as this may run on the event loop; the release is made by the next evaluate
                membership.serialized(() -> {
                    answered(sequence, answers, error);
                    return null;
                });
            } finally {
                done.complete(null);
            }
        });
        return done;
    }

    private CompletionStage<Map<ClusterName, CaptureState>> start() {
        try {
            return push.get();
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Remembers the answers of a stop push, without writing; an answer of a push that started before the stop, a late answer after the operation ended and a failure prove nothing. */
    private void answered(long sequence, Map<ClusterName, CaptureState> answers, Throwable error) {
        PendingCapture pending = store.current().controller().pendingCapture();
        if (stopFrom == 0 || sequence < stopFrom || pending == null || pending.target() != CaptureState.SLEEPING) {
            return;
        }
        stopPushInFlight = false;
        if (error != null || answers == null) {
            confirmed = Map.of();
            return;
        }
        if (sequence < lastAnswer) {
            return;
        }
        lastAnswer = sequence;
        confirmed = Map.copyOf(answers);
    }

    private Result status(StateStore.State state) {
        PendingCapture pending = state.controller().pendingCapture();
        long version = state.controller().desiredVersion();
        if (pending != null) {
            return new Result(pending.target() == CaptureState.RECORDING ? Kind.PENDING : Kind.STOPPING, blockers(state), pending.version());
        }
        return new Result(state.capture() == CaptureState.RECORDING ? Kind.RECORDING : Kind.IDLE, List.of(), version);
    }

    /** The clusters that have not answered a push of the stop with {@code SLEEPING}, including all of them while none was sent. */
    private List<String> notStopped() {
        List<String> waiting = new ArrayList<>();
        for (ClusterName cluster : ClusterName.values()) {
            if (confirmed.get(cluster) != CaptureState.SLEEPING) {
                waiting.add(cluster.name());
            }
        }
        return waiting;
    }

    private List<String> blockers(StateStore.State state) {
        PendingCapture pending = state.controller().pendingCapture();
        if (pending == null) {
            return List.of();
        }
        if (pending.target() == CaptureState.RECORDING) {
            return begun(state) ? List.of() : membership.unacknowledged(Math.max(pending.version(), rulesRevision.getAsLong()));
        }
        return notStopped();
    }

    /** The proxies a pending start waits for, or the clusters a pending stop waits for; empty when nothing is pending. */
    public List<String> blockers() {
        return membership.serialized(() -> blockers(store.current()));
    }

    /** The proxies that have not applied the latest freeze release and may still enforce the freeze; empty while frozen or once all applied it. */
    public List<String> releaseWarnings() {
        return membership.serialized(() -> {
            StateStore.State state = store.current();
            long release = state.controller().releaseVersion();
            if (release == 0 || frozen(state)) {
                return List.of();
            }
            return membership.unacknowledged(release);
        });
    }

    /** Persists the clearing of the pending operation and the release version together, so the unfrozen version and its warning cannot diverge. */
    private long release() {
        while (true) {
            ControllerState before = store.current().controller();
            long version = Math.addExact(before.desiredVersion(), 1);
            ControllerState after = new ControllerState(version, null, before.returnBarrier(), before.counterHighWater(), before.sessionHighWater(),
                    before.members(), version);
            if (store.compareAndSetController(before, after)) {
                resetStop();
                return version;
            }
        }
    }

    private void resetStop() {
        stopFrom = 0;
        lastAnswer = 0;
        stopPushInFlight = false;
        confirmed = Map.of();
    }

    /** Replaces the pending operation, advancing the desired-state version when the freeze it publishes changes, and returns the resulting version. */
    private long replace(PendingCapture next, boolean advance) {
        if (next == null || next.target() == CaptureState.RECORDING) {
            resetStop();
        }
        while (true) {
            ControllerState before = store.current().controller();
            long version = advance ? Math.addExact(before.desiredVersion(), 1) : before.desiredVersion();
            PendingCapture stored = next == null ? null : new PendingCapture(next.target(), next.target() == CaptureState.RECORDING ? version : next.version(),
                    next.requestedAt(), next.by());
            ControllerState after = new ControllerState(version, stored, before.returnBarrier(), before.counterHighWater(), before.sessionHighWater(),
                    before.members(), before.releaseVersion());
            if (store.compareAndSetController(before, after)) {
                return version;
            }
        }
    }
}
