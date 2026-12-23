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
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt, Long oldestPendingCreatedAt, Long limit) {

    public static final OutboxSummary EMPTY = new OutboxSummary(0, 0, null, null, null);

    public OutboxSummary(long pending, long deadLetters, Long oldestCreatedAt) {
        this(pending, deadLetters, oldestCreatedAt, null, null);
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

    /** Whether the node stopped counting the dead letters at the limit. */
    public boolean deadLettersCapped() {
        return limit != null && deadLetters > limit;
    }
}
