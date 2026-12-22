// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CloneEvidenceTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final String MARKER = "33333333-3333-3333-3333-333333333333";

    // R-CAP-27, R-TST-30: a clone taken after the marker carries it; a copy from before it or from an earlier epoch does not
    @Test
    void onlyACloneTakenAfterTheMarkerOfTheSameEpochQualifies() {
        CaptureRecord source = record(CaptureState.RECORDING, EPOCH, MARKER);

        assertTrue(CloneEvidence.peerEligible(source, record(CaptureState.RECORDING, EPOCH, MARKER)), "a fresh rebuild after the marker");
        assertFalse(CloneEvidence.peerEligible(source, record(CaptureState.RECORDING, EPOCH, null)), "a copy from before the marker");
        assertFalse(CloneEvidence.peerEligible(source, record(CaptureState.RECORDING, "22222222-2222-2222-2222-222222222222", MARKER)),
                "a standby of an earlier epoch");
        assertFalse(CloneEvidence.peerEligible(source, record(CaptureState.RECORDING, EPOCH, "44444444-4444-4444-4444-444444444444")),
                "another marker");
        assertFalse(CloneEvidence.peerEligible(source, record(CaptureState.SLEEPING, null, null)), "a sleeping peer");
        assertFalse(CloneEvidence.peerEligible(record(CaptureState.RECORDING, EPOCH, null), record(CaptureState.RECORDING, EPOCH, null)),
                "no marker yet on either side");
        assertFalse(CloneEvidence.peerEligible(source, null), "an unknown peer");
    }

    private static CaptureRecord record(CaptureState state, String epoch, String marker) {
        return new CaptureRecord(state, 1L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, epoch, marker, marker == null ? null : true, ClusterName.BLUE,
                null, null, null);
    }
}
