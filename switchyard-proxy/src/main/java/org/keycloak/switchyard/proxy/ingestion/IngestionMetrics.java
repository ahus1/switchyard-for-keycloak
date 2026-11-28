// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import java.util.function.Function;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

/** The gauges of each cluster's readiness and the capture state it reports, which the capture monitor learns; registered at start (R-MET-14, D-293). */
@Startup
@ApplicationScoped
public class IngestionMetrics {

    static final String CLUSTER_READY = "switchyard.cluster.ready";
    static final String CLUSTER_CAPTURE = "switchyard.cluster.capture";
    static final String UNKNOWN = "UNKNOWN";

    @Inject
    public IngestionMetrics(MeterRegistry registry, ReadinessMonitor readiness, CaptureMonitor captures) {
        this(registry, readiness, captures::observed);
    }

    IngestionMetrics(MeterRegistry registry, ReadinessMonitor readiness, Function<ClusterName, ObservedCapture> observed) {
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

    private static String capture(ObservedCapture observed) {
        if (!observed.reachable() || observed.report() == null || observed.report().record() == null) {
            return UNKNOWN;
        }
        return observed.report().record().state().name();
    }
}
