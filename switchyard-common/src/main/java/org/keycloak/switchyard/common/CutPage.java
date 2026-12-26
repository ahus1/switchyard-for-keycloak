// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One page of the blockers of a fixed source cut, by group and then obligation ID, read from the source's current state (R-SPI-93): every member that
 * is still outstanding and not accepted by the pinned queue. A cut that is no longer open, because an administrator removed obligations, the
 * controller invalidated or completed it, or it expired, answers with {@code open} false and no blockers, and never counts as clear.
 *
 * @param open     whether the cut is open, read after the blockers, so a removal that hid a member shows as a closed cut
 * @param blockers the blockers in the blocking groups after the requested group ID, at most the requested number of groups; a page may carry
 *                 none and still continue, as a blocking group a later commit wrote holds no member
 * @param next     the group ID to continue after; absent on the last page
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CutPage(boolean open, List<Blocker> blockers, String next) {

    public CutPage {
        blockers = blockers == null ? List.of() : List.copyOf(blockers);
    }

    /** How a blocker's group is scheduled at the source. */
    public enum State {
        PENDING, RESERVED, IN_FLIGHT, QUEUED, DEAD_LETTER, PARKED
    }

    /**
     * An outstanding member of the cut.
     *
     * @param incarnation the queue that accepted the group, for {@code QUEUED}; always another queue than the pinned one
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Blocker(String obligationId, String groupId, String realmId, State state, String attemptId, String incarnation, String reason) {
    }
}
