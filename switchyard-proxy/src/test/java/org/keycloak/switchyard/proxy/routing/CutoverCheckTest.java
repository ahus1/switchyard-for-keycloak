// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.TargetStats;

/** The route and the outbox that a cutover refuses for (R-PRX-111, R-PRX-112). */
class CutoverCheckTest {

    private static ObservedCapture observed(ClusterName cluster, CaptureRoute route, OutboxSummary outbox) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(CaptureState.RECORDING, 1L, route, null, null, null, null), true, 5L, 60_000, outbox), true, null);
    }

    private static List<Blocker> refusals(Mode current, Map<ClusterName, ObservedCapture> captures) {
        return CutoverCheck.refusals(current, Mode.GREEN, c -> true, captures::get, c -> List.of());
    }

    @Test
    void refusesACutoverWhileACaptureRecordNamesTheDirectRoute() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.PROXY, OutboxSummary.EMPTY),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.DIRECT, OutboxSummary.EMPTY));
        assertEquals(List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.GREEN)), refusals(Mode.BLUE, captures));
    }

    @Test
    void acceptsACutoverWhenBothRecordsNameTheProxyRoute() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.PROXY, OutboxSummary.EMPTY),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.PROXY, OutboxSummary.EMPTY));
        assertEquals(List.of(), refusals(Mode.BLUE, captures));
    }

    // R-PRX-156, R-PRX-162: an outbox with entries refuses nothing, a reported backlog above the limit does, and only the route allows the handover
    @Test
    void refusesTheRouteAndABacklogAboveTheLimitButNotAnOutboxWithEntries() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.DIRECT, new OutboxSummary(1, 0, 1L)),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.PROXY, new OutboxSummary(0, 2, 1L)));
        var route = List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.BLUE));
        assertEquals(route, refusals(Mode.BLUE, captures));
        assertTrue(CutoverCheck.canStartHandover(Mode.BLUE, Mode.GREEN, CaptureRoute.DIRECT, route));

        var backlog = CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, captures::get, c -> List.of(), c -> null, c -> c == ClusterName.GREEN);
        assertEquals(List.of(new Blocker(StatusCode.ROUTE_NOT_PROXY, ClusterName.BLUE), new Blocker(StatusCode.BACKLOG_TOO_LARGE, ClusterName.GREEN)), backlog);
        assertFalse(CutoverCheck.canStartHandover(Mode.BLUE, Mode.GREEN, CaptureRoute.DIRECT, backlog));
        assertEquals(List.of(), refusals(Mode.DRAINING_TO_BLUE, captures).stream().filter(b -> b.code() != StatusCode.TRANSITION_NOT_ALLOWED).toList());
    }

    // R-PRX-80, R-PRX-12
    @Test
    void refusesACutoverForASpillFaultBeforeTheSpilledBacklog() {
        var captures = Map.of(ClusterName.BLUE, observed(ClusterName.BLUE, CaptureRoute.PROXY, OutboxSummary.EMPTY),
                ClusterName.GREEN, observed(ClusterName.GREEN, CaptureRoute.PROXY, OutboxSummary.EMPTY));
        TargetStats faulted = stats(new TargetStats.SpillFault("java.io.IOException: bad", Instant.EPOCH, 3), 3);
        assertEquals(StatusCode.SPILL_FAULT, CutoverCheck.spillRefusal(faulted, false));
        assertEquals(StatusCode.BACKLOG_SPILLED, CutoverCheck.spillRefusal(stats(null, 3), false));
        assertNull(CutoverCheck.spillRefusal(stats(null, 0), false));
        assertEquals(List.of(new Blocker(StatusCode.SPILL_FAULT, ClusterName.GREEN)), CutoverCheck.refusals(Mode.BLUE, Mode.GREEN, c -> true, captures::get, c -> List.of(),
                c -> c == ClusterName.GREEN ? CutoverCheck.spillRefusal(faulted, false) : null, c -> false));
    }

    private static TargetStats stats(TargetStats.SpillFault fault, long spilled) {
        return new TargetStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, OptionalLong.empty(), Optional.empty(), 0, 0, 0, 0, spilled, fault != null, false, fault, 0, 0, 0, Map.of(), null);
    }
}
