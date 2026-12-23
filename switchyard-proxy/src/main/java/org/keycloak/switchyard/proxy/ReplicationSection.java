// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.keycloak.switchyard.proxy.ManagementRoutes.escape;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;

/**
 * The status page's view of the replication route, the peers, the outboxes and the observed direct attempts (R-STA-30 … R-STA-34).
 * It names no node, peer URL, secret or entry, only counts and states, so the page shows it without the secret while that is allowed (R-STA-32);
 * every state that is not known says so instead of showing zero.
 */
final class ReplicationSection {

    /** What the page needs of one cluster. */
    record Cluster(List<NodeReports.Entry> nodes, List<CacheClusterSummary> summary, OutboxStatus outbox, NodeReports.DirectTotals direct,
            NodeReports.Progress progress) {
    }

    private static final List<String> PEER_STATES = List.of("yes", "no", "not configured", "unknown");

    private ReplicationSection() {
    }

    static String html(CaptureRoute chosen, Map<ClusterName, Cluster> clusters, long nowMillis) {
        var page = new StringBuilder();
        page.append("<section id=\"replication\">\n<h2>Replication</h2>\n<p>Chosen route: <strong>").append(escape(tag(chosen))).append("</strong></p>\n");
        page.append("<div class=\"scroll\"><table><caption>Route, peers and outbox of each cluster</caption><tr><th>Cluster</th><th>Route of its nodes</th><th>Its nodes reach the other cluster</th><th>Pending outbox entries</th>"
                + "<th>Dead letters</th><th>Oldest outbox entry</th><th>Outstanding work</th></tr>\n");
        for (var entry : clusters.entrySet()) {
            Cluster cluster = entry.getValue();
            var outbox = outboxCells(cluster.outbox(), nowMillis);
            page.append("<tr><td>").append(escape(entry.getKey().name()))
                    .append("</td><td>").append(routes(cluster))
                    .append("</td><td>").append(peers(cluster))
                    .append("</td><td>").append(outbox.get(0))
                    .append("</td><td>").append(outbox.get(1))
                    .append("</td><td>").append(outbox.get(2))
                    .append("</td><td>").append(progress(cluster))
                    .append("</td></tr>\n");
        }
        page.append("</table></div>\n");
        page.append("<p>The outbox holds the changes that a node could not send; they are separate from the pending batches in the controller's queue."
                + " An outbox that is unavailable has not reported yet or does not answer, and is not known to be empty."
                + " Outstanding work shrinks when the other cluster confirms more changes per second than the nodes record, and grows when they record more;"
                + " it stays steady when both rates differ by no more than 5%. Retries and removed entries do not count.</p>\n");
        page.append("<h3>Direct send attempts observed</h3>\n");
        page.append("<div class=\"scroll\"><table><caption>Direct send attempts by the nodes, as the controller accumulated them from their reports</caption><tr><th>Source cluster</th><th>Origin</th><th>Acknowledged</th><th>Rejected</th><th>Timeout</th><th>Failure</th><th>Totals</th></tr>\n");
        for (var entry : clusters.entrySet()) {
            var totals = entry.getValue().direct();
            boolean first = true;
            for (DirectSendCounts.Origin origin : DirectSendCounts.Origin.values()) {
                page.append("<tr><td>").append(escape(entry.getKey().name())).append("</td><td>").append(origin.tag().replace('_', ' '));
                for (DirectSendCounts.Outcome outcome : DirectSendCounts.Outcome.values()) {
                    page.append("</td><td>").append(attempts(totals, origin, outcome));
                }
                page.append("</td><td>").append(first ? totalsNote(totals) : "").append("</td></tr>\n");
                first = false;
            }
        }
        page.append("</table></div>\n");
        page.append("<p>These totals come from the reports of the nodes: they miss attempts before a node's first report and after its last one,"
                + " retries count again, a timeout does not say whether the peer applied the batch, and the totals start again at zero when the controller restarts.</p>\n</section>\n");
        return page.toString();
    }

    private static String tag(CaptureRoute route) {
        return route == null ? "unknown" : route.wireValue();
    }

    private static List<NodeReports.Entry> live(Cluster cluster) {
        return cluster.nodes().stream().filter(e -> !e.silent()).toList();
    }

    /** What a cluster's reports leave out: no report at all, a node that stopped reporting, or one that a cache cluster expects but never reported. */
    static List<String> gaps(Cluster cluster) {
        var gaps = new ArrayList<String>();
        if (cluster.nodes().isEmpty()) {
            gaps.add("no node has reported");
        }
        if (cluster.nodes().stream().anyMatch(NodeReports.Entry::silent)) {
            gaps.add("a node stopped reporting");
        }
        var reporting = new TreeSet<String>();
        cluster.nodes().forEach(e -> reporting.add(e.report().nodeName()));
        if (cluster.summary().stream().anyMatch(s -> s.notReporting().stream().anyMatch(n -> !reporting.contains(n)))) {
            gaps.add("a node has not reported");
        }
        return gaps;
    }

    private static String incompleteSuffix(Cluster cluster) {
        var gaps = gaps(cluster);
        return gaps.isEmpty() ? "" : "<br>incomplete: " + escape(String.join(", ", gaps));
    }

