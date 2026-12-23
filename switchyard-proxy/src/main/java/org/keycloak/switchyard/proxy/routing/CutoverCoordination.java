// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.LogValues;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;
import org.keycloak.switchyard.proxy.state.Timeline;

/**
 * The controller's side of a cutover (feature 027, R-PRX-136 to R-PRX-140, D-317); the proxy's side is {@code LocalAdmission}.
 * It decides when the closing step may switch, from the requests in flight that every known proxy reported, and keeps the return barrier.
 * <p>
 * The closing step has a desired-state version, published when the step begins, and a proxy's count of requests to the drained-from cluster counts as zero
 * only from the latest sample that acknowledges that version, taken with the count: a count that predates it, or of a proxy that has not reported, may miss
 * a request routed under the earlier snapshot.
 * A joining proxy is a known member without such a sample, so it holds the step until it reports, as does an isolated one, until it is closed or fenced.
 * The closing version lives in memory: after a restart the step publishes a new version and asks for fresh samples, which a restarted controller needs anyway.
 * <p>
 * Nothing here waits on the network or holds a lock across a wait.
 * {@link #beginClosing} writes the state, so call it under the controller's state-change boundary; a failed write leaves the step unbegun and propagates.
 */
public final class CutoverCoordination {

    private static final Logger LOG = Logger.getLogger(CutoverCoordination.class);
    /** The longest instance ID that the controller accepts, which a log line keeps whole. */
    private static final int MAX_INSTANCE_ID_CHARS = 256;

    private final StateStore store;
    private final ProxyMembership membership;
    private final Function<ClusterName, TargetStats> queues;
    private final Predicate<ClusterName> ready;

    private final Runnable drainEnded;
    private final Clock clock;
    private final Duration inFlightBound;

    private StateStore.State closingFor;
    private long closingVersion;
    private boolean begun;

    /**
     * @param queues the controller's queue statistics per cluster
     * @param ready  whether a cluster is ready
     */
    public CutoverCoordination(StateStore store, ProxyMembership membership, Function<ClusterName, TargetStats> queues, Predicate<ClusterName> ready) {
        this(store, membership, queues, ready, () -> {
        });
    }

    /**
     * @param drainEnded what runs after a return is persisted, outside every lock, to release the holds that wait for the drain (R-PRX-140)
     */
    public CutoverCoordination(StateStore store, ProxyMembership membership, Function<ClusterName, TargetStats> queues, Predicate<ClusterName> ready,
                               Runnable drainEnded) {
        this(store, membership, queues, ready, drainEnded, Clock.systemUTC(), null);
    }

    /**
     * @param inFlightBound how long after the drain's deadline the closing step waits for a nonzero reported count of requests in flight (D-320), {@code null} for no bound;
     *                      a missing or stale sample is never bounded
     */
    public CutoverCoordination(StateStore store, ProxyMembership membership, Function<ClusterName, TargetStats> queues, Predicate<ClusterName> ready,
                               Runnable drainEnded, Clock clock, Duration inFlightBound) {
        this.clock = Objects.requireNonNull(clock);
        this.inFlightBound = inFlightBound;
        this.drainEnded = Objects.requireNonNull(drainEnded);
        this.store = Objects.requireNonNull(store);
        this.membership = Objects.requireNonNull(membership);
        this.queues = Objects.requireNonNull(queues);
        this.ready = Objects.requireNonNull(ready);
    }

    /**
     * Publishes the closing step's version once per closing step, and returns it, or {@code 0} while {@code state} is not closing.
     * The version always advances, also without a member, so that a proxy joining later has a version of this step to acknowledge, never an earlier one.
     * A drain that moved its deadline, ended or returned has no closing version any more.
     *
     * @throws StateStore.StateWriteException if the version could not be persisted; the step is then not begun
     */
    public long beginClosing(StateStore.State state, Instant now) {
        synchronized (this) {
            if (!state.closing(now)) {
                closingFor = null;
                closingVersion = 0;
                begun = false;
                return 0;
            }
            if (sameStep(state)) {
                return closingVersion;
            }
        }
        long version = membership.serialized(this::publish);
        synchronized (this) {
            closingFor = state;
            closingVersion = version;
            begun = true;
        }
        return version;
    }

    private boolean sameStep(StateStore.State state) {
        return closingFor != null && closingFor.mode() == state.mode() && Objects.equals(closingFor.drainDeadline(), state.drainDeadline());
    }

