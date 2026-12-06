// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;

/**
 * The latest report of each node, in memory (R-CAP-15, D-171).
 * A node whose last report arrived more than two of its refresh intervals ago does not report.
 */
@ApplicationScoped
public class NodeReports {

    private static final Logger LOG = Logger.getLogger(NodeReports.class);

    /**
     * A stored report, when the proxy received it, how long it took the proxy to receive it and whether the node has stopped reporting.
     * The clock check of the preflight reads the first two (R-PRE-3, D-178).
     */
    public record ClockReading(long sentAt, Instant receivedAt, long tookMillis) {
    }

    public record Entry(NodeReport report, Instant receivedAt, long tookMillis, boolean silent, ClockReading previousReport) {
        public Entry(NodeReport report, Instant receivedAt, long tookMillis, boolean silent) {
            this(report, receivedAt, tookMillis, silent, null);
        }
    }

    private record Key(ClusterName cluster, String nodeName) {
    }

    private record Stored(NodeReport report, Instant receivedAt, long tookMillis, ClockReading previousReport) {
    }

    private final Map<Key, Stored> latest = new ConcurrentHashMap<>();
    private final Clock clock;

    @Inject
    public NodeReports(Clock clock) {
        this.clock = clock;
    }

    /** Keeps the report unless the node's stored one was sent later, which a reordered request can cause. */
    public void put(NodeReport report) {
        put(report, 0);
    }

    /** As {@link #put(NodeReport)}, with how long it took the proxy to receive the report. */
    public void put(NodeReport report, long tookMillis) {
        var key = new Key(report.cluster(), report.nodeName());
        Instant receivedAt = clock.instant();
        long took = Math.max(0, tookMillis);
        var stored = new Stored(report, receivedAt, took, null);
        if (latest.putIfAbsent(key, stored) == null) {
            LOG.infof("Node %s of %s reports for the first time", report.nodeName(), report.cluster());
        } else {
            latest.computeIfPresent(key, (k, old) -> report.sentAt() < old.report().sentAt() ? old
                    : new Stored(report, receivedAt, took, new ClockReading(old.report().sentAt(), old.receivedAt(), old.tookMillis())));
            LOG.debugf("Node %s of %s reported", report.nodeName(), report.cluster());
        }
        for (Entry gone : plan(reports(report.cluster())).removed()) {
            // only the report the plan saw, so a report that arrived meanwhile stays
            latest.computeIfPresent(new Key(report.cluster(), gone.report().nodeName()), (k, v) -> v.report() == gone.report() ? null : v);
            LOG.infof("Node %s of %s no longer belongs to its cache cluster, its report is removed", gone.report().nodeName(), report.cluster());
        }
    }

    public List<Entry> reports(ClusterName cluster) {
        Instant now = clock.instant();
        return latest.entrySet().stream()
                .filter(e -> e.getKey().cluster() == cluster)
                .map(e -> {
                    NodeReport report = e.getValue().report();
                    Instant received = e.getValue().receivedAt();
                    boolean silent = received.plusMillis(2 * report.refreshIntervalMillis()).isBefore(now);
                    return new Entry(report, received, e.getValue().tookMillis(), silent, e.getValue().previousReport());
                })
                .sorted(Comparator.comparing(e -> e.report().nodeName()))
                .toList();
    }

    /** The reports of the groups that the status shows and those that {@link #put} removes, by the rules of the status (R-CAP-16, R-STA-26). */
    private record Plan(List<List<Entry>> groups, List<Entry> removed) {
    }

    private static Plan plan(List<Entry> entries) {
        var live = entries.stream().filter(e -> !e.silent()).map(Entry::report).toList();

        var byName = new LinkedHashMap<String, List<Entry>>();
        for (Entry e : entries) {
            String name = e.report().cacheCluster();
            byName.computeIfAbsent(name == null ? "\0" + e.report().nodeName() : "n:" + name, k -> new ArrayList<>()).add(e);
        }

        var groups = new ArrayList<List<Entry>>();
        var removed = new ArrayList<Entry>();
        for (List<Entry> group : byName.values()) {
            String name = group.get(0).report().cacheCluster();
            var liveGroup = group.stream().filter(e -> !e.silent()).map(Entry::report).toList();
            // without a cache cluster, no view names the node, so another live node of the cluster replaces it, such as after a restart under a new name
            if (name == null && liveGroup.isEmpty() && !live.isEmpty()
                    || name != null && liveGroup.isEmpty()
                    && live.stream().anyMatch(r -> !r.sharedDatabase().isEmpty() && r.sharedDatabase().stream().noneMatch(c -> name.equals(c.name())))) {
                removed.addAll(group);
                continue;
            }
            if (name != null && !liveGroup.isEmpty()) {
                var inView = new TreeSet<String>();
                liveGroup.forEach(r -> inView.addAll(members(r)));
                var kept = new ArrayList<Entry>();
                for (Entry e : group) {
                    if (e.silent() && !inView.contains(e.report().nodeName())) {
                        removed.add(e);
                    } else {
                        kept.add(e);
                    }
                }
                group = kept;
            }
            groups.add(group);
        }
        return new Plan(groups, removed);
    }

