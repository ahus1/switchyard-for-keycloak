// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.ClusterName;

/** The counter of held requests, registered at start (R-MET-13, D-293). */
@Startup
@ApplicationScoped
public class RoutingMetrics {

    static final String HOLD_REQUESTS = "switchyard.hold.requests";

    private final Map<ClusterName, Map<Boolean, Counter>> holds = new EnumMap<>(ClusterName.class);

    @Inject
    public RoutingMetrics(MeterRegistry registry) {
        for (ClusterName target : ClusterName.values()) {
            Map<Boolean, Counter> perHold = new HashMap<>();
            for (boolean timeout : new boolean[] {true, false}) {
                perHold.put(timeout, Counter.builder(HOLD_REQUESTS).tag("target", target.name()).tag("outcome", timeout ? "timeout" : "released")
                        .description("Requests held for a batch to apply, by outcome").register(registry));
            }
            holds.put(target, perHold);
        }
    }

    /** Counts a held request that ended with the batch applied ({@code released}) or with the hold timeout. */
    public void held(ClusterName target, boolean timedOut) {
        holds.get(target).get(timedOut).increment();
    }
}
