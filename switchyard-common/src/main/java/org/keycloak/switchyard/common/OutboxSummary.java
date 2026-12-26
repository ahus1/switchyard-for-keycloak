// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The counts of a cluster's outbox, over all its realms (R-MET-27, R-PRX-112, R-STA-43).
 * With a {@code limit}, the node counted the entries and the dead letters only up to one more than it, so a count above it means more than the limit.
 *
 * @param pending the entries still to settle, the dead letters not included
 * @param oldestCreatedAt when the oldest entry, pending or dead letter, was written, in epoch milliseconds; {@code null} when there is none
 * @param oldestPendingCreatedAt when the oldest pending entry was written, in epoch milliseconds; {@code null} when there is none
 * @param limit the limit up to which the node counted; {@code null} for exact counts
 * @param crossings what the cluster holds to end its changes without crossing the other cluster's (R-STA-49)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt, Long oldestPendingCreatedAt, Long limit, Crossings crossings) {

    public static final OutboxSummary EMPTY = new OutboxSummary(0, 0, null, null, null, Crossings.NONE);

    public OutboxSummary {
        crossings = crossings == null ? Crossings.NONE : crossings;
    }

    public OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt) {
        this(pending, deadLetters, oldestCreatedAt, null, null, Crossings.NONE);
    }

    /**
     * What a cluster holds so that its changes and the other cluster's never cross (R-STA-49), counted, as the entries, only up to one more than
     * the summary's limit.
     *
     * @param parkedGroups the cluster's own groups that the other cluster refused, parked until a change of the other cluster settles them
     * @param oldestParkedAt when the longest parked group was returned, in epoch milliseconds; {@code null} when none is parked
     * @param receipts the receipts of the other cluster's obligations that this cluster applied and that the other cluster has not released
     * @param listedAttempts the other cluster's attempts that a confirmation listed, which this cluster refuses until released
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Crossings(long parkedGroups, Long oldestParkedAt, long receipts, long listedAttempts) {

        public static final Crossings NONE = new Crossings(0, null, 0, 0);
    }

    public boolean isEmpty() {
        return pending == 0 && deadLetters == 0;
    }

    /** The entries of the epoch, pending and dead letters, which the backlog limit counts (R-PRX-162). */
    public long outstanding() {
        return pending + deadLetters;
    }

    /** Whether the node stopped counting the entries at the limit, so that {@link #outstanding()} and {@link #pending()} are only lower bounds. */
    public boolean outstandingCapped() {
        return limit != null && outstanding() > limit;
    }

    /** Whether the node stopped counting {@code count}, one of the counts of {@link #crossings()}, at the limit. */
    public boolean capped(long count) {
        return limit != null && count > limit;
    }

    /** Whether the node stopped counting the dead letters at the limit. */
    public boolean deadLettersCapped() {
        return limit != null && deadLetters > limit;
    }
}
