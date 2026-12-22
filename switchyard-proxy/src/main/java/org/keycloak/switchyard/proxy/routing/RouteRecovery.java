// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.state.DecisionRecord;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Decides at the controller's start which route is authoritative, from the state file and fresh reads of the clusters' stored decisions,
 * never from the configured colour or a queue (R-PRX-28, R-PRX-29, R-PRX-158, R-PRX-160).
 * Until a verdict is ready the controller publishes only the freeze: an established proxy keeps its last route and a new one stays unready
 * (R-PRX-100). Staged until T-432, which runs it at startup and executes the verdict through the {@link DecisionWriter}.
 */
public final class RouteRecovery {

    private RouteRecovery() {
    }

    public enum Action {
        /** The file's settled decision stands; no report is needed (R-PRX-28). */
        RESTORE,
        /** The file's proposal is resolved by a fresh read of its site before any route changes ({@link DecisionWriter#resolve()}). */
        RESOLVE,
        /** A file from before decisions: its route is committed once ({@link DecisionWriter#initialize}). */
        INITIALIZE,
        /** Without a file, the highest committed decision that the clusters store stands (R-PRX-158, R-PRX-160). */
        ADOPT,
        /** Without a file, the original source proves that no decision exists, so the configured destination is committed (A-98, R-PRX-29). */
        FIRST_USE,
        /** Nothing establishes the route; only the freeze is published and new proxies stay unready (R-PRX-100). */
        UNREADY
    }

    /**
     * A sleep for an ended epoch that a returning cluster still records: the authoritative routing at its generation, sleeping, which the
     * extension stores only while the cluster records that epoch, so it neither grants the current epoch nor changes the serving cluster (R-CAP-32).
     */
    public record ConditionalSleep(ClusterName cluster, RoutingDecision decision) {
    }

    /**
     * The outcome of the recovery.
     *
     * @param decision the decision that stands or is to be committed, resolved or initialized; {@code null} when unready
     * @param drainExpired whether the decision's drain is past its deadline, so it resumes at its closing rather than draining on
     * @param sleeps the conditional sleeps for returning clusters of ended cycles
     * @param reason why the controller stays unready, or {@code null}
     */
    public record Verdict(Action action, RoutingDecision decision, boolean drainExpired, List<ConditionalSleep> sleeps, String reason) {

        public Verdict {
            sleeps = List.copyOf(sleeps);
        }

        static Verdict unready(String reason) {
            return new Verdict(Action.UNREADY, null, false, List.of(), reason);
        }

        /**
         * Whether a proxy may serve: every proxy once the route stands, otherwise only one that applied a route before (R-PRX-100).
         * A resolution, an initialization or a first use establishes the route only once its commit is confirmed.
         */
        public boolean proxyReady(boolean established) {
            return action == Action.RESTORE || action == Action.ADOPT || established;
        }
    }

    /**
     * Recovers the route.
     *
     * @param decisions the decisions of an intact state file, or {@code null} without one
     * @param state the state of the intact file, or {@code null} without one
     * @param reads the fresh reads by cluster: an empty optional for a cluster that stores no decision; a cluster that did not answer is absent
     * @param original the configured original source, the only cluster whose empty database proves first use
     * @param now epoch milliseconds
     */
    public static Verdict recover(DecisionRecord decisions, StateStore.State state, Map<ClusterName, Optional<CaptureRecord>> reads, ClusterName original,
            long now) {
        if (decisions != null) {
            if (decisions.proposal() != null) {
                return new Verdict(Action.RESOLVE, decisions.proposal().decision(), false, List.of(), null);
            }
            if (decisions.committed() != null) {
                return settled(Action.RESTORE, decisions.committed(), reads, now);
            }
            try {
                return new Verdict(Action.INITIALIZE, DecisionWriter.restored(Objects.requireNonNull(state)), false, List.of(), null);
            } catch (IllegalStateException e) {
                return Verdict.unready(e.getMessage());
            }
        }
        Optional<CaptureRecord> own = held(reads.get(original));
        Optional<CaptureRecord> peer = held(reads.get(original.peer()));
        boolean ownRead = reads.containsKey(original);
        boolean peerRead = reads.containsKey(original.peer());
        if (own.isPresent() && peer.isPresent() && Objects.equals(own.get().generation(), peer.get().generation())
                && !sameRouting(own.get(), peer.get())) {
            return Verdict.unready("both clusters store generation " + own.get().generation() + " with different routing");
        }
        if (ownRead && peerRead) {
            Optional<CaptureRecord> highest = highest(own, peer);
            if (highest.isEmpty()) {
                return new Verdict(Action.FIRST_USE, null, false, List.of(), null);
            }
            return settled(Action.ADOPT, toDecision(highest.get()), reads, now);
        }
        if (!ownRead && !peerRead) {
            return Verdict.unready("neither cluster answered");
        }
        ClusterName reached = ownRead ? original : original.peer();
        Optional<CaptureRecord> only = ownRead ? own : peer;
        if (only.isEmpty()) {
            return ownRead ? new Verdict(Action.FIRST_USE, null, false, List.of(), null)
                    : Verdict.unready("the original source " + original + " did not answer, and an empty " + reached + " proves nothing");
        }
        CaptureRecord record = only.get();
        if (record.state() == CaptureState.SLEEPING && record.destination() == reached) {
            return settled(Action.ADOPT, toDecision(record), reads, now);
        }
        if (ownRead && record.state() == CaptureState.RECORDING && record.activeSource() == original && record.cloneMarker() == null
                && record.drainPhase() == null) {
            // a confirmed wake of the original before any clone: the missing peer cannot hold a later decision of this cycle
            return settled(Action.ADOPT, toDecision(record), reads, now);
        }
        return Verdict.unready(reached + " alone does not establish the route after cloning; waiting for " + reached.peer());
    }

