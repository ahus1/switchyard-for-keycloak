// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A cluster's capture state, route and when they were stored in its database (R-WIRE-12, R-CAP-1, D-304).
 *
 * @param storedAt epoch milliseconds; {@code null} in a report of a node without a stored record (R-CAP-4)
 * @param generation the committed routing generation, also while sleeping (R-WIRE-12)
 * @param destination the committed destination, also while sleeping (R-WIRE-12)
 * @param recordingEpoch the UUID of the recording cycle, when one runs (R-WIRE-12, R-WIRE-17)
 * @param cloneMarker the clone-ready marker, when present (R-WIRE-12)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CaptureRecord(CaptureState state, Long storedAt, CaptureRoute route, Long generation, ClusterName destination, String recordingEpoch,
        String cloneMarker) {

    public CaptureRecord {
        route = route == null ? CaptureRoute.PROXY : route;
    }
}
