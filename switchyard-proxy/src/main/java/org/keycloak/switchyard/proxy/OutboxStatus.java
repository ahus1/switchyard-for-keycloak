// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.ObservedCapture;

/**
 * What the proxy knows of one cluster's outbox, for the status JSON, the page and the verdict (R-STA-31, R-STA-33).
 * {@code counts} are present for {@link State#REPORTED} and, as the last reported counts, for {@link State#STALE}.
 */
public record OutboxStatus(State state, OutboxSummary counts) {

    /** A reported empty outbox is not unavailable information. */
    public enum State {
        /** The cluster answers and reported counts, which may be zero. */
        REPORTED,
        /** The cluster does not answer, so only the counts of its last report are known. */
        STALE,
        /** No counts yet. */
        UNAVAILABLE
    }

    public static OutboxStatus of(ObservedCapture observed) {
        OutboxSummary counts = observed.outbox();
        if (counts != null) {
            return new OutboxStatus(observed.reachable() ? State.REPORTED : State.STALE, counts);
        }
        return new OutboxStatus(State.UNAVAILABLE, null);
    }

    boolean pending() {
        return counts != null && counts.pending() > 0;
    }

    boolean deadLetters() {
        return counts != null && counts.deadLetters() > 0;
    }
}
