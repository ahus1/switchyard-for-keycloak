// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

import org.keycloak.switchyard.common.ClusterName;

/**
 * Why the proxy refuses the direct route now (R-PRX-110, C-16): a cluster that is not ready, a cluster without a node report,
 * and each node that is silent or does not report reaching the other cluster.
 */
public final class RouteCheck {

    /** A cluster, or one of its nodes when {@code node} is set, that does not meet the readiness the direct route needs. */
    public record Unmet(ClusterName cluster, String node, String reason) {

        public String describe() {
            return node == null ? cluster + ": " + reason : cluster + "/" + node + ": " + reason;
        }
    }

    private RouteCheck() {
    }

    /** What keeps the operator from choosing {@code direct}; empty when both clusters are ready and every node reaches the other cluster. */
    public static List<Unmet> directRefusals(Predicate<ClusterName> ready, Function<ClusterName, List<NodeReports.Entry>> nodes) {
        var unmet = new ArrayList<Unmet>();
        for (ClusterName cluster : ClusterName.values()) {
            if (!ready.test(cluster)) {
                unmet.add(new Unmet(cluster, null, "the cluster is not ready"));
            }
            List<NodeReports.Entry> entries = nodes.apply(cluster);
            if (entries.isEmpty()) {
                unmet.add(new Unmet(cluster, null, "no node has reported"));
            }
            for (NodeReports.Entry entry : entries) {
                String name = entry.report().nodeName();
                if (entry.silent()) {
                    unmet.add(new Unmet(cluster, name, "the node does not report"));
                } else if (!entry.report().peerConfigured()) {
                    unmet.add(new Unmet(cluster, name, "the node has no peer-url configured"));
                } else if (entry.report().peerReachable() == null) {
                    unmet.add(new Unmet(cluster, name, "the node has not checked the other cluster yet"));
                } else if (!entry.report().peerReachable()) {
                    unmet.add(new Unmet(cluster, name, "the node does not reach the other cluster"));
                }
            }
        }
        return unmet;
    }
}
