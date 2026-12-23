// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

import org.jboss.logging.Logger;
import org.keycloak.switchyard.proxy.state.ControllerState.Member;
import org.keycloak.switchyard.proxy.state.ControllerState.MemberState;

/**
 * The controller's ordering of proxy arrivals, departures and reports (feature 027, R-PRX-125 to R-PRX-130, D-312).
 * Counters, registrations, closures and fences are persisted in the {@link ControllerState} before the call returns; if the write fails, the call throws
 * {@link StateStore.StateWriteException} and nothing is acknowledged or visible.
 * Counters issued but not yet registered, polling sessions and status samples are kept in memory only, so after a restart a proxy must obtain a new counter or
 * session and report again before a barrier counts it.
 * A fence excludes one incarnation: a different incarnation of the same instance may join against the fenced counter, which makes the member active again.
 * Callers authenticate the proxy or operator; this class only orders what they send.
 */
public final class ProxyMembership {

    private static final Logger LOG = Logger.getLogger(ProxyMembership.class);

    public enum Outcome {
        OK,
        /** The message is based on an older registration or counter than the current one. */
        STALE,
        /** The incarnation is one of the member's earlier incarnations. */
        PRIOR_INCARNATION,
        /** The incarnation's registration is closed by its departure. */
        CLOSED,
        /** The member was reported as safely gone by an operator. */
        FENCED,
        UNKNOWN_MEMBER,
        /** The counter was not issued to this incarnation by this controller process. */
        NOT_ISSUED,
        /** The operator did not confirm that the proxy is externally fenced. */
        NOT_CONFIRMED,
        /** The polling session is not the member's current one. */
        NO_SESSION,
        /** The reported version is newer than any the controller has desired. */
        INVALID_VERSION
    }

    /** The outcome and, where the call issues one, the counter or polling session. */
    public record Result(Outcome outcome, long value) {

        public boolean ok() {
            return outcome == Outcome.OK;
        }
    }

    private record Key(String instanceId, String incarnationId) {
    }

    private record Issue(long counter, long observed) {
    }

    /** The latest accepted status sample of a member: the version it applied when it sampled, or {@code null} when it had applied none, and its in-flight request count per target. */
    public record Sample(long counter, Long appliedVersion, AppliedState applied, Map<String, Long> inFlight) {

        public Sample {
            inFlight = inFlight == null ? Map.of() : Map.copyOf(inFlight);
        }

        public Sample(long counter, Long appliedVersion, Map<String, Long> inFlight) {
            this(counter, appliedVersion, null, inFlight);
        }
    }

    /**
     * The latest counts that an incarnation reported, with the sample counter they came with and when the controller received them.
     * They outlive the polling session and a departure, so a proxy that lost contact or left still shows what it counted; they belong to one incarnation only.
     */
    public record CounterSample(String incarnationId, long sampleCounter, Instant receivedAt, long receivedNanos, ProxyCounters counters) {
    }

    private static final class Live {
        final long session;
        long lastSample;
        long applied = -1;
        Sample latest;
        AppliedState appliedState;
        long contactNanos;

        Live(long session, long lastSample, long contactNanos) {
            this.session = session;
            this.lastSample = lastSample;
            this.contactNanos = contactNanos;
        }
    }

    private record Plan(Result result, ControllerState next, Runnable after) {

        static Plan reject(Outcome outcome) {
            return reject(outcome, 0);
        }

        static Plan reject(Outcome outcome, long value) {
            return new Plan(new Result(outcome, value), null, null);
        }
    }

    /** How long a member may stay silent before it counts as having lost contact: three long polls, which covers one failed poll and its retry. */
    public static final Duration CONTACT_TIMEOUT = ControllerProtocol.LONG_POLL.multipliedBy(3);

    private final StateStore store;
    private final LongSupplier nanoTime;
    private final Map<Key, Issue> issued = new HashMap<>();
    private final Map<String, Live> live = new HashMap<>();
    private final Map<String, CounterSample> counterSamples = new HashMap<>();

    public ProxyMembership(StateStore store) {
        this(store, System::nanoTime);
    }

    /** The membership's monotonic clock, in nanoseconds. */
    long nanoTime() {
        return nanoTime.getAsLong();
    }

