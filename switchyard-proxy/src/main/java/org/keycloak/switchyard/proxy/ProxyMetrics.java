// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.function.Function;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The proxy's meters, all registered at start with fixed tag values; the gauges read the state the proxy keeps already (R-MET-9, D-218).
 */
@Startup
@ApplicationScoped
public class ProxyMetrics {

    static final String BUILD_INFO = "switchyard.build.info";
    static final String MODE = "switchyard.mode";
    static final String CAPTURE_DESIRED = "switchyard.capture.desired";
    static final String CLUSTER_READY = "switchyard.cluster.ready";
    static final String CLUSTER_CAPTURE = "switchyard.cluster.capture";
    static final String UNKNOWN = "UNKNOWN";

    @Inject
    public ProxyMetrics(MeterRegistry registry, StateStore states, ReadinessMonitor readiness, CaptureMonitor captures,
            @ConfigProperty(name = "quarkus.application.version") String version) {
        register(registry, version, states, readiness, captures::observed);
    }

    static void register(MeterRegistry registry, String version, StateStore states, ReadinessMonitor readiness,
            Function<ClusterName, CaptureMonitor.Observed> observed) {
        Gauge.builder(BUILD_INFO, () -> 1).tag("version", version)
                .description("The version of the Switchyard proxy").register(registry);
        for (Mode mode : Mode.values()) {
            Gauge.builder(MODE, () -> states.current().mode() == mode ? 1 : 0).tag("state", mode.name())
                    .description("1 for the proxy's current mode, 0 for the others").register(registry);
        }
        for (CaptureState state : CaptureState.values()) {
            Gauge.builder(CAPTURE_DESIRED, () -> states.current().capture() == state ? 1 : 0).tag("state", state.name())
                    .description("1 for the capture state the proxy wants, 0 for the other, both 0 while it is unknown").register(registry);
        }
        for (ClusterName cluster : ClusterName.values()) {
            for (boolean ready : new boolean[] {true, false}) {
                Gauge.builder(CLUSTER_READY, () -> readiness.isReady(cluster) == ready ? 1 : 0)
                        .tag("cluster", cluster.name()).tag("state", ready ? "ready" : "not_ready")
                        .description("1 for the cluster's readiness, 0 for the other").register(registry);
            }
            for (String state : new String[] {CaptureState.RECORDING.name(), CaptureState.SLEEPING.name(), UNKNOWN}) {
                Gauge.builder(CLUSTER_CAPTURE, () -> capture(observed.apply(cluster)).equals(state) ? 1 : 0)
                        .tag("cluster", cluster.name()).tag("state", state)
                        .description("1 for the capture state the cluster reports, UNKNOWN while it is unreachable").register(registry);
            }
        }
    }

    private static String capture(CaptureMonitor.Observed observed) {
        if (!observed.reachable() || observed.report() == null || observed.report().record() == null) {
            return UNKNOWN;
        }
        return observed.report().record().state().name();
    }
}
