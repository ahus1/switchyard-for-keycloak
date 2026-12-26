// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * An update of the source that the target refused, as it crosses a change of the target (R-APL-40, R-APL-41, R-APL-43, R-WIRE-19).
 *
 * @param refusedObligationId the refused update's obligation
 * @param refusingObligationIds the target's unconfirmed obligations that refuse it, empty for a listed attempt
 * @param confirmedObligationId the confirmed item of the source whose list names the refused attempt, only for {@link Reason#LISTED}
 * @param reason why the target refused the update
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CrossingChange(String refusedObligationId, List<String> refusingObligationIds, String confirmedObligationId, Reason reason) {

    public CrossingChange {
        refusingObligationIds = refusingObligationIds == null ? List.of() : List.copyOf(refusingObligationIds);
    }

    public enum Reason {
        /** An unconfirmed end of the target, a sign-out, a deletion or a used single-use record (R-APL-40). */
        END,
        /** An unconfirmed change of the serving target (R-APL-41). */
        SERVING,
        /** An attempt that the confirmation of one of the source's items listed (R-APL-43). */
        LISTED;

        @JsonValue
        public String code() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * The body of the apply's {@code 409} answer when it refuses crossing updates.
     *
     * @param error always {@link #ERROR}
     * @param changes the refused updates with what refuses them
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Refusal(String error, List<CrossingChange> changes) {

        public static final String ERROR = "CROSSING_CHANGE";

        public Refusal {
            changes = changes == null ? List.of() : List.copyOf(changes);
        }

        public static Refusal of(List<CrossingChange> changes) {
            return new Refusal(ERROR, changes);
        }
    }
}
