// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.logging.Logger;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;

/**
 * The latest report of each node, in memory (R-CAP-15, D-171).
 * A node whose last report arrived more than two of its refresh intervals ago does not report.
 */
@ApplicationScoped
public class NodeReports {

    private static final Logger LOG = Logger.getLogger(NodeReports.class);

    /** A stored report, when the proxy received it and whether the node has stopped reporting. */
    public record Entry(NodeReport report, Instant receivedAt, boolean silent) {
    }

    private record Key(ClusterName cluster, String nodeName) {
    }

    private record Stored(NodeReport report, Instant receivedAt) {
    }

    private final Map<Key, Stored> latest = new ConcurrentHashMap<>();
    private final Clock clock;

    @Inject
    public NodeReports(Clock clock) {
        this.clock = clock;
    }

    /** Keeps the report unless the node's stored one was sent later, which a reordered request can cause. */
    public void put(NodeReport report) {
        var key = new Key(report.cluster(), report.nodeName());
        var stored = new Stored(report, clock.instant());
        if (latest.putIfAbsent(key, stored) == null) {
            LOG.infof("Node %s of %s reports for the first time", report.nodeName(), report.cluster());
            return;
        }
        latest.computeIfPresent(key, (k, old) -> report.sentAt() < old.report().sentAt() ? old : stored);
        LOG.debugf("Node %s of %s reported", report.nodeName(), report.cluster());
    }

    public List<Entry> reports(ClusterName cluster) {
        Instant now = clock.instant();
        return latest.entrySet().stream()
                .filter(e -> e.getKey().cluster() == cluster)
                .map(e -> {
                    NodeReport report = e.getValue().report();
                    Instant received = e.getValue().receivedAt();
                    boolean silent = received.plusMillis(2 * report.refreshIntervalMillis()).isBefore(now);
                    return new Entry(report, received, silent);
                })
                .sorted(Comparator.comparing(e -> e.report().nodeName()))
                .toList();
    }
}
