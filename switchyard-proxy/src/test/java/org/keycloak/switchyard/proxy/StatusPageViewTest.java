// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.StatusPage.View;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.CloneBarrier;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.TargetStats;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.ControllerStatus;

/** The two views of the status page, rendered from a model, without an application. */
class StatusPageViewTest {

    private static final NodeReports.Progress UNOBSERVED = NodeReports.Progress.unknown(List.of(NodeReports.Unobserved.NO_REPORTS));
    private static final Instant NOW = Instant.parse("2026-03-01T12:00:00Z");

    private static TargetStats stats(long pending, long failedOpen, boolean spillFault) {
        return new TargetStats(pending, 0, 5, 9, 0, failedOpen, 7, 0, 0, 0, OptionalLong.empty(), Optional.empty(), 0, 0, 0, 0, 0, false, false,
                spillFault ? new TargetStats.SpillFault("java.io.IOException: bad", NOW, 2) : null, 0, 0, 0,
                Map.of(), null);
    }

    private static StatusPage.Cluster cluster(ClusterName name, TargetStats stats, OutboxStatus outbox, ManagementRoutes.Verdict verdict) {
        return new StatusPage.Cluster(name, "http://secret-url-" + name + ":8080", true, "RECORDING", stats, verdict, List.of(), false,
                new ReplicationSection.Cluster(List.of(), List.of(), outbox, new NodeReports.DirectTotals(List.of(), List.of()), UNOBSERVED));
    }

    private static final OutboxStatus EMPTY = new OutboxStatus(OutboxStatus.State.REPORTED, new OutboxSummary(0, 0, null));

    private static StatusPage.Model model(ControllerStatus.View controller, Preflight.Result preflight, List<Advice.Step> advice, StatusPage.Cluster... clusters) {
        return new StatusPage.Model(Mode.BLUE, CaptureState.RECORDING, CaptureRoute.PROXY, null, controller, ManagementRoutes.Level.OK, List.of(clusters), advice, null, null,
                preflight, NOW, Map.of(ClusterName.BLUE, 0L, ClusterName.GREEN, 0L));
    }

