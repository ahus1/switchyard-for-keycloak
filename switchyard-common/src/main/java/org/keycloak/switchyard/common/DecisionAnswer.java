// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A cluster's answer to a routing decision that the controller commits or copies there (R-PRX-157).
 *
 * @param outcome whether the cluster stored the decision now or before, or refused it
 * @param state the decision the cluster holds afterwards; absent if it holds none
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DecisionAnswer(Outcome outcome, CaptureRecord state) {

    public enum Outcome {
        /** The decision is stored now. */
        COMMITTED,
        /** The same decision was stored before, so a retry succeeds without a write. */
        IDENTICAL,
        /** A higher generation is stored, or the decision is a sleep for a cycle that has already ended. */
        STALE,
        /** The cluster holds the same generation with other content, or a running epoch that only a sleep naming it can end. */
        CONFLICT;

        /** Whether the cluster holds the decision. */
        public boolean stored() {
            return this == COMMITTED || this == IDENTICAL;
        }
    }
}
