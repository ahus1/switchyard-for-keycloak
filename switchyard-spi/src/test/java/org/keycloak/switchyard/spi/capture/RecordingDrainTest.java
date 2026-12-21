// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.keycloak.models.utils.PostMigrationEvent;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;

/** A node confirms an epoch only after bootstrap and once every transaction that might not record has completed (R-CAP-31). */
class RecordingDrainTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";
    private static final CaptureRecord RECORDING = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, EPOCH, null);

    private final AtomicLong clock = new AtomicLong(1_000);
    private final RecordingDrain drain = new RecordingDrain(clock::get);

    @Test
    void confirmsOnlyAfterKeycloakPublishesTheEndOfBootstrap() {
        assertEquals(new NodeReport.Recording(EPOCH, false, null, 0, null), drain.confirmation(RECORDING));

        drain.bootstrapListener().onEvent(new PostMigrationEvent(null));

        assertEquals(new NodeReport.Recording(EPOCH, true, EPOCH, 0, null), drain.confirmation(RECORDING));
    }

    @Test
    void aTransactionThatDecidedNotToRecordHoldsTheConfirmationUntilItCompletes() {
        drain.bootstrapCompleted();
        RecordingDrain.Ticket asleep = drain.enter();
        asleep.decided(false);
        clock.addAndGet(300_000);
        RecordingDrain.Ticket recording = drain.enter();
        recording.decided(true);

        assertEquals(new NodeReport.Recording(EPOCH, true, null, 1, 300_000L), drain.confirmation(RECORDING),
                "a commit that started before the switch can outlive the reported transaction timeout");

        asleep.close();
        asleep.close();

        assertEquals(EPOCH, drain.confirmation(RECORDING).confirmedEpoch());
    }

    @Test
    void anUndecidedTransactionHoldsTheConfirmationSoNoneSlipsPastTheSwitch() {
        drain.bootstrapCompleted();
        RecordingDrain.Ticket undecided = drain.enter();

        assertNull(drain.confirmation(RECORDING).confirmedEpoch());

        undecided.close();
        assertEquals(EPOCH, drain.confirmation(RECORDING).confirmedEpoch());
    }

    @Test
    void aSleepingViewConfirmsNoEpoch() {
        drain.bootstrapCompleted();
        NodeReport.Recording sleeping = drain.confirmation(new CaptureRecord(CaptureState.SLEEPING, 0L, CaptureRoute.PROXY, 3L, ClusterName.BLUE, null, null));

        assertNull(sleeping.epoch());
        assertNull(sleeping.confirmedEpoch());
        assertTrue(sleeping.bootstrapped());
        assertFalse(drain.confirmation(null).confirmedEpoch() != null);
    }
}