    private static String routes(Cluster cluster) {
        var count = new TreeMap<String, Integer>();
        live(cluster).forEach(e -> count.merge(tag(e.report().route()), 1, Integer::sum));
        return states(count, List.copyOf(count.keySet())) + incompleteSuffix(cluster);
    }

    private static String peers(Cluster cluster) {
        var count = new TreeMap<String, Integer>();
        for (NodeReports.Entry e : live(cluster)) {
            var report = e.report();
            String state = !report.peerConfigured() ? "not configured" : report.peerReachable() == null ? "unknown" : report.peerReachable() ? "yes" : "no";
            count.merge(state, 1, Integer::sum);
        }
        return states(count, PEER_STATES) + incompleteSuffix(cluster);
    }

    /** One state for all live nodes, or the states beside the number of nodes in each; no live report is unknown. */
    private static String states(Map<String, Integer> count, List<String> order) {
        if (count.isEmpty()) {
            return "unknown";
        }
        if (count.size() == 1) {
            return escape(count.keySet().iterator().next());
        }
        var parts = new ArrayList<String>();
        for (String state : order) {
            if (count.containsKey(state)) {
                parts.add(count.get(state) + " " + state);
            }
        }
        return "mixed: " + escape(String.join(", ", parts));
    }

    static List<String> outboxCells(OutboxStatus outbox, long nowMillis) {
        OutboxSummary counts = outbox.counts();
        return switch (outbox.state()) {
            case UNAVAILABLE -> List.of("unavailable", "unavailable", "unavailable");
            case REPORTED -> List.of(pending(counts), deadLetters(counts), oldest(counts, nowMillis));
            case STALE -> counts.isEmpty() ? List.of("unavailable", "unavailable", "unavailable")
                    : List.of("unavailable, last reported " + pending(counts), "unavailable, last reported " + deadLetters(counts),
                            "unavailable, last reported " + oldest(counts, nowMillis));
        };
    }

    // R-STA-43: the cluster counts only up to one more than the backlog limit, so a capped count is a lower bound
    private static String pending(OutboxSummary counts) {
        return (counts.outstandingCapped() ? "at least " : "") + counts.pending();
    }

    private static String deadLetters(OutboxSummary counts) {
        return (counts.deadLettersCapped() ? "at least " : "") + counts.deadLetters();
    }

    private static String oldest(OutboxSummary counts, long nowMillis) {
        if (counts.isEmpty()) {
            return "none";
        }
        return counts.oldestCreatedAt() == null ? "unknown" : Math.max(0, nowMillis - counts.oldestCreatedAt()) / 1000 + " s";
    }

    // R-STA-45: a trend that cannot be observed is unknown, never zero progress
    static String progress(Cluster cluster) {
        NodeReports.Progress progress = cluster.progress();
        if (progress.trend() == NodeReports.Trend.UNKNOWN) {
            var reasons = new ArrayList<String>();
            for (NodeReports.Unobserved reason : progress.unknown()) {
                reasons.add(switch (reason) {
                    case NO_REPORTS -> "no node has reported";
                    case SILENT_NODES -> "a node stopped reporting";
                    case MISSING_NODES -> "a node has not reported";
                    case UNSUPPORTED_NODES -> "a node does not count its changes";
                    case RESTARTED -> "a node restarted or recording started again";
                    case GAP -> "a node missed reports";
                    case FEW_SAMPLES -> "too few reports yet";
                });
            }
            return "unknown: " + escape(String.join(", ", reasons));
        }
        var text = new StringBuilder(progress.trend().name().toLowerCase(Locale.ROOT))
                .append(": ").append(rate(progress.committedPerSecond())).append(" recorded and ").append(rate(progress.confirmedPerSecond()))
                .append(" confirmed per second over the last ").append(progress.intervalMillis() / 1000).append(" s");
        OutboxSummary counts = cluster.outbox().counts();
        if (cluster.outbox().state() == OutboxStatus.State.REPORTED && progress.noConfirmations(counts.pending())) {
            text.append(", <strong>no confirmations</strong>");
        }
        return text.toString();
    }

    private static String rate(Double perSecond) {
        return String.format(Locale.ROOT, "%.1f", perSecond);
    }

    private static long attempts(NodeReports.DirectTotals totals, DirectSendCounts.Origin origin, DirectSendCounts.Outcome outcome) {
        return totals.counts().stream().filter(c -> c.origin() == origin && c.outcome() == outcome).mapToLong(DirectSendCounts.Count::attempts).sum();
    }

    private static String totalsNote(NodeReports.DirectTotals totals) {
        if (totals.complete()) {
            return "as reported";
        }
        var reasons = new ArrayList<String>();
        for (NodeReports.Incomplete reason : totals.incomplete()) {
            reasons.add(switch (reason) {
                case NO_REPORTS -> "no node has reported";
                case SILENT_NODES -> "a node stopped reporting";
                case MISSING_NODES -> "a node has not reported";
                case UNSUPPORTED_NODES -> "a node does not count direct attempts";
                case CHECKPOINT_LIMIT -> "the proxy no longer tracks new nodes";
            });
        }
        return "incomplete: " + escape(String.join(", ", reasons));
    }
}
