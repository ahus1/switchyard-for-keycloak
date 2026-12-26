// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.OutboxStatus.State;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;

class ReplicationSectionTest {

    private static NodeReports.Entry node(String name, CaptureRoute route, boolean configured, Boolean reachable, boolean silent) {
        var report = new NodeReport(ClusterName.BLUE, name, CaptureState.RECORDING, route, configured, reachable, null, 10_000, null, null, List.of(),
                new NodeReport.Facts("1.0.0", "26.7.0", "key", 300L, Map.of(), List.of()), 1);
        return new NodeReports.Entry(report, Instant.now(), 5, silent);
    }

    private static ReplicationSection.Cluster cluster(List<NodeReports.Entry> nodes, OutboxStatus outbox) {
        return new ReplicationSection.Cluster(nodes, List.of(), outbox, UNOBSERVED);
    }

    private static String render(ReplicationSection.Cluster blue) {
        var clusters = new EnumMap<ClusterName, ReplicationSection.Cluster>(ClusterName.class);
        clusters.put(ClusterName.BLUE, blue);
        return ReplicationSection.html(CaptureRoute.DIRECT, clusters, 100_000);
    }

    private static String row(String html, String header) {
        int start = html.indexOf("<tr><td>BLUE</td>", html.indexOf(header));
        return html.substring(start, html.indexOf("</tr>", start));
    }

    private static final NodeReports.Progress UNOBSERVED = NodeReports.Progress.unknown(List.of(NodeReports.Unobserved.NO_REPORTS));
    private static final OutboxStatus UNAVAILABLE = new OutboxStatus(State.UNAVAILABLE, null);

    // R-STA-30
    @Test
    void differingNodesShowTheirStatesInsteadOfOneThatIsTrueOfAll() {
        String html = render(cluster(List.of(node("secret-a", CaptureRoute.DIRECT, true, true, false), node("secret-b", CaptureRoute.PROXY, false, null, false),
                node("secret-c", CaptureRoute.DIRECT, true, false, false)), UNAVAILABLE));
        String row = row(html, "<th>Route of its nodes</th>");
        assertTrue(row.contains("<td>mixed: 2 direct, 1 proxy</td>"), row);
        assertTrue(row.contains("<td>mixed: 1 yes, 1 no, 1 not configured</td>"), row);
        assertTrue(html.contains("Chosen route: <strong>direct</strong>"), html);
        assertFalse(html.contains("secret-"), "no node ID");
    }

    @Test
    void oneStateForAllNodesIsShownOnce() {
        String row = row(render(cluster(List.of(node("a", CaptureRoute.PROXY, true, true, false), node("b", CaptureRoute.PROXY, true, true, false)), UNAVAILABLE)),
                "<th>Route of its nodes</th>");
        assertTrue(row.contains("<td>proxy</td><td>yes</td>"), row);
        assertFalse(row.contains("incomplete"), row);
    }

    // R-STA-30
    @Test
    void silentAndMissingNodesAndNoReportsMarkTheStateIncompleteAndNeverCountAStaleNode() {
        String silent = row(render(cluster(List.of(node("a", CaptureRoute.DIRECT, true, true, false), node("b", CaptureRoute.PROXY, true, false, true)), UNAVAILABLE)),
                "<th>Route of its nodes</th>");
        assertTrue(silent.contains("<td>direct<br>incomplete: a node stopped reporting</td><td>yes<br>incomplete: a node stopped reporting</td>"), silent);

        String allSilent = row(render(cluster(List.of(node("b", CaptureRoute.DIRECT, true, true, true)), UNAVAILABLE)), "<th>Route of its nodes</th>");
        assertTrue(allSilent.contains("<td>unknown<br>incomplete: a node stopped reporting</td>"), allSilent);

        String none = row(render(cluster(List.of(), UNAVAILABLE)), "<th>Route of its nodes</th>");
        assertTrue(none.contains("<td>unknown<br>incomplete: no node has reported</td><td>unknown<br>incomplete: no node has reported</td>"), none);

        var missing = new ReplicationSection.Cluster(List.of(node("a", CaptureRoute.DIRECT, true, null, false)),
                List.of(new CacheClusterSummary("kc", 2, 1, false, true, List.of(), List.of("secret-never-reported"), List.of())), UNAVAILABLE, UNOBSERVED);
        String html = render(missing);
        assertTrue(row(html, "<th>Route of its nodes</th>").contains("direct<br>incomplete: a node has not reported</td><td>unknown<br>incomplete: a node has not reported"), html);
        assertFalse(html.contains("secret-never-reported"), html);
    }

