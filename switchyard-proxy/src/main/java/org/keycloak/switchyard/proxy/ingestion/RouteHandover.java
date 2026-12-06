// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.OutboxSummary;
import org.keycloak.switchyard.proxy.common.ObservedCapture;

/**
 * What the entry step of a cutover waits for while the route is {@code direct} (R-PRX-111): every capture record and every live node on the proxy route,
 * and the outbox of both clusters empty.
 */
public final class RouteHandover {

    /** What is still missing: the records and nodes not on the proxy route, and the outboxes with entries. */
    public record Unmet(List<String> routes, List<String> outboxes) {

        public boolean isEmpty() {
            return routes.isEmpty() && outboxes.isEmpty();
        }

        public String describe() {
            var parts = new ArrayList<String>(routes);
            parts.addAll(outboxes);
            return String.join("; ", parts);
        }
    }

    private RouteHandover() {
    }

    public static Unmet unmet(Function<ClusterName, ObservedCapture> captures, Function<ClusterName, List<NodeReports.Entry>> nodes) {
        var routes = new ArrayList<String>();
        var outboxes = new ArrayList<String>();
        for (ClusterName cluster : ClusterName.values()) {
            ObservedCapture observed = captures.apply(cluster);
            if (!observed.reachable()) {
                routes.add("the capture report of cluster " + cluster + " is not reachable, so its route and outbox are unknown");
            } else if (observed.report() == null || observed.report().record().route() != CaptureRoute.PROXY) {
                routes.add("the capture record of cluster " + cluster + " does not name the route proxy yet");
            }
            List<NodeReports.Entry> entries = nodes.apply(cluster);
            if (entries.isEmpty()) {
                routes.add("no node of cluster " + cluster + " has reported, so the route of its nodes is unknown");
            }
            for (NodeReports.Entry entry : entries) {
                if (entry.silent()) {
                    routes.add("node " + entry.report().nodeName() + " of cluster " + cluster + " does not report, so its route is unknown");
                } else if (entry.report().route() != CaptureRoute.PROXY) {
                    routes.add("node " + entry.report().nodeName() + " of cluster " + cluster + " still reports the route " + entry.report().route().wireValue());
                }
            }
            if (observed.reachable() && observed.outboxNotEmpty()) {
                OutboxSummary outbox = observed.outbox();
                outboxes.add("the outbox of cluster " + cluster + " has " + outbox.pending() + " pending " + (outbox.pending() == 1 ? "entry" : "entries")
                        + " and " + outbox.deadLetters() + " dead " + (outbox.deadLetters() == 1 ? "letter" : "letters"));
            }
        }
        return new Unmet(routes, outboxes);
    }
}
