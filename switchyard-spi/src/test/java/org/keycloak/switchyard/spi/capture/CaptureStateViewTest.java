// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.SwitchyardConfig;

/** The node acts on and reports the state from {@code SWITCHYARD_STATE} as stored, also while sleeping (R-CAP-5, R-CAP-27, R-CAP-30). */
class CaptureStateViewTest {

    private static final String EPOCH = "11111111-1111-1111-1111-111111111111";

    private final CaptureSwitch capture = new Dispatcher(new SwitchyardConfig(ClusterName.GREEN, URI.create("http://127.0.0.1:1"),
            "a-shared-secret-of-at-least-32-bytes", SwitchyardConfig.DEFAULT_DISPATCH_TIMEOUT, SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
            SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"), SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT,
            SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME, null, SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW)).capture();

    @Test
    void aSleepingStateKeepsItsGenerationAndDestinationWithoutSending() {
        CaptureRecord sleeping = new CaptureRecord(CaptureState.SLEEPING, 0L, CaptureRoute.DIRECT, 4L, ClusterName.GREEN, null, null);

        capture.update(sleeping);

        assertFalse(capture.recording());
        assertEquals(CaptureRoute.PROXY, capture.route(), "a sleeping node sends nothing on either route");
        CaptureReport report = capture.report();
        assertEquals(sleeping, report.record());
        assertTrue(report.stored());
    }

    @Test
    void anInheritedEpochIsReportedWithoutAMarkerAndAMarkerLaterTriggersAReport() {
        AtomicInteger reports = new AtomicInteger();
        capture.onChange(reports::incrementAndGet);
        CaptureRecord inherited = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, EPOCH, null);

        capture.update(inherited);
        capture.update(inherited);
        capture.update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY, 2L, ClusterName.BLUE, EPOCH, "marker-1"));

        assertEquals(2, reports.get());
        assertEquals("marker-1", capture.report().record().cloneMarker());
        assertEquals(EPOCH, capture.report().record().recordingEpoch());
    }
}
