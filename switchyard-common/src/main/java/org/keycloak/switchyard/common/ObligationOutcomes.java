// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The outcomes of delivered batches that a controller reports to their source node, the body of {@code POST /realms/{realm}/switchyard/outcomes}.
 * A batch is confirmed or not as a whole, as its target applies it in one transaction; the source settles every group of an attempt in this realm (D-376).
 *
 * @param source the cluster that captured the obligations
 * @param recordingEpoch the recording epoch of the batches (R-WIRE-17)
 * @param attempts one entry per settled attempt
 * @param accepting whether the controller's queue for the source's peer accepts batches when the call is built (R-WIRE-21)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ObligationOutcomes(ClusterName source, String realm, String recordingEpoch, List<Attempt> attempts, boolean accepting) {

    /**
     * The outcome of one attempt's batch for this realm.
     *
     * @param attemptId the attempt the source reserved for the batch
     * @param failures the items that did not apply, empty when the batch is confirmed
     * @param listed the target's listed attempts per applied item, from its answer (R-APL-42)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Attempt(UUID attemptId, List<Failure> failures, List<ApplyAnswer.Listing> listed) {

        public Attempt {
            failures = failures == null ? List.of() : List.copyOf(failures);
            listed = listed == null ? List.of() : List.copyOf(listed);
        }

        @JsonIgnore
        public boolean confirmed() {
            return failures.isEmpty();
        }
    }

    /**
     * An item of the batch that did not apply.
     *
     * @param obligationId the item's obligation
     * @param groupId the group that recorded the item
     * @param retry whether sending the group again can succeed; otherwise it becomes a dead letter
     * @param reason a short code for the reason
     * @param crossing the refused update and what refuses it, when the target answered {@code CROSSING_CHANGE}
     * @param missing the object the target lacks, when it answered {@code missing_reference} (R-WIRE-20)
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Failure(String obligationId, UUID groupId, boolean retry, String reason, CrossingChange crossing, MissingReference missing) {
    }
}