    /** The conditional sleeps for clusters that still record an epoch that {@code authoritative} has ended (R-CAP-32). */
    public static List<ConditionalSleep> sleeps(RoutingDecision authoritative, Map<ClusterName, Optional<CaptureRecord>> reads) {
        List<ConditionalSleep> sleeps = new ArrayList<>();
        if (authoritative.drainPhase() != null) {
            return sleeps;
        }
        reads.forEach((cluster, read) -> read.ifPresent(record -> {
            boolean ended = record.state() == CaptureState.RECORDING && record.generation() != null
                    && record.generation() < authoritative.generation()
                    && (authoritative.captureState() == CaptureState.SLEEPING || !record.recordingEpoch().equals(authoritative.recordingEpoch()));
            if (ended) {
                sleeps.add(new ConditionalSleep(cluster, new RoutingDecision(authoritative.generation(), authoritative.destination(),
                        CaptureState.SLEEPING, authoritative.route(), null, null, null, null, record.recordingEpoch())));
            }
        }));
        sleeps.sort((a, b) -> a.cluster().compareTo(b.cluster()));
        return sleeps;
    }

    private static Verdict settled(Action action, RoutingDecision decision, Map<ClusterName, Optional<CaptureRecord>> reads, long now) {
        boolean expired = decision.drainDeadline() != null && now >= decision.drainDeadline();
        return new Verdict(action, decision, expired, sleeps(decision, reads), null);
    }

    private static Optional<CaptureRecord> held(Optional<CaptureRecord> read) {
        return read == null ? Optional.empty() : read.filter(r -> r.generation() != null);
    }

    // at equal generations the recording one, as a copy leaves a standby's capture mode as it was
    private static Optional<CaptureRecord> highest(Optional<CaptureRecord> a, Optional<CaptureRecord> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return a.or(() -> b);
        }
        long ga = a.get().generation();
        long gb = b.get().generation();
        if (ga != gb) {
            return ga > gb ? a : b;
        }
        return b.get().state() == CaptureState.RECORDING ? b : a;
    }

    /** Two stores of one generation agree when their routing does; a standby's copy keeps its own capture mode, but never another epoch. */
    static boolean sameRouting(CaptureRecord a, CaptureRecord b) {
        boolean epochsAgree = a.state() != CaptureState.RECORDING || b.state() != CaptureState.RECORDING
                || Objects.equals(a.recordingEpoch(), b.recordingEpoch());
        return a.destination() == b.destination() && a.route() == b.route() && Objects.equals(a.drainPhase(), b.drainPhase())
                && a.drainFrom() == b.drainFrom() && Objects.equals(a.drainDeadline(), b.drainDeadline()) && epochsAgree;
    }

    private static RoutingDecision toDecision(CaptureRecord r) {
        return new RoutingDecision(r.generation(), r.destination(), r.state(), r.route(), r.state() == CaptureState.RECORDING ? r.recordingEpoch() : null,
                r.drainPhase(), r.drainFrom(), r.drainDeadline());
    }
}
