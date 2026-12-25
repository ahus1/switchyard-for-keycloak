// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.ObligationCounts;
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
    public record Entry(NodeReport report, Instant receivedAt, long tookMillis, boolean silent) {
    }

    private record Key(ClusterName cluster, String nodeName) {
    }

    private record Stored(NodeReport report, Instant receivedAt, long tookMillis) {
    }

    /** The most incarnation checkpoints kept per source cluster until the proxy restarts (D-308). */
    static final int MAX_CHECKPOINTS = 10_000;

    /** Why the observed direct totals of a cluster may miss attempts (R-STA-34). */
    public enum Incomplete {
        NO_REPORTS, SILENT_NODES, MISSING_NODES, UNSUPPORTED_NODES, CHECKPOINT_LIMIT
    }

    /** The observed direct attempts of a source cluster, one count for each origin and outcome, and why they may be incomplete. */
    public record DirectTotals(List<DirectSendCounts.Count> counts, List<Incomplete> incomplete) {
        public boolean complete() {
            return incomplete.isEmpty();
        }
    }

    /** The least time over which the proxy keeps the obligation counts of each node to compare them (R-STA-45). */
    static final long RATE_WINDOW_MILLIS = 60_000;

    /** Whether the outstanding work of a source cluster shrinks, stays, grows or is not known (R-STA-45). */
    public enum Trend {
        SHRINKING, STEADY, GROWING, UNKNOWN
    }

    /** Why the trend of a source cluster is unknown (R-STA-45). */
    public enum Unobserved {
        NO_REPORTS, SILENT_NODES, MISSING_NODES, UNSUPPORTED_NODES, RESTARTED, GAP, FEW_SAMPLES
    }

    /**
     * The obligations that the nodes of a source cluster committed and saw confirmed over the same recent interval, summed over its nodes (R-STA-45).
     * The rates, the interval and the counts are null while the trend is unknown, and {@code unknown} says why.
     */
    public record Progress(Trend trend, Double committedPerSecond, Double confirmedPerSecond, Long intervalMillis, Long committed, Long confirmed,
            List<Unobserved> unknown) {

        public static Progress unknown(List<Unobserved> reasons) {
            return new Progress(Trend.UNKNOWN, null, null, null, null, null, List.copyOf(reasons));
        }

        /** Whether the cluster has outstanding work that no node saw confirmed during the interval. */
        public boolean noConfirmations(long outstanding) {
            return trend != Trend.UNKNOWN && outstanding > 0 && confirmed == 0;
        }
    }

    private record Sample(Instant receivedAt, long refreshIntervalMillis, ObligationCounts counts) {
    }

    private record Combination(DirectSendCounts.Origin origin, DirectSendCounts.Outcome outcome) {
    }

    private static final class Checkpoint {
        long sequence;
        final Map<Combination, Long> counts = new HashMap<>();
    }

    /** The totals and the incarnation checkpoints of one source cluster, changed together under the lock. */
    private static final class Observed {
        private final Map<UUID, Checkpoint> checkpoints = new HashMap<>();
        private final Map<Combination, Long> totals = new HashMap<>();
        private boolean limitReached;

        synchronized void accept(DirectSendCounts reported, int limit) {
            Checkpoint known = checkpoints.get(reported.incarnation());
            if (known == null) {
                if (checkpoints.size() >= limit) {
                    limitReached = true;
                    return;
                }
                known = new Checkpoint();
                known.sequence = reported.sequence();
                checkpoints.put(reported.incarnation(), known);
                for (var count : reported.counts()) {
                    if (valid(count)) {
                        known.counts.merge(new Combination(count.origin(), count.outcome()), count.attempts(), Math::max);
                    }
                }
                return;
            }
            if (reported.sequence() <= known.sequence) {
                return;
            }
            known.sequence = reported.sequence();
            var latestByCombination = new HashMap<Combination, Long>();
            for (var count : reported.counts()) {
                if (valid(count)) {
                    latestByCombination.merge(new Combination(count.origin(), count.outcome()), count.attempts(), Math::max);
                }
            }
            Checkpoint checkpoint = known;
            latestByCombination.forEach((combination, attempts) -> {
                long before = checkpoint.counts.getOrDefault(combination, 0L);
                if (attempts > before) {
                    totals.merge(combination, attempts - before, Long::sum);
                    checkpoint.counts.put(combination, attempts);
                }
            });
        }

        private static boolean valid(DirectSendCounts.Count count) {
            return count != null && count.origin() != null && count.outcome() != null && count.attempts() >= 0;
        }

        synchronized List<DirectSendCounts.Count> counts() {
            var all = new ArrayList<DirectSendCounts.Count>();
            for (var origin : DirectSendCounts.Origin.values()) {
                for (var outcome : DirectSendCounts.Outcome.values()) {
                    all.add(new DirectSendCounts.Count(origin, outcome, totals.getOrDefault(new Combination(origin, outcome), 0L)));
                }
            }
            return all;
        }

        synchronized boolean limitReached() {
            return limitReached;
        }
    }

    private final Map<Key, Stored> latest = new ConcurrentHashMap<>();
    private final Map<Key, Deque<Sample>> samples = new ConcurrentHashMap<>();
    private final Map<ClusterName, Observed> observed = new EnumMap<>(ClusterName.class);
    private final Clock clock;
    private final int checkpointLimit;

    @Inject
    public NodeReports(Clock clock) {
        this(clock, MAX_CHECKPOINTS);
    }

    NodeReports(Clock clock, int checkpointLimit) {
        this.clock = clock;
        this.checkpointLimit = checkpointLimit;
        for (ClusterName cluster : ClusterName.values()) {
            observed.put(cluster, new Observed());
        }
    }

    /** Orders reports by process sequence, falling back to timestamps across incarnations or without a sequence (R-CAP-15). */
    public void put(NodeReport report) {
        put(report, 0);
    }

    /** As {@link #put(NodeReport)}, with how long it took the proxy to receive the report. */
    public void put(NodeReport report, long tookMillis) {
        DirectSendCounts direct = report.directSends();
        if (direct != null && direct.incarnation() != null) {
            // the checkpoints outlive the stored reports (R-STA-34, D-308)
            observed.get(report.cluster()).accept(direct, checkpointLimit);
        }
        var key = new Key(report.cluster(), report.nodeName());
        Instant receivedAt = clock.instant();
        long took = Math.max(0, tookMillis);
        latest.compute(key, (k, old) -> {
            if (old == null) {
                LOG.infof("Node %s of %s reports for the first time", report.nodeName(), report.cluster());
                return new Stored(report, receivedAt, took);
            }
            LOG.debugf("Node %s of %s reported", report.nodeName(), report.cluster());
            if (!newer(report, old.report())) {
                DirectSendCounts previous = old.report().directSends();
                LOG.debugf("Ignoring report that is not newer of node %s of %s: incarnation=%s, sequence=%s, storedIncarnation=%s, storedSequence=%s, sentAt=%d, storedSentAt=%d, receivedAt=%s, storedReceivedAt=%s",
                        report.nodeName(), report.cluster(), direct == null ? null : direct.incarnation(),
                        direct == null ? null : direct.sequence(), previous == null ? null : previous.incarnation(),
                        previous == null ? null : previous.sequence(), report.sentAt(), old.report().sentAt(), receivedAt, old.receivedAt());
                return old;
            }
            return new Stored(report, receivedAt, took);
        });
        Stored stored = latest.get(key);
        if (stored != null && stored.report() == report) {
            sample(key, new Sample(receivedAt, report.refreshIntervalMillis(), report.obligations()));
        }
        for (Entry gone : plan(reports(report.cluster())).removed()) {
            // only the report the plan saw, so a report that arrived meanwhile stays
            var goneKey = new Key(report.cluster(), gone.report().nodeName());
            if (latest.computeIfPresent(goneKey, (k, v) -> v.report() == gone.report() ? null : v) == null) {
                samples.remove(goneKey);
            }
            LOG.infof("Node %s of %s no longer belongs to its cache cluster, its report is removed", gone.report().nodeName(), report.cluster());
        }
    }

    private static boolean newer(NodeReport report, NodeReport stored) {
        DirectSendCounts current = report.directSends();
        DirectSendCounts previous = stored.directSends();
        if (current != null && previous != null && current.incarnation() != null && current.incarnation().equals(previous.incarnation())) {
            return current.sequence() > previous.sequence();
        }
        return report.sentAt() >= stored.sentAt();
    }

    /** Removes only the departing process's report, while keeping its final observed counts. */
    public void depart(NodeReport report) {
        var key = new Key(report.cluster(), report.nodeName());
        latest.computeIfPresent(key, (k, old) -> {
            DirectSendCounts current = old.report().directSends();
            DirectSendCounts departing = report.directSends();
            if (current == null || departing == null || departing.incarnation() == null || !departing.incarnation().equals(current.incarnation())) {
                return old;
            }
            observed.get(report.cluster()).accept(departing, checkpointLimit);
            LOG.infof("Node %s of %s departed", report.nodeName(), report.cluster());
            samples.remove(k);
            return null;
        });
    }

    private void sample(Key key, Sample sample) {
        Deque<Sample> kept = samples.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (kept) {
            kept.addLast(sample);
            Instant oldest = sample.receivedAt().minusMillis(window(sample.refreshIntervalMillis()));
            while (kept.size() > 1 && kept.peekFirst().receivedAt().isBefore(oldest)) {
                kept.removeFirst();
            }
        }
    }

    /** The interval over which the rates are observed (D-379), which also tells a stalled outbox entry from one under way (R-STA-8, D-382). */
    public static long window(long refreshIntervalMillis) {
        return Math.max(RATE_WINDOW_MILLIS, 4 * refreshIntervalMillis);
    }

    /**
     * Whether the outstanding work of the source cluster shrinks, stays or grows, by the obligations that its nodes committed and saw confirmed since the start of
     * the shortest history among them (R-STA-45). A trend needs every member to report, each with at least two reports of the same process and recording epoch
     * that span two of its refresh intervals without a gap; otherwise it is unknown, never zero.
     */
    public Progress progress(ClusterName cluster) {
        var entries = reports(cluster);
        var reasons = new LinkedHashSet<Unobserved>();
        if (entries.isEmpty()) {
            return Progress.unknown(List.of(Unobserved.NO_REPORTS));
        }
        if (entries.stream().anyMatch(Entry::silent)) {
            reasons.add(Unobserved.SILENT_NODES);
        }
        var reporting = new TreeSet<String>();
        entries.forEach(e -> reporting.add(e.report().nodeName()));
        if (summary(cluster).stream().anyMatch(s -> s.notReporting().stream().anyMatch(n -> !reporting.contains(n)))) {
            reasons.add(Unobserved.MISSING_NODES);
        }
        var histories = new ArrayList<List<Sample>>();
        for (Entry entry : entries) {
            Deque<Sample> kept = samples.get(new Key(cluster, entry.report().nodeName()));
            List<Sample> history;
            if (kept == null) {
                history = List.of();
            } else {
                synchronized (kept) {
                    history = List.copyOf(kept);
                }
            }
            Instant oldest = clock.instant().minusMillis(window(entry.report().refreshIntervalMillis()));
            history = history.stream().filter(s -> !s.receivedAt().isBefore(oldest)).toList();
            if (history.isEmpty() || history.get(history.size() - 1).counts() == null) {
                reasons.add(Unobserved.UNSUPPORTED_NODES);
                continue;
            }
            reasons.addAll(problems(history));
            histories.add(history);
        }
        if (!reasons.isEmpty()) {
            return Progress.unknown(List.copyOf(reasons));
        }
        Instant start = histories.stream().map(h -> h.get(0).receivedAt()).max(Comparator.naturalOrder()).orElseThrow();
        double committedRate = 0;
        double confirmedRate = 0;
        long committed = 0;
        long confirmed = 0;
        for (List<Sample> history : histories) {
            Sample first = history.stream().filter(s -> !s.receivedAt().isBefore(start)).findFirst().orElseThrow();
            Sample last = history.get(history.size() - 1);
            long span = last.receivedAt().toEpochMilli() - first.receivedAt().toEpochMilli();
            if (span < 2 * last.refreshIntervalMillis() || span <= 0) {
                return Progress.unknown(List.of(Unobserved.FEW_SAMPLES));
            }
            long newlyCommitted = last.counts().committed() - first.counts().committed();
            long newlyConfirmed = last.counts().confirmed() - first.counts().confirmed();
            committed += newlyCommitted;
            confirmed += newlyConfirmed;
            committedRate += newlyCommitted * 1000.0 / span;
            confirmedRate += newlyConfirmed * 1000.0 / span;
        }
        long interval = clock.instant().toEpochMilli() - start.toEpochMilli();
        return new Progress(trend(committedRate, confirmedRate), committedRate, confirmedRate, interval, committed, confirmed, List.of());
    }

    /** What keeps one node's history from giving a rate: another process or epoch, a reset count, a missing report or too short a span. */
    private static List<Unobserved> problems(List<Sample> history) {
        var problems = new ArrayList<Unobserved>();
        Sample previous = null;
        for (Sample sample : history) {
            if (previous != null) {
                ObligationCounts before = previous.counts();
                ObligationCounts now = sample.counts();
                if (before == null || now == null || !Objects.equals(before.incarnation(), now.incarnation())
                        || !Objects.equals(before.epoch(), now.epoch()) || now.committed() < before.committed() || now.confirmed() < before.confirmed()) {
                    if (!problems.contains(Unobserved.RESTARTED)) {
                        problems.add(Unobserved.RESTARTED);
                    }
                } else if (sample.receivedAt().toEpochMilli() - previous.receivedAt().toEpochMilli() > 2 * sample.refreshIntervalMillis()) {
                    if (!problems.contains(Unobserved.GAP)) {
                        problems.add(Unobserved.GAP);
                    }
                }
            }
            previous = sample;
        }
        long span = history.get(history.size() - 1).receivedAt().toEpochMilli() - history.get(0).receivedAt().toEpochMilli();
        if (history.size() < 2 || span < 2 * history.get(history.size() - 1).refreshIntervalMillis()) {
            problems.add(Unobserved.FEW_SAMPLES);
        }
        return problems;
    }

    /** Steady when both rates are zero or differ by no more than 5% of the larger one. */
    static Trend trend(double committed, double confirmed) {
        double larger = Math.max(committed, confirmed);
        if (larger == 0 || Math.abs(committed - confirmed) <= 0.05 * larger) {
            return Trend.STEADY;
        }
        return committed > confirmed ? Trend.GROWING : Trend.SHRINKING;
    }

    public List<Entry> reports(ClusterName cluster) {
        Instant now = clock.instant();
        return latest.entrySet().stream()
                .filter(e -> e.getKey().cluster() == cluster)
                .map(e -> {
                    NodeReport report = e.getValue().report();
                    Instant received = e.getValue().receivedAt();
                    boolean silent = received.plusMillis(2 * report.refreshIntervalMillis()).isBefore(now);
                    return new Entry(report, received, e.getValue().tookMillis(), silent);
                })
                .sorted(Comparator.comparing(e -> e.report().nodeName()))
                .toList();
    }

    /**
     * The direct send attempts that the nodes of the source cluster reported since the proxy started, which the removal of a node, a restart of Switchyard
     * or a sleep leaves alone (R-STA-34).
     */
    public DirectTotals directTotals(ClusterName cluster) {
        Observed counted = observed.get(cluster);
        var entries = reports(cluster);
        var incomplete = new ArrayList<Incomplete>();
        if (entries.isEmpty()) {
            incomplete.add(Incomplete.NO_REPORTS);
        }
        if (entries.stream().anyMatch(Entry::silent)) {
            incomplete.add(Incomplete.SILENT_NODES);
        }
        var reporting = new TreeSet<String>();
        entries.forEach(e -> reporting.add(e.report().nodeName()));
        if (summary(cluster).stream().anyMatch(s -> s.notReporting().stream().anyMatch(n -> !reporting.contains(n)))) {
            incomplete.add(Incomplete.MISSING_NODES);
        }
        if (entries.stream().anyMatch(e -> e.report().directSends() == null || e.report().directSends().incarnation() == null)) {
            incomplete.add(Incomplete.UNSUPPORTED_NODES);
        }
        if (counted.limitReached()) {
            incomplete.add(Incomplete.CHECKPOINT_LIMIT);
        }
        return new DirectTotals(counted.counts(), List.copyOf(incomplete));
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
        return summary(reports(cluster));
    }

    /** The summary of the given reports of one cluster. */
    static List<CacheClusterSummary> summary(List<Entry> entries) {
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

    /** The reports that the status counts as members of the cluster, without those that {@link #put} removes. */
    static List<Entry> members(List<Entry> entries) {
        return plan(entries).groups().stream().flatMap(List::stream).toList();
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
