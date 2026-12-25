// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.Blocker;
import org.keycloak.switchyard.proxy.common.CacheClusterSummary;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.queue.TargetStats;

/**
 * Why a request for a mode is refused now (R-PRX-11, R-PRX-12): the checks of a request that starts a cutover (not the queue toward the target, which the entry step waits for, R-DLV-12), and for a request during the drain
 * only that the cluster it routes to is ready, since the closing step waits for the queue and the drained-from source (R-PRX-159); the cutover endpoint answers with the first refusal,
 * and the advice of the status names all of them as what blocks a step (R-CAP-18, D-174), so the two never disagree.
 */
public final class CutoverCheck {

    /**
     * The transition table (R-PRX-11, R-PRX-43): an operator requests {@code BLUE} or {@code GREEN}; from a stable mode only the other one,
     * which starts a cutover, and from a draining mode either, which moves the deadline of the drain toward it or returns to the mode it came from.
     */
    public static final Map<Mode, Set<Mode>> ALLOWED = Map.of(
            Mode.BLUE, Set.of(Mode.GREEN),
            Mode.DRAINING_TO_GREEN, Set.of(Mode.GREEN, Mode.BLUE),
            Mode.GREEN, Set.of(Mode.BLUE),
            Mode.DRAINING_TO_BLUE, Set.of(Mode.BLUE, Mode.GREEN));

    private CutoverCheck() {
    }

    /** As below, for a proxy whose targets do not spill. */
    public static List<Blocker> refusals(Mode current, Mode requested, Predicate<ClusterName> ready,
            Function<ClusterName, ObservedCapture> captures,
            Function<ClusterName, List<CacheClusterSummary>> nodes) {
        return refusals(current, requested, ready, captures, nodes, c -> null, c -> false);
    }

    /** As below, with no cluster that lacks the clone-ready marker of the epoch's active source. */
    public static List<Blocker> refusals(Mode current, Mode requested, Predicate<ClusterName> ready,
            Function<ClusterName, ObservedCapture> captures,
            Function<ClusterName, List<CacheClusterSummary>> nodes, Function<ClusterName, StatusCode> spillRefusal, Predicate<ClusterName> backlogTooLarge) {
        return refusals(current, requested, ready, captures, nodes, spillRefusal, backlogTooLarge, c -> false);
    }

    /**
     * Why the target's spill refuses a cutover into draining, or null: a spill fault, which only a restart of the controller clears (R-PRX-80), or spilled batches,
     * which the cutover waits for (R-PRX-12).
     */
    public static StatusCode spillRefusal(TargetStats stats) {
        if (stats.spillFault() != null) {
            return StatusCode.SPILL_FAULT;
        }
        return stats.spilledBatches() > 0 ? StatusCode.BACKLOG_SPILLED : null;
    }

    /** Whether the cluster's capture record names the proxy route; a cluster that does not report one is refused as not ready or not recording (R-PRX-111). */
    public static boolean usesProxyRoute(ObservedCapture observed) {
        return observed.report() == null || observed.report().record() == null || observed.report().record().route() == CaptureRoute.PROXY;
    }

    /** A direct-route cutover performs this handover itself, before checking the route and outboxes again. */
    public static boolean canStartHandover(Mode current, Mode requested, CaptureRoute chosenRoute, List<Blocker> refusals) {
        return !current.draining() && ALLOWED.getOrDefault(current, Set.of()).contains(requested) && chosenRoute == CaptureRoute.DIRECT
                && refusals.stream().allMatch(b -> b.code() == StatusCode.ROUTE_NOT_PROXY);
    }

    /**
     * The refusals in the order the endpoint checks them, each once; empty when the request would succeed.
     * The outboxes need not be empty: the entry step checks that the controller accepted what they held (R-PRX-156).
     *
     * @param backlogTooLarge whether the nodes of a source report more outstanding obligations than the limit, which a forced request skips (R-PRX-162)
     * @param notEligible     whether a cluster records the epoch without the clone-ready marker of its active source (R-STA-48)
     */
    public static List<Blocker> refusals(Mode current, Mode requested, Predicate<ClusterName> ready,
            Function<ClusterName, ObservedCapture> captures,
            Function<ClusterName, List<CacheClusterSummary>> nodes, Function<ClusterName, StatusCode> spillRefusal, Predicate<ClusterName> backlogTooLarge,
            Predicate<ClusterName> notEligible) {
        var refusals = new ArrayList<Blocker>();
        if (!ALLOWED.getOrDefault(current, Set.of()).contains(requested)) {
            return List.of(new Blocker(StatusCode.TRANSITION_NOT_ALLOWED, null));
        }
        boolean starts = !current.draining();
        if (starts) {
            for (ClusterName cluster : ClusterName.values()) {
                StatusCode spill = spillRefusal.apply(cluster);
                if (spill != null) {
                    refusals.add(new Blocker(spill, cluster));
                }
            }
            for (ClusterName cluster : ClusterName.values()) {
                ObservedCapture observed = captures.apply(cluster);
                if (!observed.reachable()) {
                    refusals.add(new Blocker(StatusCode.CLUSTER_NOT_READY, cluster));
                } else if (!observed.recording()) {
                    refusals.add(new Blocker(StatusCode.CLUSTER_NOT_RECORDING, cluster));
                }
            }
            for (ClusterName cluster : ClusterName.values()) {
                if (nodes.apply(cluster).stream().anyMatch(CacheClusterSummary::hasNodesNotRecording)) {
                    refusals.add(new Blocker(StatusCode.NODE_NOT_RECORDING, cluster));
                }
            }
        }
        if (starts) {
            for (ClusterName cluster : ClusterName.values()) {
                if (!usesProxyRoute(captures.apply(cluster))) {
                    refusals.add(new Blocker(StatusCode.ROUTE_NOT_PROXY, cluster));
                }
            }
            for (ClusterName cluster : ClusterName.values()) {
                if (backlogTooLarge.test(cluster)) {
                    refusals.add(new Blocker(StatusCode.BACKLOG_TOO_LARGE, cluster));
                }
            }
            for (ClusterName cluster : ClusterName.values()) {
                if (notEligible.test(cluster)) {
                    refusals.add(new Blocker(StatusCode.STANDBY_NOT_ELIGIBLE, cluster));
                }
            }
        }
        ClusterName target = Routing.defaultCluster(requested);
        if (!ready.test(target)) {
            refusals.add(new Blocker(StatusCode.CLUSTER_NOT_READY, target));
        }
        return refusals.stream().distinct().toList();
    }
}
