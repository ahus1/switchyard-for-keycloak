// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.Objects;

/** The clone evidence that lets two clusters replicate in one cycle (R-CAP-26, R-CAP-27, R-PRX-158). */
public final class CloneEvidence {

    private CloneEvidence() {
    }

    /**
     * Whether two clusters' stored states let them replicate: both record the same epoch with the same clone-ready marker, so the standby is a
     * clone taken after the marker and neither a copy from before it nor yesterday's standby (R-CAP-27).
     * The controller checks it before it sends on the proxy route and a source before it sends on the direct route.
     */
    public static boolean peerEligible(CaptureRecord self, CaptureRecord peer) {
        return recordsWithMarker(self) && recordsWithMarker(peer) && self.recordingEpoch().equals(peer.recordingEpoch())
                && self.cloneMarker().equals(peer.cloneMarker());
    }

    private static boolean recordsWithMarker(CaptureRecord record) {
        return record != null && record.state() == CaptureState.RECORDING && record.recordingEpoch() != null && Objects.nonNull(record.cloneMarker());
    }
}
