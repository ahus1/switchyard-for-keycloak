// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.state.ControllerState.Member;
import org.keycloak.switchyard.proxy.state.ControllerState.MemberState;
import org.keycloak.switchyard.proxy.state.ControllerState.PendingCapture;
import org.keycloak.switchyard.proxy.state.ControllerState.ReturnBarrier;

/**
 * The controller's view for the status JSON and the page (feature 027, R-STA-35, R-STA-36, R-STA-38, R-STA-18, D-312, D-315, D-317): the desired state, the pending capture operation,
 * the freeze, the return barrier and each known proxy with the version and rules it applied, and what it delays.
 * It reads the persisted controller state and the membership and derives everything else, so it stores nothing that could outlive a restart wrongly.
 * A proxy that lost contact is shown as such and stays a known member; neither a timeout nor this view says that the proxy stopped, only a close or an operator's fence does.
 * Instance IDs appear in the authenticated JSON only; the page and the advice use counts.
 * {@link #view} is {@code null} while no proxy ever registered and nothing is pending, so the single-process deployment's status is unchanged until the split roles run;
 * a process started in the controller role asks for the view always (see the constructor's {@code controllerRole}).
 */
public final class ControllerStatus {

    /**
     * Whether the desired state freezes writes and every active known proxy confirmed it (R-STA-35).
     * {@code FREEZING} while an active proxy has not reported that its applied state freezes writes: a pending start, a proxy that joined, and a proxy after a controller restart.
     */
    public enum Freeze { NOT_FROZEN, FREEZING, FROZEN }

    /** Whether the controller has heard from an active proxy within {@link ProxyMembership#CONTACT_TIMEOUT}. */
    public enum Connection { CONNECTED, LOST_CONTACT }

    /** What a proxy holds back. */
    public enum Delay {
        /** The freeze the controller wants is not confirmed by it, which holds back a pending start and means writes may not be refused everywhere. */
        CAPTURE_FREEZE,
        /** The closing step of a switch waits for its requests in flight. */
        CLOSING,
        /** It has not applied the return from a drain, so recording cannot stop. */
        RETURN,
        /** It has not applied the release of the freeze, so it may still refuse writes. */
        FREEZE_RELEASE,
        /** The rules it applied differ from the rules in force, or the controller does not know them yet. */
        RULES
    }

    /** A condition that the operator should look at, shown while it holds. */
    public enum Warning { RULES_DIFFER, FREEZE_RELEASE_UNACKNOWLEDGED, RETURN_UNACKNOWLEDGED, PROXY_LOST_CONTACT }

    /**
     * How fresh a proxy's counts are: {@code CURRENT} while the proxy is connected, {@code STALE} while it lost contact or is closed or fenced, so its counts are the last it reported,
     * and {@code UNAVAILABLE} while it reported none since its incarnation registered or the controller started.
     */
    public enum Availability { CURRENT, STALE, UNAVAILABLE }

    /**
     * The latest counts that one proxy reported in a poll (R-STA-18, R-PRX-21, R-PRX-22, R-PRE-12), owned by that proxy: the requests it held per target and the unknown writes per key
     * since it started, and the writes it refused per code since {@code refusedSince}, the time it last woke, absent while it has not.
     * {@code ageMillis} and {@code sampledAt} tell when the controller received them, and are absent while they are unavailable.
     * No count is shown without its proxy, as counts of different incarnations and wake periods do not add up.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Counters(Availability availability, Long ageMillis, Instant sampledAt, Map<String, ProxyCounters.Target> targets, Map<String, Long> refused,
            Instant refusedSince, Map<String, Long> unknown) {

        static Counters unavailable() {
            return new Counters(Availability.UNAVAILABLE, null, null, null, null, null, null);
        }
    }

    /** How many known proxies have each {@link Availability} of counts. */
    public record Sampling(long current, long stale, long unavailable) {
    }

    /**
     * One known proxy.
     * {@code connection} is absent for a closed or fenced member, which is safely gone.
     * {@code appliedVersion} is the latest version it acknowledged since the controller started, absent before.
     * {@code applied} is what its applied snapshot enforces, as the proxy itself reported it together with that version: absent while the controller has no report since it started,
     * and without rules and hash for a proxy without custom rules, so a proxy behind the desired state shows its old rules and hash.
     * {@code counters} are the counts the proxy last reported, with their freshness.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Proxy(String instanceId, String incarnationId, long registrationCounter, MemberState state, Connection connection, Long appliedVersion,
            AppliedState applied, List<Delay> delays, Counters counters) {

        public Proxy {
            delays = List.copyOf(delays);
        }
    }

    /** A capture operation that waits; {@code waitingFor} names the proxies of a start, or the clusters of a stop, that it waits for. */
    public record Pending(CaptureState target, long version, Instant requestedAt, String by, List<String> waitingFor) {

        public Pending {
            waitingFor = List.copyOf(waitingFor);
        }
    }