    private static StatusPage.Model next(Advice.NextSwitch next, CloneBarrier.Readiness clone, List<Advice.Step> advice) {
        var ok = new ManagementRoutes.Verdict(ManagementRoutes.Level.OK);
        return new StatusPage.Model(Mode.GREEN, CaptureState.RECORDING, CaptureRoute.PROXY, null, null, ManagementRoutes.Level.OK,
                List.of(cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, ok), cluster(ClusterName.GREEN, stats(0, 0, false), EMPTY, ok)), advice, next, clone,
                null, NOW, Map.of(ClusterName.BLUE, 0L, ClusterName.GREEN, 0L));
    }

    // R-STA-44, R-STA-46
    @Test
    void theOverviewLeadsWithTheServingClusterAndWhetherTheNextSwitchCanBeRequested() {
        String ready = StatusPage.html(View.OVERVIEW, true, next(new Advice.NextSwitch(Advice.SwitchKind.ROLLBACK, ClusterName.GREEN, ClusterName.BLUE,
                Advice.Readiness.READY, List.of()), null, List.of()));
        assertTrue(ready.contains("<strong>GREEN serves users. Rollback to BLUE: ready to request.</strong> The request checks again before it switches."
                + " <a href=\"/?view=diagnostics&amp;refresh=off#replication\">Evidence</a>"), ready);

        String blocked = StatusPage.html(View.OVERVIEW, false, next(new Advice.NextSwitch(Advice.SwitchKind.ROLLBACK, ClusterName.GREEN, ClusterName.BLUE,
                Advice.Readiness.BLOCKED, List.of(new Blocker(StatusCode.OUTBOX_DEAD_LETTERS, ClusterName.GREEN))), null, List.of()));
        assertTrue(blocked.contains("Rollback to BLUE: blocked.</strong> The outbox of GREEN has dead letters, entries that failed for good."), blocked);
        assertFalse(blocked.contains("checks again"), blocked);

        String catchingUp = StatusPage.html(View.OVERVIEW, false, next(new Advice.NextSwitch(Advice.SwitchKind.CUTOVER, ClusterName.GREEN, ClusterName.BLUE,
                Advice.Readiness.CATCHING_UP, List.of(new Blocker(StatusCode.BACKLOG_TOO_LARGE, ClusterName.GREEN))), null, List.of()));
        assertTrue(catchingUp.contains("Switch to BLUE: catching up.</strong> The outbox of GREEN holds more entries than switchyard.drain.max-backlog."), catchingUp);

        String unknown = StatusPage.html(View.OVERVIEW, false, next(new Advice.NextSwitch(Advice.SwitchKind.ROLLBACK, ClusterName.GREEN, ClusterName.BLUE,
                Advice.Readiness.UNKNOWN, List.of()), null, List.of()));
        assertTrue(unknown.contains("Rollback to BLUE: unknown.</strong> The outbox of a cluster has not been reported recently"), unknown);

        String draining = StatusPage.html(View.OVERVIEW, false, next(new Advice.NextSwitch(Advice.SwitchKind.CUTOVER, ClusterName.BLUE, ClusterName.GREEN,
                Advice.Readiness.IN_PROGRESS, List.of()), null, List.of()));
        assertTrue(draining.contains("<strong>Switch from BLUE to GREEN in progress.</strong>"), draining);
        assertFalse(draining.contains("serves users"), draining);
    }

    // R-STA-42, R-STA-13
    @Test
    void theCloneProgressShowsCountsAndPhaseButNoMemberOrCacheClusterName() {
        var clone = List.of(new Advice.Step(StatusCode.CLONE_DATABASE, ClusterName.BLUE, null, List.of(new Blocker(StatusCode.CLONE_NOT_READY, ClusterName.BLUE)), null));
        var blocked = new Advice.NextSwitch(Advice.SwitchKind.CUTOVER, ClusterName.BLUE, ClusterName.GREEN, Advice.Readiness.BLOCKED,
                List.of(new Blocker(StatusCode.CLUSTER_NOT_READY, ClusterName.GREEN)));
        var members = new CloneBarrier.Readiness(CloneBarrier.Phase.WAITING_FOR_MEMBERS, 2, 3, List.of("member blue-1 does not report", "cache cluster ISPN-secret"),
                false, null, null, null);
        String page = StatusPage.html(View.OVERVIEW, false, next(blocked, members, clone));
        assertTrue(page.contains("Clone: 2 of 3 nodes of BLUE confirm that they record."), page);
        assertFalse(page.contains("blue-1"), page);
        assertFalse(page.contains("ISPN-secret"), page);

        var unknown = new CloneBarrier.Readiness(CloneBarrier.Phase.WAITING_FOR_MEMBERS, 1, null, List.of("member blue-1"), false, null, null, null);
        assertTrue(StatusPage.html(View.OVERVIEW, false, next(blocked, unknown, clone)).contains("the membership of BLUE is unknown"));
        var noView = new CloneBarrier.Readiness(CloneBarrier.Phase.WAITING_FOR_NO_VIEW_INTERVAL, 2, 2, List.of(), true, null, null, null);
        assertTrue(StatusPage.html(View.OVERVIEW, false, next(blocked, noView, clone)).contains("waits one capture refresh interval after the wake"));
        var database = new CloneBarrier.Readiness(CloneBarrier.Phase.WAITING_FOR_DATABASE, 2, 2, List.of(), false, null, 4_000L, 90_000L);
        assertTrue(StatusPage.html(View.OVERVIEW, false, next(blocked, database, clone)).contains("from before the wake to end; the oldest is 90 s old"));
        assertFalse(StatusPage.html(View.OVERVIEW, false, next(blocked, members, List.of())).contains("Clone:"));
    }

    private static StatusPage.Model healthy() {
        return model(null, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)),
                cluster(ClusterName.GREEN, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
    }

    @Test
    void anUnknownViewIsTheOverviewAndIsNeverReflected() {
        assertEquals(View.OVERVIEW, StatusPage.view(null));
        assertEquals(View.OVERVIEW, StatusPage.view("<script>alert(1)</script>"));
        assertEquals(View.OVERVIEW, StatusPage.view("Diagnostics"));
        assertEquals(View.DIAGNOSTICS, StatusPage.view("diagnostics"));
    }

    @Test
    void theViewAndTheRefreshStayInTheLinksOfBothViews() {
        String overview = StatusPage.html(View.OVERVIEW, false, healthy());
        assertTrue(overview.contains("<a href=\"/\" aria-current=\"page\">Overview</a><a href=\"/?view=diagnostics\">Diagnostics</a>"), overview);
        assertTrue(overview.contains("<a href=\"/?refresh=off\">Turn refresh off</a>"), overview);
        assertTrue(overview.contains("http-equiv=\"refresh\""));

        String pausedOverview = StatusPage.html(View.OVERVIEW, true, healthy());
        assertTrue(pausedOverview.contains("<a href=\"/?refresh=off\" aria-current=\"page\">Overview</a><a href=\"/?view=diagnostics&amp;refresh=off\">Diagnostics</a>"), pausedOverview);
        assertTrue(pausedOverview.contains("<a href=\"/\">Turn refresh on</a>"), pausedOverview);
        assertFalse(pausedOverview.contains("http-equiv"));

        String diagnostics = StatusPage.html(View.DIAGNOSTICS, false, healthy());
        assertTrue(diagnostics.contains("<a href=\"/\">Overview</a><a href=\"/?view=diagnostics\" aria-current=\"page\">Diagnostics</a>"), diagnostics);
        assertTrue(diagnostics.contains("<a href=\"/?view=diagnostics&amp;refresh=off\">Turn refresh off</a>"), diagnostics);

        String pausedDiagnostics = StatusPage.html(View.DIAGNOSTICS, true, healthy());
        assertTrue(pausedDiagnostics.contains("<a href=\"/?refresh=off\">Overview</a><a href=\"/?view=diagnostics&amp;refresh=off\" aria-current=\"page\">Diagnostics</a>"),
                pausedDiagnostics);
        assertTrue(pausedDiagnostics.contains("<a href=\"/?view=diagnostics\">Turn refresh on</a>"), pausedDiagnostics);
    }

    @Test
    void theOverviewIsCompactAndTheDiagnosticsKeepTheDetail() {
        var steps = List.of(new Advice.Step(StatusCode.SWITCH, ClusterName.GREEN, Advice.STATUS_COMMAND, List.of(new Blocker(StatusCode.CLUSTER_NOT_READY, ClusterName.GREEN)), null),
                new Advice.Step(StatusCode.SLEEP, null, Advice.PREFLIGHT_COMMAND, List.of(), null));
        var model = model(null, null, steps, cluster(ClusterName.BLUE, stats(3, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)),
                cluster(ClusterName.GREEN, stats(0, 0, false), new OutboxStatus(OutboxStatus.State.UNAVAILABLE, null), new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.indexOf("Switchyard for Keycloak") < overview.indexOf("Switchyard on GitHub") && overview.contains("<h1>Switchyard for Keycloak</h1>"), overview);
        assertTrue(overview.contains("<title>Switchyard</title>") && overview.contains("Not yet: GREEN is not ready"), overview);
        assertTrue(overview.contains("<strong>Next step:</strong> When you no longer need the rollback"), "the first step that can be done leads: " + overview);
        assertTrue(overview.contains("unavailable") && overview.contains("0 pending, 0 dead letters"), overview);
        assertFalse(overview.contains("oldest none"), overview);
        assertTrue(overview.contains("Desired state and migration checks, not end-to-end availability"), overview);
        assertEquals(1, overview.split("not end-to-end availability", -1).length - 1, "the disclaimer is said once");
        for (String detail : new String[] {"curl", "secret-url", "<th>Delivered</th>", "Direct send attempts", "Bytes on disk", "<th>URL</th>"}) {
            assertFalse(overview.contains(detail), detail);
        }

        String diagnostics = StatusPage.html(View.DIAGNOSTICS, false, model);
        for (String detail : new String[] {"curl -sS", "secret-url-BLUE", "<th>Delivered</th>", "<th>Pending batches</th>", "Direct send attempts", "Bytes on disk",
                "Switch to GREEN.", "When you no longer need the rollback", "since the controller started"}) {
            assertTrue(diagnostics.contains(detail), detail);
        }
        assertEquals(3, diagnostics.split("<pre>", -1).length - 1, "every command of the advice stays, and the preflight command while none ran");
        assertFalse(diagnostics.contains("<details"));
    }

    @Test
    void aNonemptyOutboxStillShowsItsOldestEntry() {
        var pending = new OutboxStatus(OutboxStatus.State.REPORTED, new OutboxSummary(1, 0, NOW.minusSeconds(30).toEpochMilli()));
        var dead = new OutboxStatus(OutboxStatus.State.REPORTED, new OutboxSummary(0, 1, null));
        var model = model(null, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), pending, new ManagementRoutes.Verdict(ManagementRoutes.Level.Attention)),
                cluster(ClusterName.GREEN, stats(0, 0, false), dead, new ManagementRoutes.Verdict(ManagementRoutes.Level.Problem)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("1 pending, 0 dead letters, oldest 30 s"), overview);
        assertTrue(overview.contains("0 pending, 1 dead letters, oldest unknown"), overview);
    }

    @Test
    void aSpillFaultDeadLettersAndFailedBatchesAreOnTheOverview() {
        var dead = new OutboxStatus(OutboxStatus.State.STALE, new OutboxSummary(2, 4, null));
        var model = model(null, null, List.of(), cluster(ClusterName.BLUE, stats(0, 3, false), dead, new ManagementRoutes.Verdict(ManagementRoutes.Level.Problem, List.of(), "x")),
                cluster(ClusterName.GREEN, stats(0, 0, true), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("GREEN: its spill cannot be read, so the controller delivers nothing to it: inspect the controller&#39;s log"), overview);
        assertFalse(overview.contains("clone the database of"), overview);
        assertTrue(overview.contains("BLUE: 3 batches could not be applied"), overview);
        assertTrue(overview.contains("BLUE: 4 dead letters in the outbox (last reported; the cluster does not answer now)"), overview);
        assertTrue(overview.contains("unavailable, last reported 2 pending, 4 dead letters"), overview);
        assertFalse(overview.contains("Nothing needs attention"));
        assertTrue(overview.indexOf("Problems and attention") < overview.indexOf("<h2>Clusters</h2>"));
        String diagnostics = StatusPage.html(View.DIAGNOSTICS, false, model);
        assertTrue(diagnostics.contains("GREEN: its spill cannot be read") && diagnostics.contains("BLUE: 4 dead letters in the outbox"), diagnostics);
        assertTrue(diagnostics.contains("<h3>Desired mode</h3>") && diagnostics.contains("<h3>Desired capture</h3>") && diagnostics.contains("<h3>Migration status</h3>"), diagnostics);
        assertFalse(diagnostics.contains("Next step"), "the next step stays on the overview");
    }

    @Test
    void cumulativeCountersAreNotCurrentIncidents() {
        var model = model(null, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)),
                cluster(ClusterName.GREEN, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
                assertFalse(overview.contains("id=\"attention\""), "failed 9 and rejected 7 are history: " + overview);
        assertFalse(overview.contains("could not be applied"));
    }

    private static ControllerStatus.Proxy proxy(String id, ControllerStatus.Connection connection, Long applied, ControllerStatus.Counters counters) {
        return new ControllerStatus.Proxy(id, "secret-incarnation", 1, ControllerState.MemberState.ACTIVE, connection, applied, null, List.of(), counters);
    }

    @Test
    void theProxySummaryWarnsOfMissingAndUnacknowledgedStateWithoutNamingAProxy() {
        var unavailable = new ControllerStatus.Counters(ControllerStatus.Availability.UNAVAILABLE, null, null, null, null, null, null);
        var stale = new ControllerStatus.Counters(ControllerStatus.Availability.STALE, 5_000L, NOW, Map.of(), Map.of(), null, Map.of("POST /x", 3L));
        var view = new ControllerStatus.View(5, ControllerStatus.Freeze.FREEZING, null, null, new ControllerStatus.Return(5, NOW, "op", List.of("secret-proxy-b")), 1,
                List.of("secret-proxy-a"), List.of(ControllerStatus.Warning.FREEZE_RELEASE_UNACKNOWLEDGED, ControllerStatus.Warning.RETURN_UNACKNOWLEDGED,
                        ControllerStatus.Warning.PROXY_LOST_CONTACT),
                new ControllerStatus.Sampling(0, 1, 1),
                List.of(proxy("secret-proxy-a", ControllerStatus.Connection.CONNECTED, null, unavailable),
                        proxy("secret-proxy-b", ControllerStatus.Connection.LOST_CONTACT, 4L, stale)), 60_000);
        var model = model(view, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)),
                cluster(ClusterName.GREEN, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        for (View which : View.values()) {
            String page = StatusPage.html(which, false, model);
            assertFalse(page.contains("secret-proxy") || page.contains("secret-incarnation"), page);
            assertTrue(page.contains("Write freeze: <strong>freezing</strong>"), page);
            assertTrue(page.contains("0 of 2 acknowledged"), page);
        }
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("2 of 2 active proxies have not acknowledged the desired state (1 behind, 1 not since the controller started)"), overview);
        assertTrue(overview.contains("With the notices below: <strong class=\"Attention\">Attention</strong>"), "an OK migration status is not the headline while a notice stands: " + overview);
        assertTrue(StatusPage.html(View.DIAGNOSTICS, false, model).contains("1 proxies have not confirmed the release of the freeze"));
        assertTrue(overview.contains("1 proxies have not confirmed the release of the freeze"), overview);
        assertTrue(overview.contains("1 proxies have not applied the return from the drain"), overview);
        assertTrue(overview.contains("1 active proxies lost contact"), overview);
        assertTrue(overview.contains("1 proxies have not reported and 1 show the counts they last reported"), overview);
        assertTrue(overview.contains("Historical observation: the proxies that reported counted 3 unknown writes since each of them started"), overview);
        assertTrue(overview.contains("1 behind, 1 not since the controller started"), overview);
    }

    @Test
    void healthyProxyDetailsDoNotClutterTheOverview() {
        var counts = new ControllerStatus.Counters(ControllerStatus.Availability.CURRENT, 0L, NOW, Map.of(), Map.of(), null, Map.of());
        var view = new ControllerStatus.View(5, ControllerStatus.Freeze.FROZEN, null, null, null, 0, List.of(), List.of(),
                new ControllerStatus.Sampling(1, 0, 0), List.of(proxy("secret-proxy", ControllerStatus.Connection.CONNECTED, 5L, counts)), 60_000);
        var model = model(view, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("<p>Write freeze: <strong>frozen</strong></p><p>Proxies: <strong>1 up to date</strong></p>"), overview);
        assertFalse(overview.contains("current, 0") || overview.contains("Active known proxies") || overview.contains("without contact"), overview);
        String diagnostics = StatusPage.html(View.DIAGNOSTICS, false, model);
        assertTrue(diagnostics.contains("1 acknowledged the desired state") && diagnostics.contains("1 proxies report currently"), diagnostics);
    }

    @Test
    void aProxyBehindAJustPublishedVersionIsApplyingWithoutANoticeAndThePageRefreshesSoon() {
        var counts = new ControllerStatus.Counters(ControllerStatus.Availability.CURRENT, 0L, NOW, Map.of(), Map.of(), null, Map.of());
        var proxies = List.of(proxy("secret-proxy-a", ControllerStatus.Connection.CONNECTED, 6L, counts),
                proxy("secret-proxy-b", ControllerStatus.Connection.CONNECTED, 5L, counts));
        var fresh = new ControllerStatus.View(6, ControllerStatus.Freeze.NOT_FROZEN, null, null, null, 0, List.of(), List.of(),
                new ControllerStatus.Sampling(2, 0, 0), proxies, ControllerStatus.APPLYING.toMillis() - 1);
        var model = model(fresh, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("<p>Proxies: <strong>1 up to date, 1 applying the latest change</strong></p>"), overview);
        assertFalse(overview.contains("have not acknowledged"), overview);
        assertTrue(overview.contains("<meta http-equiv=\"refresh\" content=\"1\">"), overview);
        assertTrue(StatusPage.html(View.DIAGNOSTICS, false, model).contains("1 acknowledged the desired state, 1 are applying a change the controller published less than 2 seconds ago, 0 are behind it"));

        var old = new ControllerStatus.View(6, ControllerStatus.Freeze.NOT_FROZEN, null, null, null, 0, List.of(), List.of(),
                new ControllerStatus.Sampling(2, 0, 0), proxies, ControllerStatus.APPLYING.toMillis());
        String later = StatusPage.html(View.OVERVIEW, false, model(old, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY,
                new ManagementRoutes.Verdict(ManagementRoutes.Level.OK))));
        assertTrue(later.contains("<p>Proxies: <strong>1 of 2 acknowledged</strong></p>"), later);
        assertTrue(later.contains("1 of 2 active proxies have not acknowledged the desired state (1 behind, 0 not since the controller started)"), later);
        assertTrue(later.contains("<meta http-equiv=\"refresh\" content=\"10\">"), later);
    }

    @Test
    void aControllerViewWithoutActiveProxiesIsNotConfirmedRouting() {
        var view = new ControllerStatus.View(1, ControllerStatus.Freeze.NOT_FROZEN, null, null, null, 0, List.of(), List.of(), new ControllerStatus.Sampling(0, 0, 0), List.of(), 60_000);
        var model = model(view, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        for (View which : View.values()) {
            String page = StatusPage.html(which, false, model);
            assertTrue(page.contains("No active proxies are known; routing is not confirmed."), page);
            assertFalse(page.contains("Nothing needs attention"));
        }
    }

    @Test
    void aMissingWriteReportIsNeverShownAsNoUnknownWrites() {
        var unavailable = new ControllerStatus.Counters(ControllerStatus.Availability.UNAVAILABLE, null, null, null, null, null, null);
        var view = new ControllerStatus.View(1, ControllerStatus.Freeze.NOT_FROZEN, null, null, null, 0, List.of(), List.of(), new ControllerStatus.Sampling(0, 0, 1),
                List.of(proxy("p", ControllerStatus.Connection.CONNECTED, 1L, unavailable)), 60_000);
        var model = model(view, null, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("1 proxies have not reported"), overview);
        assertFalse(overview.contains("unknown writes"), overview);
    }

    @Test
    void thePreflightOnTheOverviewIsAnEarlierCheckWithItsOwnTime() {
        var result = new Preflight.Result(NOW.minusSeconds(3 * 3600), List.of(new Preflight.Check(StatusCode.VERSION_MISMATCH, Preflight.Status.ERROR, ClusterName.GREEN,
                "detail", "run the same release", null)));
        var model = model(null, result, List.of(), cluster(ClusterName.BLUE, stats(0, 0, false), EMPTY, new ManagementRoutes.Verdict(ManagementRoutes.Level.OK)));
        String overview = StatusPage.html(View.OVERVIEW, false, model);
        assertTrue(overview.contains("<strong>1 check needs attention</strong>. Last checked <time datetime=\"2026-03-01T09:00:00Z\" title=\"2026-03-01T09:00:00Z\">3 h ago</time>"), overview);
        assertTrue(overview.contains("Read at 2026-03-01T12:00:00Z") && overview.contains("1 check needs attention"), overview);
        assertFalse(overview.contains("run the same release") || overview.contains("curl"), "the findings and the command are in the diagnostics");
        String diagnostics = StatusPage.html(View.DIAGNOSTICS, false, model);
        assertTrue(diagnostics.contains("Last checked 2026-03-01T09:00:00Z (3 h ago)"), diagnostics);
        assertTrue(diagnostics.contains("VERSION_MISMATCH (GREEN): run the same release") && diagnostics.contains("curl -sS --fail-with-body -X POST"), diagnostics);
    }
}
