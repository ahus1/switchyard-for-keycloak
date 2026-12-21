// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The outcomes of protected obligations that a controller reports to their source node, the body of {@code POST /realms/{realm}/switchyard/outcomes}.
 *
 * @param source the cluster that captured the obligations
 * @param recordingEpoch the recording epoch of the obligations (R-WIRE-17)
 * @param outcomes one entry per obligation (R-WIRE-18)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ObligationOutcomes(ClusterName source, String realm, String recordingEpoch, List<Entry> outcomes) {

    /** What became of one obligation. */
    public enum Disposition {
        APPLIED,
        SUPERSEDED,
        FAILED
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(String obligationId, Disposition disposition) {
    }
}