    /** The return barrier: the version that every known proxy must apply before recording may stop, and the proxies that have not. */
    public record Return(long version, Instant at, String by, List<String> waitingFor) {

        public Return {
            waitingFor = List.copyOf(waitingFor);
        }
    }

    /**
     * @param desiredVersion the version the proxies apply
     * @param rulesHash      the hash of the rules in force, absent without custom rules
     * @param disconnected   the active proxies without contact, as the gauge counts them
     * @param releasePending the proxies that have not applied the latest freeze release
     * @param sampling       how many known proxies' counts are current, stale or unavailable
     * @param desiredAgeMillis how long ago this status first saw {@code desiredVersion}; a proxy behind a version younger than {@link #APPLYING} is still applying it
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record View(long desiredVersion, Freeze freeze, String rulesHash, Pending pendingCapture, Return returnBarrier, long disconnected,
            List<String> releasePending, List<Warning> warnings, Sampling sampling, List<Proxy> proxies, long desiredAgeMillis) {

        public View {
            releasePending = List.copyOf(releasePending);
            warnings = List.copyOf(warnings);
            proxies = List.copyOf(proxies);
        }
    }

    /**
     * How long a proxy may take to acknowledge a new desired version before the status reports it as behind: the controller publishes a change within its tick,
     * answers the held poll within its step and the proxy acknowledges with its next poll, together well below a second.
     */
    public static final java.time.Duration APPLYING = java.time.Duration.ofSeconds(2);

    private final StateStore store;
    private final ProxyMembership membership;
    private long seenVersion = -1;
    private long seenNanos;
    private final Supplier<String> rulesHash;
    private final Supplier<List<String>> captureBlockers;
    private final Supplier<List<String>> releasePending;
    private final Function<StateStore.State, List<String>> closingWaiting;
    private final boolean controllerRole;

    /**
     * @param rulesHash       the hash of the rules in force, or {@code null}
     * @param captureBlockers what the pending capture operation waits for, as {@link CaptureBarrier#blockers()}
     * @param releasePending  the proxies that did not apply the latest release, as {@link CaptureBarrier#releaseWarnings()}
     * @param closingWaiting  the proxies the closing step of the given state waits for, empty outside the closing step
     */
    public ControllerStatus(StateStore store, ProxyMembership membership, Supplier<String> rulesHash,
            Supplier<List<String>> captureBlockers, Supplier<List<String>> releasePending, Function<StateStore.State, List<String>> closingWaiting) {
        this(store, membership, rulesHash, captureBlockers, releasePending, closingWaiting, false);
    }

    /**
     * As above; {@code controllerRole} is {@code true} only in a process that runs the controller role (T-339), whose {@link #view} then exists also with no known proxy,
     * so that it reports the freeze and the desired state of a controller that no proxy joined yet.
     * The single-process deployment passes {@code false} and keeps its status unchanged.
     */
    public ControllerStatus(StateStore store, ProxyMembership membership, Supplier<String> rulesHash,
            Supplier<List<String>> captureBlockers, Supplier<List<String>> releasePending, Function<StateStore.State, List<String>> closingWaiting,
            boolean controllerRole) {
        this.controllerRole = controllerRole;
        this.store = Objects.requireNonNull(store);
        this.membership = Objects.requireNonNull(membership);
        this.rulesHash = Objects.requireNonNull(rulesHash);
        this.captureBlockers = Objects.requireNonNull(captureBlockers);
        this.releasePending = Objects.requireNonNull(releasePending);
        this.closingWaiting = Objects.requireNonNull(closingWaiting);
    }

    /** The view, or {@code null} while no proxy was ever known and no capture operation, return barrier or freeze release exists. */
    public View view() {
        return membership.serialized(this::build);
    }

    /**
     * The unknown writes per key that the proxies reported, each count since its proxy started (R-STA-18), summed per key over every proxy that reported, stale ones too;
     * {@code null} while none reported, so that an absent report is not shown as no unknown write.
     */
    public static Map<String, Long> unknownWrites(View view) {
        if (view == null) {
            return null;
        }
        Map<String, Long> sum = new java.util.TreeMap<>();
        boolean any = false;
        for (Proxy proxy : view.proxies()) {
            if (proxy.counters().availability() != Availability.UNAVAILABLE) {
                any = true;
                proxy.counters().unknown().forEach((key, count) -> sum.merge(key, count, Long::sum));
            }
        }
        return any ? sum : null;
    }

    /**
     * The hold counts of one target, each since its proxy started, summed over every proxy that reported, stale ones too; {@code null} while none reported.
     * The sum does not include the requests held by a proxy incarnation that is gone, nor by a proxy that has not reported yet.
     */
    public static ProxyCounters.Target holds(View view, String target) {
        if (view == null) {
            return null;
        }
        long held = 0;
        long timeouts = 0;
        long overflows = 0;
        boolean any = false;
        for (Proxy proxy : view.proxies()) {
            ProxyCounters.Target t = proxy.counters().availability() == Availability.UNAVAILABLE ? null : proxy.counters().targets().get(target);
            if (t != null) {
                any = true;
                held += t.held();
                timeouts += t.holdTimeouts();
                overflows += t.holdOverflows();
            }
        }
        return any ? new ProxyCounters.Target(held, timeouts, overflows) : null;
    }

