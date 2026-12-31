// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.spi.store.DispatchStore;

/** The delivery reads no due groups while the controller's queue refuses, and asks for a check instead (R-SPI-128). */
class ReplicationTest {

    private static final List<DispatchStore.Candidate> DUE = List.of(new DispatchStore.Candidate("g1", (short) 0, Set.of("u1")));

    private final AtomicReference<CaptureRecord> view = new AtomicReference<>(recording(CaptureRoute.PROXY));
    private final AtomicBoolean accepting = new AtomicBoolean();
    private final List<CaptureRoute> asked = new ArrayList<>();
    private final List<String> reads = new ArrayList<>();
    private final DirectDelivery.Candidates candidates = Replication.candidates(view::get, route -> {
        asked.add(route);
        return accepting.get();
    }, (epoch, start, limit) -> {
        reads.add(epoch);
        return DUE;
    });

    @Test
    void aClosedGateReadsNoDueGroupsButAsksForACheckAndAnOpenOneReadsThem() {
        assertEquals(List.of(), candidates.page(0, 16));
        assertTrue(reads.isEmpty(), "no read while the queue refuses");
        assertEquals(List.of(CaptureRoute.PROXY), asked, "the scan asks for a check, whichever node holds the first due group");

        accepting.set(true);
        assertEquals(DUE, candidates.page(0, 16));
        assertEquals(List.of("epoch-1"), reads);
    }

    @Test
    void theDirectRouteAndASleepingNodeDoNotAskTheController() {
        view.set(recording(CaptureRoute.DIRECT));
        assertEquals(DUE, candidates.page(0, 16));

        view.set(new CaptureRecord(CaptureState.SLEEPING, 0L, CaptureRoute.PROXY, 1L, ClusterName.GREEN, null, null));
        assertEquals(List.of(), candidates.page(0, 16));
        assertTrue(asked.isEmpty());
    }

    private static CaptureRecord recording(CaptureRoute route) {
        return new CaptureRecord(CaptureState.RECORDING, 0L, route, 1L, ClusterName.GREEN, "epoch-1", null);
    }
}
