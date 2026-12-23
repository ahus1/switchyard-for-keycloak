// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A source's answer when the controller takes a fixed cut of its outstanding obligations for a switch (R-PRX-156, D-359).
 *
 * @param cutId   the cut, absent when the source refused it
 * @param members how many obligations the cut holds, counted by the statement that took it; for a refused backlog, how many the source holds
 * @param state   the capture state the source holds
 * @param refusal why the source refused the cut, absent when it took it
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CutTaken(String cutId, Long members, CaptureRecord state, Refusal refusal) {

    public enum Refusal {
        /** The source does not record the epoch. */
        EPOCH,
        /** The source holds more outstanding obligations of the epoch than the switch's limit (R-PRX-162). */
        BACKLOG
    }

    /** Whether the source took the cut. */
    public boolean taken() {
        return cutId != null;
    }
}
