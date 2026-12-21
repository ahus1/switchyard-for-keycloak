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
 * @param cloneVerified whether the marker waited for every commit the database could still complete; {@code false} on databases where it cannot
 *                      (R-CAP-26), {@code null} without a marker
 * @param activeSource the cluster that committed the wake of the running cycle, when one runs (R-CAP-25)
 * @param drainPhase the phase of a drain in progress; absent when none runs (R-CAP-30)
 * @param drainFrom the cluster being drained; absent when no drain runs (R-CAP-30)
 * @param drainDeadline epoch milliseconds by which the drain must end; absent when no drain runs (R-CAP-30)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CaptureRecord(CaptureState state, Long storedAt, CaptureRoute route, Long generation, ClusterName destination, String recordingEpoch,
        String cloneMarker, Boolean cloneVerified, ClusterName activeSource, String drainPhase, ClusterName drainFrom, Long drainDeadline) {

    public CaptureRecord {
        route = route == null ? CaptureRoute.PROXY : route;
    }

    /** A record without clone verification, active source or drain. */
    public CaptureRecord(CaptureState state, Long storedAt, CaptureRoute route, Long generation, ClusterName destination, String recordingEpoch,
            String cloneMarker) {
        this(state, storedAt, route, generation, destination, recordingEpoch, cloneMarker, null, null, null, null, null);
    }
}
