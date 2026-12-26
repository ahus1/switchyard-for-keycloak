// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The source's release of retired obligations, after which the target deletes their receipts and lists (R-APL-44, R-WIRE-19).
 * The body of {@code POST /realms/{realm}/switchyard/releases} and of the controller's {@code POST /q/switchyard/releases}.
 *
 * @param source the cluster that recorded the obligations
 * @param realm the realm's name
 * @param recordingEpoch the recording epoch of the obligations
 * @param obligationIds the released obligations, at most {@link #MAX_OBLIGATIONS}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Release(ClusterName source, String realm, String recordingEpoch, List<String> obligationIds) {

    /** The most obligations in one release (D-391). */
    public static final int MAX_OBLIGATIONS = 100;

    public Release {
        obligationIds = obligationIds == null ? List.of() : List.copyOf(obligationIds);
    }
}
