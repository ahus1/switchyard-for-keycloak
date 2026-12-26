// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The body of the apply's {@code 200} answer: per applied item, the target's attempts with an open send that the item replaced (R-APL-42, R-WIRE-19).
 * A copy of an item gets the list stored with its receipt.
 *
 * @param items the items whose list is not empty
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ApplyAnswer(List<Listing> items) {

    public ApplyAnswer {
        items = items == null ? List.of() : List.copyOf(items);
    }

    /**
     * The list of one applied item.
     *
     * @param obligationId the applied item's obligation
     * @param attempts the target's listed attempts
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Listing(String obligationId, List<ListedAttempt> attempts) {

        public Listing {
            attempts = attempts == null ? List.of() : List.copyOf(attempts);
        }
    }

    /**
     * An attempt of the target with an open send.
     *
     * @param attemptId the attempt
     * @param obligationIds its obligations of the item's entity and of what the item covers
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ListedAttempt(UUID attemptId, List<String> obligationIds) {

        public ListedAttempt {
            obligationIds = obligationIds == null ? List.of() : List.copyOf(obligationIds);
        }
    }
}