    // R-STA-31, R-STA-33
    @Test
    void anEmptyUnavailableUnsupportedAndStaleOutboxLookDifferent() {
        String[] header = {"<th>Pending outbox entries</th>"};
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, OutboxSummary.EMPTY))), header[0]).contains("<td>0</td><td>0</td><td>none</td>"));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, new OutboxSummary(2, 1, 95_000L)))), header[0]).contains("<td>2</td><td>1</td><td>5 s</td>"));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, new OutboxSummary(2, 0, null)))), header[0]).contains("<td>2</td><td>0</td><td>unknown</td>"));
        assertTrue(row(render(cluster(List.of(), UNAVAILABLE)), header[0]).contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"));
        String stale = row(render(cluster(List.of(), new OutboxStatus(State.STALE, new OutboxSummary(2, 1, 95_000L)))), header[0]);
        assertTrue(stale.contains("<td>unavailable, last reported 2</td><td>unavailable, last reported 1</td><td>unavailable, last reported 5 s</td>"), stale);
        String staleEmpty = row(render(cluster(List.of(), new OutboxStatus(State.STALE, OutboxSummary.EMPTY))), header[0]);
        assertTrue(staleEmpty.contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"), "a stale zero is not a current zero: " + staleEmpty);
    }

    // R-STA-49
    @Test
    void theParkedGroupsReceiptsAndListedAttemptsShowTheirCountsAndTheOldestAge() {
        String header = "<th>Parked groups</th>";
        assertTrue(render(cluster(List.of(), UNAVAILABLE)).contains(header));
        assertTrue(row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, OutboxSummary.EMPTY))), header).contains("<td>0</td><td>0 receipts, 0 listed attempts</td>"));
        var held = new OutboxSummary(2, 0, 95_000L, 95_000L, 3L, new OutboxSummary.Crossings(2, 90_000L, 4, 1));
        String reported = row(render(cluster(List.of(), new OutboxStatus(State.REPORTED, held))), header);
        assertTrue(reported.contains("<td>2, oldest 10 s</td><td>at least 4 receipts, 1 listed attempts</td>"), reported);
        assertTrue(row(render(cluster(List.of(), UNAVAILABLE)), header).contains("<td>unavailable</td><td>unavailable</td><td>"));
        String stale = row(render(cluster(List.of(), new OutboxStatus(State.STALE, held))), header);
        assertTrue(stale.contains("<td>unavailable, last reported 2, oldest 10 s</td><td>unavailable, last reported at least 4 receipts, 1 listed attempts</td>"), stale);
        String staleEmpty = row(render(cluster(List.of(), new OutboxStatus(State.STALE, OutboxSummary.EMPTY))), header);
        assertTrue(staleEmpty.contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td><td>unavailable</td><td>unavailable</td>"), staleEmpty);
    }

    // R-STA-45
    @Test
    void theOutstandingWorkShowsItsTrendRatesAndWhyItIsUnknown() {
        var outstanding = new OutboxStatus(State.REPORTED, new OutboxSummary(3, 0, 95_000L));
        var shrinking = new NodeReports.Progress(NodeReports.Trend.SHRINKING, 1.25, 2.5, 30_000L, 37L, 75L, List.of());
        String row = row(render(new ReplicationSection.Cluster(List.of(), List.of(), outstanding, shrinking)),
                "<th>Outstanding work</th>");
        assertTrue(row.contains("<td>shrinking: 1.3 recorded and 2.5 confirmed per second over the last 30 s</td>"), row);

        var stuck = new NodeReports.Progress(NodeReports.Trend.GROWING, 1.0, 0.0, 30_000L, 30L, 0L, List.of());
        row = row(render(new ReplicationSection.Cluster(List.of(), List.of(), outstanding, stuck)),
                "<th>Outstanding work</th>");
        assertTrue(row.contains("<strong>no confirmations</strong>"), row);

        var unknown = NodeReports.Progress.unknown(List.of(NodeReports.Unobserved.RESTARTED, NodeReports.Unobserved.FEW_SAMPLES));
        row = row(render(new ReplicationSection.Cluster(List.of(), List.of(), outstanding, unknown)),
                "<th>Outstanding work</th>");
        assertTrue(row.contains("<td>unknown: a node restarted or recording started again, too few reports yet</td>"), row);
        assertFalse(row.contains("0.0"), "unknown is not zero progress: " + row);
    }
}