    private long publish() {
        while (true) {
            ControllerState before = store.current().controller();
            long version = Math.addExact(before.desiredVersion(), 1);
            if (store.compareAndSetController(before, before.published(version, before.returnBarrier()))) {
                return version;
            }
        }
    }

    /** The closing step's version, {@code 0} until {@link #beginClosing} published it; {@link #proxiesWaiting} does not rely on it, as a published version can be any. */
    public synchronized long closingVersion() {
        return closingVersion;
    }

    /**
     * The known proxies that do not show zero requests in flight toward {@code origin} under the closing version: one that is active and has no sample
     * acknowledging that version, or whose latest such sample counts a request.
     * Closed and fenced members are safely gone and never wait.
     */
    public List<String> proxiesWaiting(ClusterName origin) {
        return waitingProxies(origin, false).waiting();
    }

    /** As {@link #proxiesWaiting(ClusterName)}, but a nonzero count no longer holds the step once the bound after the drain's deadline is reached (D-320). */
    public List<String> proxiesWaiting(StateStore.State state, ClusterName origin) {
        return waitingProxies(origin, boundReached(state)).waiting();
    }

    private boolean boundReached(StateStore.State state) {
        return inFlightBound != null && state.drainDeadline() != null && !clock.instant().isBefore(state.drainDeadline().plus(inFlightBound));
    }

    /** The members that hold the step, and those with a valid sample that counts requests that the reached bound no longer waits for. */
    private record ProxyWait(List<String> waiting, Map<String, Long> late) {
    }

    private ProxyWait waitingProxies(ClusterName origin, boolean boundReached) {
        long required;
        synchronized (this) {
            required = begun ? closingVersion : Long.MAX_VALUE;
        }
        var waiting = new ArrayList<String>();
        var late = new LinkedHashMap<String, Long>();
        for (ControllerState.Member member : store.current().controller().members().values()) {
            if (member.state() != ControllerState.MemberState.ACTIVE) {
                continue;
            }
            ProxyMembership.Sample sample = membership.latestSample(member.instanceId());
            Long count = sample == null ? null : sample.inFlight().get(origin.name());
            if (sample == null || sample.appliedVersion() == null || sample.appliedVersion() < required || count == null) {
                waiting.add(member.instanceId());
            } else if (count != 0) {
                if (boundReached) {
                    late.put(member.instanceId(), count);
                } else {
                    waiting.add(member.instanceId());
                }
            }
        }
        return new ProxyWait(waiting, late);
    }

    /** The requests in flight toward {@code origin} that the active known proxies show in their latest samples, for the status. */
    public long reportedInFlight(ClusterName origin) {
        long total = 0;
        for (ControllerState.Member member : store.current().controller().members().values()) {
            if (member.state() == ControllerState.MemberState.ACTIVE) {
                ProxyMembership.Sample sample = membership.latestSample(member.instanceId());
                Long count = sample == null ? null : sample.inFlight().get(origin.name());
                total += count == null ? 0 : count;
            }
        }
        return total;
    }

    /**
     * What the closing step waits for now, empty when it can switch (R-PRX-45, R-PRX-139).
     *
     * @param localInFlight the requests in flight toward the drained-from cluster at a proxy in this process, {@code 0} where none runs
     */
    public List<StatusCode> waitingFor(StateStore.State state, long localInFlight) {
        return waitingFor(state, localInFlight, true);
    }

    /**
     * As {@link #waitingFor(StateStore.State, long)}, optionally without the known proxies: the monolith's closing step, which no proxy reports to until the roles split (T-339).
     */
    public List<StatusCode> waitingFor(StateStore.State state, long localInFlight, boolean knownProxies) {
        return evaluate(state, localInFlight, knownProxies).codes();
    }

    private record Evaluation(List<StatusCode> codes, Map<String, Long> late, long localLate) {
    }

    private Evaluation evaluate(StateStore.State state, long localInFlight, boolean knownProxies) {
        var waiting = new ArrayList<StatusCode>();
        ClusterName target = Routing.defaultCluster(state.mode());
        boolean bound = boundReached(state);
        ProxyWait proxies = knownProxies ? waitingProxies(target.peer(), bound) : new ProxyWait(List.of(), Map.of());
        long localLate = bound ? localInFlight : 0;
        if (!bound && localInFlight > 0 || !proxies.waiting().isEmpty()) {
            waiting.add(StatusCode.REQUESTS_IN_FLIGHT);
        }
        TargetStats stats = queues.apply(target);
        if (!state.forced() && stats.pending() + stats.inFlight() > 0) {
            waiting.add(StatusCode.PENDING_BATCHES);
        }
        if (!ready.test(target)) {
            waiting.add(StatusCode.NOT_READY);
        }
        return new Evaluation(waiting, proxies.late(), localLate);
    }

