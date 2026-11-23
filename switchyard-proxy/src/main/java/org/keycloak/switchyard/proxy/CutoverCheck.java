// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import org.keycloak.switchyard.common.ClusterName;

/**
 * Why a request for a mode is refused now (R-PRX-11, R-PRX-12): the checks of a request that starts a cutover, and for a request during the drain
 * only that the cluster it routes to is ready, since the closing step waits for the queue; the cutover endpoint answers with the first refusal,
 * and the advice of the status names all of them as what blocks a step (R-CAP-18, D-174), so the two never disagree.
 */
final class CutoverCheck {

    /**
     * The transition table (R-PRX-11, R-PRX-43): an operator requests {@code BLUE} or {@code GREEN}; from a stable mode only the other one,
     * which starts a cutover, and from a draining mode either, which moves the deadline of the drain toward it or returns to the mode it came from.
     */
    static final Map<Mode, Set<Mode>> ALLOWED = Map.of(
            Mode.BLUE, Set.of(Mode.GREEN),
            Mode.DRAINING_TO_GREEN, Set.of(Mode.GREEN, Mode.BLUE),
            Mode.GREEN, Set.of(Mode.BLUE),
            Mode.DRAINING_TO_BLUE, Set.of(Mode.BLUE, Mode.GREEN));

    private CutoverCheck() {
    }

    /** The refusals in the order the endpoint checks them, each once; empty when the request would succeed. */
    static List<Advice.Blocker> refusals(Mode current, Mode requested, Predicate<ClusterName> ready,
            Function<ClusterName, CaptureMonitor.Observed> captures, ToLongFunction<ClusterName> backlog,
            Function<ClusterName, List<CacheClusterSummary>> nodes) {
        var refusals = new ArrayList<Advice.Blocker>();
        if (!ALLOWED.getOrDefault(current, Set.of()).contains(requested)) {
            return List.of(new Advice.Blocker(StatusCode.TRANSITION_NOT_ALLOWED, null));
        }
        boolean starts = !current.draining();
        if (starts) {
            for (ClusterName cluster : ClusterName.values()) {
                CaptureMonitor.Observed observed = captures.apply(cluster);
                if (!observed.reachable()) {
                    refusals.add(new Advice.Blocker(StatusCode.CLUSTER_NOT_READY, cluster));
                } else if (!observed.recording()) {
                    refusals.add(new Advice.Blocker(StatusCode.CLUSTER_NOT_RECORDING, cluster));
                }
            }
            for (ClusterName cluster : ClusterName.values()) {
                if (nodes.apply(cluster).stream().anyMatch(CacheClusterSummary::hasNodesNotRecording)) {
                    refusals.add(new Advice.Blocker(StatusCode.NODE_NOT_RECORDING, cluster));
                }
            }
        }
        ClusterName target = Routing.defaultCluster(requested);
        if (!ready.test(target)) {
            refusals.add(new Advice.Blocker(StatusCode.CLUSTER_NOT_READY, target));
        }
        if (starts && backlog.applyAsLong(target) > 0) {
            refusals.add(new Advice.Blocker(StatusCode.BACKLOG, target));
        }
        return refusals.stream().distinct().toList();
    }
}
