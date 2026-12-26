// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.ingestion.NodeReports.Progress;
import org.keycloak.switchyard.proxy.ingestion.NodeReports.Trend;
import org.keycloak.switchyard.proxy.ingestion.NodeReports.Unobserved;

// R-STA-8, D-382
class OutboxStallTest {

    private static final long NOW = 1_000_000_000L;
    private static final Progress UNKNOWN = Progress.unknown(List.of(Unobserved.FEW_SAMPLES));
    private static final Progress CONFIRMING = new Progress(Trend.SHRINKING, 2.0, 3.0, 60_000L, 120L, 180L, List.of());
    private static final Progress SILENT = new Progress(Trend.GROWING, 2.0, 0.0, 60_000L, 120L, 0L, List.of());

    private static OutboxStatus pending(long ageMillis) {
        return new OutboxStatus(OutboxStatus.State.REPORTED, new OutboxSummary(5, 0, NOW - ageMillis, NOW - ageMillis, null, OutboxSummary.Crossings.NONE));
    }

    @Test
    void entriesUnderWayToAReadyPeerAreNoCondition() {
        assertNull(OutboxStall.reason(pending(30_000), true, 15_000, CONFIRMING, NOW));
        assertNull(OutboxStall.reason(pending(30_000), true, 15_000, UNKNOWN, NOW), "an unknown trend is no stall");
    }

    @Test
    void theOldestEntryStallsAfterTheObservationInterval() {
        assertEquals("the oldest for 61 s", OutboxStall.reason(pending(61_000), true, 15_000, CONFIRMING, NOW));
        assertNull(OutboxStall.reason(pending(61_000), true, 20_000, CONFIRMING, NOW), "four refresh intervals are longer than a minute");
        assertEquals("the oldest for 81 s", OutboxStall.reason(pending(81_000), true, 20_000, UNKNOWN, NOW));
    }

    @Test
    void anIntervalWithoutConfirmationsStalls() {
        assertEquals("no confirmations in the last 60 s", OutboxStall.reason(pending(30_000), true, 15_000, SILENT, NOW));
    }

    @Test
    void aPeerThatIsNotReadyOrCountsThatAreNotCurrentGiveNoStall() {
        assertNull(OutboxStall.reason(pending(600_000), false, 15_000, SILENT, NOW));
        var stale = new OutboxStatus(OutboxStatus.State.STALE, pending(600_000).counts());
        assertNull(OutboxStall.reason(stale, true, 15_000, SILENT, NOW));
        var deadLettersOnly = new OutboxStatus(OutboxStatus.State.REPORTED, new OutboxSummary(0, 1, NOW - 600_000, null, null, OutboxSummary.Crossings.NONE));
        assertNull(OutboxStall.reason(deadLettersOnly, true, 15_000, SILENT, NOW), "an old dead letter is a problem of its own");
    }
}