    public ProxyMembership(StateStore store, LongSupplier nanoTime) {
        this.store = Objects.requireNonNull(store);
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    /**
     * Issues a counter bound to {@code incarnationId} for a registration, without changing the registered incarnation.
     * {@code observedRegistration} is the registration counter the requester saw, {@code 0} if it saw none; a request based on an older registration is stale.
     * A repeated request on the same basis returns the counter already issued.
     */
    public synchronized Result issueCounter(String instanceId, String incarnationId, long observedRegistration) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        return commit(before -> {
            Member member = before.members().get(instanceId);
            long current = member == null ? 0 : member.registrationCounter();
            if (member != null) {
                if (member.priorIncarnations().contains(incarnationId)) {
                    return Plan.reject(Outcome.PRIOR_INCARNATION);
                }
                if (member.incarnationId().equals(incarnationId) && member.state() != MemberState.ACTIVE) {
                    return Plan.reject(member.state() == MemberState.FENCED ? Outcome.FENCED : Outcome.CLOSED);
                }
            }
            if (observedRegistration != current) {
                return Plan.reject(Outcome.STALE, current);
            }
            Issue existing = issued.get(key(instanceId, incarnationId));
            if (existing != null && existing.observed() == observedRegistration) {
                return new Plan(new Result(Outcome.OK, existing.counter()), null, null);
            }
            long counter = before.counterHighWater() + 1;
            return new Plan(new Result(Outcome.OK, counter), with(before, counter, before.sessionHighWater(), before.members()),
                    () -> issued.put(key(instanceId, incarnationId), new Issue(counter, observedRegistration)));
        });
    }