    /**
     * How the nodes of each cache cluster of the cluster record (R-CAP-16, R-CAP-17), sorted by name, a node without a transport last.
     * A node that no reporting node of its cache cluster lists any more has left it, and a cache cluster that the database no longer lists is gone:
     * the summary leaves them out and the next report of a node of the cluster removes their reports.
     */
    public List<CacheClusterSummary> summary(ClusterName cluster) {
        List<Entry> entries = reports(cluster);
        var live = entries.stream().filter(e -> !e.silent()).map(Entry::report).toList();

        var summaries = new ArrayList<CacheClusterSummary>();
        var known = new LinkedHashSet<String>();
        for (List<Entry> group : plan(entries).groups()) {
            String name = group.get(0).report().cacheCluster();
            if (name != null) {
                known.add(name);
            }
            summaries.add(summarize(name, group));
        }

        var missing = new LinkedHashMap<String, Set<String>>();
        for (NodeReport report : live) {
            for (NodeReport.CacheCluster shared : report.sharedDatabase()) {
                if (shared.name() != null && !known.contains(shared.name())) {
                    missing.computeIfAbsent(shared.name(), k -> new TreeSet<>()).addAll(shared.members());
                }
            }
        }
        missing.forEach((name, members) -> summaries.add(new CacheClusterSummary(name, members.size(), 0, false, false, List.of(), List.copyOf(members), List.of())));

        summaries.sort(Comparator.comparing(CacheClusterSummary::name, Comparator.nullsLast(Comparator.naturalOrder())));
        return summaries;
    }

    private static List<String> members(NodeReport report) {
        return report.view() == null || report.view().members() == null ? List.of() : report.view().members();
    }

    private static CacheClusterSummary summarize(String name, List<Entry> group) {
        var liveEntries = group.stream().filter(e -> !e.silent()).toList();
        boolean reporting = !liveEntries.isEmpty();
        var source = reporting ? liveEntries : group;
        var members = new TreeSet<String>();
        var viewsByKey = new LinkedHashMap<String, List<NodeReport>>();
        for (Entry e : source) {
            NodeReport r = e.report();
            members.add(r.nodeName());
            members.addAll(members(r));
            String id = r.view() == null ? null : r.view().id();
            viewsByKey.computeIfAbsent(id + "|" + new TreeSet<>(members(r)), k -> new ArrayList<>()).add(r);
        }
        var views = viewsByKey.values().stream()
                .map(reports -> new CacheClusterSummary.View(reports.get(0).view() == null ? null : reports.get(0).view().id(),
                        new TreeSet<>(members(reports.get(0))).stream().toList(),
                        reports.stream().map(NodeReport::nodeName).sorted().toList()))
                .filter(v -> v.id() != null || !v.members().isEmpty())
                .sorted(Comparator.comparing(CacheClusterSummary.View::reportedBy, (a, b) -> a.get(0).compareTo(b.get(0))))
                .toList();
        var recordingNodes = new TreeSet<String>();
        var otherState = new TreeSet<String>();
        for (Entry e : liveEntries) {
            (e.report().captureState() == CaptureState.RECORDING ? recordingNodes : otherState).add(e.report().nodeName());
        }
        var notReporting = new TreeSet<>(members);
        notReporting.removeAll(recordingNodes);
        notReporting.removeAll(otherState);
        boolean split = viewsByKey.size() > 1 && reporting;
        return new CacheClusterSummary(name, members.size(), recordingNodes.size(), split, reporting, views, List.copyOf(notReporting), List.copyOf(otherState));
    }
}