    /**
     * Switches the mode with {@code switchMode} only if the closing step may switch now, deciding and switching as one step under the membership's serialization,
     * so a proxy that joins in between is either counted by the decision or registers after the switch and applies the new mode (R-PRX-139).
     * A completed switch, forced or not, ends the drain's holds without waiting for their batches (R-PRX-140); the monolith does not call this until T-339.
     * Once the bound after the drain's deadline is reached, a nonzero count of a valid closing sample no longer holds the step, and a completed switch warns with
     * the counts it ignored; a missing or stale sample still holds it (D-320).
     * {@code switchMode} writes the state, so it runs under the controller's state-change boundary; it first commits the routing decision on the target and waits for that commit only (R-PRX-157).
     */
    public boolean finishIfReady(StateStore.State state, long localInFlight, boolean knownProxies, BooleanSupplier switchMode) {
        Evaluation[] decided = new Evaluation[1];
        boolean switched = membership.serialized(() -> {
            Evaluation evaluation = evaluate(state, localInFlight, knownProxies);
            if (!evaluation.codes().isEmpty() || !switchMode.getAsBoolean()) {
                return false;
            }
            decided[0] = evaluation;
            return true;
        });
        if (switched) {
            warnLate(state, decided[0]);
            drainEnded.run();
        }
        return switched;
    }

    /** The instance IDs come from the authenticated protocol, so a log line escapes them (CA-24). */
    private static String quotedCounts(Map<String, Long> counts) {
        var out = new StringBuilder("{");
        counts.forEach((id, count) -> out.append(out.length() > 1 ? ", " : "").append(LogValues.quote(id, MAX_INSTANCE_ID_CHARS)).append('=').append(count));
        return out.append('}').toString();
    }

    private void warnLate(StateStore.State state, Evaluation evaluation) {
        if (evaluation.late().isEmpty() && evaluation.localLate() == 0) {
            return;
        }
        ClusterName target = Routing.defaultCluster(state.mode());
        LOG.warnf("The closing step switched from %s to %s although the latest samples count requests in flight toward %s: %s%s. "
                        + "It waited %s after the drain's deadline %s (switchyard.hold.timeout). The counts are the proxies' last samples and may be stale. "
                        + "A request that is still in flight can write a change that Keycloak dispatches late, and that late write can overwrite a newer change of the same user or session; "
                        + "check the users and sessions that changed around the switch",
                state.mode(), target, target.peer(), quotedCounts(evaluation.late()),
                evaluation.localLate() > 0 ? " and " + evaluation.localLate() + " at the proxy of this process" : "", inFlightBound, state.drainDeadline());
    }

    /**
     * Returns from the drain in progress to the steady mode {@code next}, which ends every drain protection at once, without waiting for any proxy (R-PRX-140).
     * The return barrier persists with the mode, so a restart keeps it; call it under the controller's state-change boundary.
     * Returns whether the mode was still {@code expected}.
     *
     * @throws StateStore.StateWriteException if the return could not be persisted; the drain then remains
     */
    public boolean returnFromDrain(Mode expected, Mode next, String by, Map<ClusterName, Timeline.Counters> counters) {
        boolean done = membership.serialized(() -> store.returnFromDrain(expected, next, "cutover", by, counters));
        synchronized (this) {
            closingFor = null;
            closingVersion = 0;
            begun = false;
        }
        if (done) {
            drainEnded.run();
        }
        return done;
    }

    /** The membership this coordination and the proxies' registration, reports and the capture barrier share. */
    public ProxyMembership membership() {
        return membership;
    }

    /** The known proxies that have not applied the return, for the warning that names each one; empty without a barrier. */
    public List<String> returnPending() {
        return membership.returnPending();
    }

    /**
     * Clears the return barrier once every known proxy applied it or is safely gone; call it on each report and regularly, under the state-change boundary.
     * A failed write keeps the barrier.
     */
    public boolean settleReturn() {
        return membership.settleReturn();
    }
}
