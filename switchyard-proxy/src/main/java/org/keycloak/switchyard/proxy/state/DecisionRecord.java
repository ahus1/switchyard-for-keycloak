// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.Objects;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;

/**
 * The routing decisions that the controller persists before it commits one at a cluster and publishes it (R-PRX-157, R-PRX-158).
 * A new generation is allocated above every committed and attempted one, so a retry of an uncertain commit never reuses a generation with other content.
 * Staged until T-432.
 *
 * @param committed the last decision a cluster confirmed, or {@code null} before the first one
 * @param committedAt the cluster that confirmed it, or {@code null} with it
 * @param attempted the highest generation proposed so far, committed or not
 * @param proposal the proposal whose commit is not settled yet, or {@code null}; while it is set nothing is published (R-PRX-161)
 */
public record DecisionRecord(RoutingDecision committed, ClusterName committedAt, long attempted, Proposal proposal) {

    public static final DecisionRecord EMPTY = new DecisionRecord(null, null, 0, null);

    public DecisionRecord {
        if ((committed == null) != (committedAt == null)) {
            throw new IllegalArgumentException("A committed decision needs the cluster that confirmed it");
        }
        if (attempted < 0 || committed != null && committed.generation() > attempted) {
            throw new IllegalArgumentException("The attempted generation must be at least the committed one");
        }
        if (proposal != null && proposal.decision().generation() > attempted) {
            throw new IllegalArgumentException("A proposal's generation counts as attempted");
        }
    }

    /** The generation that the next proposal uses: above every committed and attempted one. */
    public long nextGeneration() {
        return Math.addExact(attempted, 1);
    }

    /** This record with {@code next} proposed; its generation counts as attempted from now on. */
    public DecisionRecord propose(Proposal next) {
        return new DecisionRecord(committed, committedAt, Math.max(attempted, next.decision().generation()), next);
    }

    /** This record with the proposal confirmed at its site. */
    public DecisionRecord settle(Proposal settled) {
        return new DecisionRecord(settled.decision(), settled.site(), attempted, null);
    }

    /** This record without the proposal, which its site refused, or which a confirmed fresh read replaces with what the cluster holds. */
    public DecisionRecord abandon() {
        return new DecisionRecord(committed, committedAt, attempted, null);
    }

    /** What the proposal changes: the copy policy and the freeze handling depend on it (R-CAP-25). */
    public enum Kind {
        /** The first decision, from the restored route or the configured destination. */
        INITIAL,
        /** Recording starts with a fresh epoch on the serving cluster. */
        WAKE,
        /** A drain starts, moves its deadline, closes or completes on its target. */
        DRAIN,
        /** A drain is cancelled on the return cluster. */
        CANCEL,
        /** Recording ends on the serving cluster. */
        SLEEP,
        /** The route or the serving cluster changes outside the other transitions. */
        ROUTE
    }

    /**
     * A decision that is persisted before its commit, so a restart knows that it may have been stored (R-PRX-157).
     *
     * @param operationId identifies the operation, so a late answer of an earlier one changes nothing
     * @param kind what the decision changes
     * @param decision the complete decision, generation included
     * @param site the cluster it commits on
     */
    public record Proposal(String operationId, Kind kind, RoutingDecision decision, ClusterName site) {

        public Proposal {
            Objects.requireNonNull(operationId);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(decision);
            Objects.requireNonNull(site);
        }
    }
}