    private Counters counters(String instanceId, boolean connected) {
        ProxyMembership.CounterSample sample = membership.latestCounters(instanceId);
        if (sample == null) {
            return Counters.unavailable();
        }
        ProxyCounters counts = sample.counters();
        return new Counters(connected ? Availability.CURRENT : Availability.STALE, membership.ageMillis(sample), sample.receivedAt(), counts.targets(), counts.refused(),
                counts.refusedSince(), counts.unknown());
    }

    /** The active proxies without contact, for the page's counts. */
    public long disconnected() {
        return membership.disconnected().size();
    }

    private View build() {
        StateStore.State state = store.current();
        ControllerState controller = state.controller();
        if (!controllerRole && controller.members().isEmpty() && controller.pendingCapture() == null && controller.returnBarrier() == null && controller.releaseVersion() == 0) {
            return null;
        }
        String hash = rulesHash.get();
        PendingCapture pending = controller.pendingCapture();
        boolean startWaits = pending != null && pending.target() == CaptureState.RECORDING && !CaptureBarrier.begun(state);
        List<String> blockers = pending == null ? List.of() : captureBlockers.get();
        Set<String> freezeWaiting = startWaits ? Set.copyOf(blockers) : Set.of();
        ReturnBarrier barrier = controller.returnBarrier();
        List<String> returnWaiting = barrier == null ? List.of() : membership.returnPending();
        List<String> releaseWaiting = releasePending.get();
        Set<String> closing = Set.copyOf(closingWaiting.apply(state));
        List<String> lost = membership.disconnected();

        boolean frozen = CaptureBarrier.frozen(state);
        boolean freezeUnconfirmed = false;
        List<Proxy> proxies = new ArrayList<>();
        boolean rulesDiffer = false;
        long current = 0;
        long stale = 0;
        long unavailable = 0;
        for (Member member : controller.members().values()) {
            String id = member.instanceId();
            boolean active = member.state() == MemberState.ACTIVE;
            Long applied = membership.appliedVersion(id);
            AppliedState appliedState = membership.appliedState(id);
            List<Delay> delays = new ArrayList<>();
            if (active) {
                if (freezeWaiting.contains(id) || frozen && (appliedState == null || !appliedState.frozen())) {
                    delays.add(Delay.CAPTURE_FREEZE);
                    freezeUnconfirmed = true;
                }
                if (closing.contains(id)) {
                    delays.add(Delay.CLOSING);
                }
                if (returnWaiting.contains(id)) {
                    delays.add(Delay.RETURN);
                }
                if (releaseWaiting.contains(id)) {
                    delays.add(Delay.FREEZE_RELEASE);
                }
                if (appliedState == null || !Objects.equals(hash, appliedState.rulesHash())) {
                    delays.add(Delay.RULES);
                    rulesDiffer = true;
                }
            }
            boolean connected = active && !lost.contains(id);
            Counters counters = counters(id, connected);
            switch (counters.availability()) {
                case CURRENT -> current++;
                case STALE -> stale++;
                case UNAVAILABLE -> unavailable++;
            }
            proxies.add(new Proxy(id, member.incarnationId(), member.registrationCounter(), member.state(),
                    !active ? null : connected ? Connection.CONNECTED : Connection.LOST_CONTACT, applied, appliedState, delays, counters));
        }

        List<Warning> warnings = new ArrayList<>();
        if (rulesDiffer) {
            warnings.add(Warning.RULES_DIFFER);
        }
        if (!releaseWaiting.isEmpty()) {
            warnings.add(Warning.FREEZE_RELEASE_UNACKNOWLEDGED);
        }
        if (!returnWaiting.isEmpty()) {
            warnings.add(Warning.RETURN_UNACKNOWLEDGED);
        }
        if (!lost.isEmpty()) {
            warnings.add(Warning.PROXY_LOST_CONTACT);
        }

        Freeze freeze = !frozen ? Freeze.NOT_FROZEN : freezeUnconfirmed ? Freeze.FREEZING : Freeze.FROZEN;
        long nanos = membership.nanoTime();
        if (controller.desiredVersion() != seenVersion) {
            seenVersion = controller.desiredVersion();
            seenNanos = nanos;
        }
        return new View(controller.desiredVersion(), freeze, hash,
                pending == null ? null : new Pending(pending.target(), pending.version(), pending.requestedAt(), pending.by(), blockers),
                barrier == null ? null : new Return(barrier.version(), barrier.at(), barrier.by(), returnWaiting),
                lost.size(), releaseWaiting, warnings, new Sampling(current, stale, unavailable), proxies, Math.max(0, (nanos - seenNanos) / 1_000_000));
    }
}