    /**
     * Registers {@code incarnationId} with a counter issued to it.
     * An identical active registration is accepted again; a different incarnation replaces the current one only with a greater counter,
     * and a closed, earlier or fenced one is rejected.
     */
    public synchronized Result register(String instanceId, String incarnationId, long counter) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        return commit(before -> {
            Member member = before.members().get(instanceId);
            if (member == null) {
                return admit(before, instanceId, incarnationId, counter, null);
            }
            if (member.incarnationId().equals(incarnationId)) {
                if (member.state() != MemberState.ACTIVE) {
                    return Plan.reject(member.state() == MemberState.FENCED ? Outcome.FENCED : Outcome.CLOSED);
                }
                return counter == member.registrationCounter() ? new Plan(new Result(Outcome.OK, counter), null, null) : Plan.reject(Outcome.STALE);
            }
            if (member.priorIncarnations().contains(incarnationId)) {
                return Plan.reject(Outcome.PRIOR_INCARNATION);
            }
            if (counter <= member.registrationCounter()) {
                return Plan.reject(Outcome.STALE);
            }
            return admit(before, instanceId, incarnationId, counter, member);
        });
    }

    private Plan admit(ControllerState before, String instanceId, String incarnationId, long counter, Member replaced) {
        Issue issue = issued.get(key(instanceId, incarnationId));
        if (issue == null || issue.counter() != counter || counter > before.counterHighWater()) {
            return Plan.reject(Outcome.NOT_ISSUED);
        }
        if (issue.observed() != (replaced == null ? 0 : replaced.registrationCounter())) {
            return Plan.reject(Outcome.STALE);
        }
        List<String> prior = new ArrayList<>(replaced == null ? List.of() : replaced.priorIncarnations());
        if (replaced != null) {
            prior.add(replaced.incarnationId());
        }
        Map<String, Member> members = new LinkedHashMap<>(before.members());
        members.put(instanceId, new Member(instanceId, incarnationId, counter, MemberState.ACTIVE, prior));
        return new Plan(new Result(Outcome.OK, counter), with(before, before.counterHighWater(), before.sessionHighWater(), members), () -> {
            issued.remove(key(instanceId, incarnationId));
            live.remove(instanceId);
            LOG.infof("Proxy %s registered: incarnation %s, registration counter %d%s", instanceId, incarnationId, counter,
                    replaced == null ? "" : ", replacing incarnation " + replaced.incarnationId() + " of registration counter " + replaced.registrationCounter());
        });
    }

    /**
     * Closes the registration of {@code incarnationId} after its departure, advancing the counter so that a delayed registration cannot revive it.
     * A departure of an earlier incarnation is rejected and leaves the current one in place; repeating an accepted departure is accepted.
     */
    public synchronized Result depart(String instanceId, String incarnationId, long registrationCounter) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        return commit(before -> {
            Member member = before.members().get(instanceId);
            if (member == null) {
                return Plan.reject(Outcome.UNKNOWN_MEMBER);
            }
            if (member.priorIncarnations().contains(incarnationId)) {
                return Plan.reject(Outcome.PRIOR_INCARNATION);
            }
            if (!member.incarnationId().equals(incarnationId)) {
                return Plan.reject(Outcome.STALE);
            }
            if (member.state() == MemberState.FENCED) {
                return Plan.reject(Outcome.FENCED);
            }
            if (member.state() == MemberState.CLOSED) {
                return new Plan(new Result(Outcome.OK, member.registrationCounter()), null, null);
            }
            if (registrationCounter != member.registrationCounter()) {
                return Plan.reject(Outcome.STALE);
            }
            return retire(before, member, MemberState.CLOSED);
        });
    }

    /**
     * Records that an operator reported a proxy as safely gone, which excludes it from barriers.
     * The operator identifies the incarnation and registration counter they saw and fenced; a fence for any other one is stale and excludes nobody,
     * so a delayed fence cannot exclude a replacement in the same Pod.
     * The operator's authentication is the caller's; {@code externallyFenced} is the operator's confirmation that the proxy cannot serve any more.
     */
    public synchronized Result fence(String instanceId, String incarnationId, long registrationCounter, String by, boolean externallyFenced) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        if (by == null || by.isBlank() || !externallyFenced) {
            return new Result(Outcome.NOT_CONFIRMED, 0);
        }
        return commit(before -> {
            Member member = before.members().get(instanceId);
            if (member == null) {
                return Plan.reject(Outcome.UNKNOWN_MEMBER);
            }
            if (member.priorIncarnations().contains(incarnationId)) {
                return Plan.reject(Outcome.PRIOR_INCARNATION);
            }
            if (!member.incarnationId().equals(incarnationId)) {
                return Plan.reject(Outcome.STALE);
            }
            if (member.state() == MemberState.FENCED) {
                return new Plan(new Result(Outcome.OK, member.registrationCounter()), null, null);
            }
            if (member.state() == MemberState.CLOSED) {
                return Plan.reject(Outcome.CLOSED);
            }
            if (registrationCounter != member.registrationCounter()) {
                return Plan.reject(Outcome.STALE);
            }
            return retire(before, member, MemberState.FENCED);
        });
    }

    private Plan retire(ControllerState before, Member member, MemberState state) {
        long counter = before.counterHighWater() + 1;
        Map<String, Member> members = new LinkedHashMap<>(before.members());
        members.put(member.instanceId(), new Member(member.instanceId(), member.incarnationId(), counter, state, member.priorIncarnations()));
        return new Plan(new Result(Outcome.OK, counter), with(before, counter, before.sessionHighWater(), members), () -> {
            live.remove(member.instanceId());
            issued.remove(key(member.instanceId(), member.incarnationId()));
            if (state == MemberState.CLOSED) {
                LOG.infof("Proxy %s departed: incarnation %s, registration counter %d closed with counter %d", member.instanceId(), member.incarnationId(),
                        member.registrationCounter(), counter);
            }
        });
    }

    /** Starts a polling session for the active current incarnation; the session number is above every one reserved before, also before a restart. */
    public synchronized Result openSession(String instanceId, String incarnationId) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        return commit(before -> {
            Outcome refused = refuseUnlessActive(before, instanceId, incarnationId);
            if (refused != null) {
                return Plan.reject(refused);
            }
            long session = before.sessionHighWater() + 1;
            return new Plan(new Result(Outcome.OK, session), with(before, before.counterHighWater(), session, before.members()), () -> {
                Live old = live.get(instanceId);
                live.put(instanceId, new Live(session, old == null ? 0 : old.lastSample, nanoTime.getAsLong()));
            });
        });
    }

    /**
     * Records a status sample of a polling session: its sample counter and the desired-state version the proxy applied.
     * A sample of an old session or with a counter that is not above the last one changes nothing.
     */
    public synchronized Result report(String instanceId, String incarnationId, long session, long sampleCounter, long appliedVersion) {
        return report(instanceId, incarnationId, session, sampleCounter, Long.valueOf(appliedVersion), Map.of());
    }

    public synchronized Result report(String instanceId, String incarnationId, long session, long sampleCounter, long appliedVersion,
            Map<String, Long> inFlight) {
        return report(instanceId, incarnationId, session, sampleCounter, Long.valueOf(appliedVersion), inFlight);
    }

    /**
     * As above, with the in-flight request count per target that the proxy read together with {@code appliedVersion}.
     * The counts count as fresh only through {@link #latestSample}, which pairs them with that version.
     * A {@code null} version says the proxy has applied no state: the sample is recorded, but it acknowledges no version, not even 0, and keeps an earlier
     * acknowledgement of the same session.
     */
    public synchronized Result report(String instanceId, String incarnationId, long session, long sampleCounter, Long appliedVersion,
            Map<String, Long> inFlight) {
        return report(instanceId, incarnationId, session, sampleCounter, appliedVersion, null, inFlight);
    }

    /**
     * As above, with the state of the snapshot that {@code appliedVersion} names; both are {@code null} together while nothing is applied.
     * Without the rules' text, the text of the same hash that an earlier sample of the session carried is kept; a changed hash without text leaves the text unknown.
     * The state is kept for the highest version of the session: a later sample that applied nothing, or a lower version, does not replace it.
     * A higher version without its state makes the state unknown, as the kept one belongs to an older version.
     */
    public synchronized Result report(String instanceId, String incarnationId, long session, long sampleCounter, Long appliedVersion, AppliedState applied,
            Map<String, Long> inFlight) {
        return report(instanceId, incarnationId, session, sampleCounter, appliedVersion, applied, inFlight, null);
    }

    /**
     * As above, with the proxy's own counts, or {@code null} when the sample carries none, which keeps the counts of an earlier sample.
     * The counts of an accepted sample replace those of an earlier one of the same incarnation and those of any other incarnation, as a restarted proxy counts from zero.
     */
    public synchronized Result report(String instanceId, String incarnationId, long session, long sampleCounter, Long appliedVersion, AppliedState applied,
            Map<String, Long> inFlight, ProxyCounters counters) {
        Objects.requireNonNull(instanceId);
        Objects.requireNonNull(incarnationId);
        ControllerState state = store.current().controller();
        Outcome refused = refuseUnlessActive(state, instanceId, incarnationId);
        if (refused != null) {
            return new Result(refused, 0);
        }
        Live current = live.get(instanceId);
        if (current == null || current.session != session) {
            return new Result(Outcome.NO_SESSION, 0);
        }
        if (sampleCounter <= current.lastSample) {
            return new Result(Outcome.STALE, current.lastSample);
        }
        if (appliedVersion != null && (appliedVersion < 0 || appliedVersion > state.desiredVersion())) {
            return new Result(Outcome.INVALID_VERSION, 0);
        }
        if (applied != null && appliedVersion == null) {
            return new Result(Outcome.INVALID_VERSION, 0);
        }
        current.lastSample = sampleCounter;
        current.contactNanos = nanoTime.getAsLong();
        // the state belongs to the highest version accepted: a later sample with a lower version still counts for contact and in-flight counts, but must not replace it
        long previouslyApplied = current.applied;
        boolean newest = appliedVersion != null && appliedVersion >= previouslyApplied;
        if (appliedVersion != null) {
            current.applied = Math.max(current.applied, appliedVersion);
        }
        if (appliedVersion != null && appliedVersion > previouslyApplied && applied == null) {
            current.appliedState = null;
        }
        if (applied != null && newest) {
            AppliedState before = current.appliedState;
            current.appliedState = applied.rules() == null && applied.rulesHash() != null && before != null && applied.rulesHash().equals(before.rulesHash())
                    ? new AppliedState(applied.mode(), applied.frozen(), applied.rulesHash(), before.rules())
                    : applied;
        }
        current.latest = new Sample(sampleCounter, appliedVersion, applied, inFlight);
        if (counters != null) {
            counterSamples.put(instanceId, new CounterSample(incarnationId, sampleCounter, Instant.now(), nanoTime.getAsLong(), counters));
        }
        return new Result(Outcome.OK, current.applied);
    }

    /** Runs {@code action} while no registration, departure, fence or report changes the membership, so a barrier decision and its transition see the same members. */
    public synchronized <T> T serialized(java.util.function.Supplier<T> action) {
        return action.get();
    }

    /** The latest sample of the member's current polling session, or {@code null} while it has reported none since the session or controller process started. */
    public synchronized Sample latestSample(String instanceId) {
        Live l = live.get(instanceId);
        return l == null ? null : l.latest;
    }

    /**
     * The latest counts that the member's current incarnation reported, also after its session ended or it left, or {@code null} while it reported none:
     * a new incarnation, or a controller restart, starts without any, and nothing of an earlier incarnation is shown for it.
     */
    public synchronized CounterSample latestCounters(String instanceId) {
        CounterSample sample = counterSamples.get(instanceId);
        Member member = store.current().controller().members().get(instanceId);
        return sample == null || member == null || !member.incarnationId().equals(sample.incarnationId()) ? null : sample;
    }

    /** How long ago the controller received the counts, in milliseconds. */
    public synchronized long ageMillis(CounterSample sample) {
        return Math.max(0, (nanoTime.getAsLong() - sample.receivedNanos()) / 1_000_000);
    }

    /** The highest desired-state version that the member's current session acknowledged, or {@code null} while it acknowledged none since the session or controller process started. */
    public synchronized Long appliedVersion(String instanceId) {
        Live l = live.get(instanceId);
        return l == null || l.applied < 0 ? null : l.applied;
    }

    /** What the member's applied snapshot enforces, as its latest sample of the current session reported, or {@code null} while it reported none since the session or controller process started. */
    public synchronized AppliedState appliedState(String instanceId) {
        Live l = live.get(instanceId);
        return l == null ? null : l.appliedState;
    }

    /**
     * Whether an active member has lost contact: it has no polling session in this controller process, or its last accepted report is older than {@link #CONTACT_TIMEOUT}.
     * This is observation only: a member that lost contact may still serve, so it stays a known member until it departs or an operator fences it.
     */
    public synchronized boolean lostContact(String instanceId) {
        Live l = live.get(instanceId);
        return l == null || nanoTime.getAsLong() - l.contactNanos > CONTACT_TIMEOUT.toNanos();
    }

    /** The active members that have lost contact; closed and fenced members are safely gone and are not counted. */
    public synchronized List<String> disconnected() {
        List<String> lost = new ArrayList<>();
        for (Member member : store.current().controller().members().values()) {
            if (member.state() == MemberState.ACTIVE && lostContact(member.instanceId())) {
                lost.add(member.instanceId());
            }
        }
        return lost;
    }

    /** The active members that have not reported, in a current session, that they applied {@code version}; empty when a barrier on it is complete. */
    public synchronized List<String> unacknowledged(long version) {
        List<String> waiting = new ArrayList<>();
        for (Member member : store.current().controller().members().values()) {
            if (member.state() != MemberState.ACTIVE) {
                continue;
            }
            Live l = live.get(member.instanceId());
            if (l == null || l.applied < version) {
                waiting.add(member.instanceId());
            }
        }
        return waiting;
    }

    /** The active members that have not reported applying the return barrier's version; empty without a barrier or once every known member applied it or is safely gone. */
    public synchronized List<String> returnPending() {
        ControllerState.ReturnBarrier barrier = store.current().controller().returnBarrier();
        return barrier == null ? List.of() : unacknowledged(barrier.version());
    }

    /**
     * Clears the persisted return barrier once no member is pending; a member with no report since a restart still is, so a missing sample never clears it.
     * Returns whether a barrier was cleared.
     *
     * @throws StateStore.StateWriteException if the clearing could not be persisted; the barrier stays then
     */
    public synchronized boolean settleReturn() {
        if (store.current().controller().returnBarrier() == null || !returnPending().isEmpty()) {
            return false;
        }
        while (true) {
            ControllerState before = store.current().controller();
            if (before.returnBarrier() == null) {
                return false;
            }
            if (store.compareAndSetController(before, before.published(before.desiredVersion(), null))) {
                return true;
            }
        }
    }

    public synchronized boolean acknowledged(long version) {
        return unacknowledged(version).isEmpty();
    }

    private static Outcome refuseUnlessActive(ControllerState state, String instanceId, String incarnationId) {
        Member member = state.members().get(instanceId);
        if (member == null) {
            return Outcome.UNKNOWN_MEMBER;
        }
        if (member.priorIncarnations().contains(incarnationId)) {
            return Outcome.PRIOR_INCARNATION;
        }
        if (!member.incarnationId().equals(incarnationId)) {
            return Outcome.UNKNOWN_MEMBER;
        }
        return switch (member.state()) {
            case ACTIVE -> null;
            case CLOSED -> Outcome.CLOSED;
            case FENCED -> Outcome.FENCED;
        };
    }

    private Result commit(java.util.function.Function<ControllerState, Plan> decide) {
        while (true) {
            ControllerState before = store.current().controller();
            Plan plan = decide.apply(before);
            if (plan.next() == null) {
                return plan.result();
            }
            if (store.compareAndSetController(before, plan.next())) {
                plan.after().run();
                return plan.result();
            }
        }
    }

    private static ControllerState with(ControllerState before, long counterHighWater, long sessionHighWater, Map<String, Member> members) {
        return new ControllerState(before.desiredVersion(), before.pendingCapture(), before.returnBarrier(), counterHighWater, sessionHighWater, members,
                before.releaseVersion());
    }

    private static Key key(String instanceId, String incarnationId) {
        return new Key(instanceId, incarnationId);
    }
}
