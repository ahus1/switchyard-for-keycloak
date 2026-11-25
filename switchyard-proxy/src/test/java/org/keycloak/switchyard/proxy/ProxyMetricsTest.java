// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

class ProxyMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryStateStore states = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
    private final ReadinessMonitor readiness = new ReadinessMonitor();
    private final Map<ClusterName, CaptureMonitor.Observed> observed = new EnumMap<>(ClusterName.class);

    @BeforeEach
    void register() {
        for (ClusterName cluster : ClusterName.values()) {
            observed.put(cluster, new CaptureMonitor.Observed(null, false, "not yet"));
        }
        ProxyMetrics.register(registry, "1.2.3", states, readiness, observed::get);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    private static CaptureMonitor.Observed reported(ClusterName cluster, CaptureState state) {
        return new CaptureMonitor.Observed(new CaptureReport(cluster, new CaptureRecord(state, null), true, 0L, 1000L), true, null);
    }

    @Test
    void buildInfoCarriesTheVersion() {
        assertEquals(1, value("switchyard.build.info", "version", "1.2.3"));
    }

    @Test
    void modeIsOneForTheCurrentModeOnly() {
        assertEquals(1, value("switchyard.mode", "state", "BLUE"));
        assertEquals(0, value("switchyard.mode", "state", "GREEN"));
        states.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test");
        assertEquals(0, value("switchyard.mode", "state", "BLUE"));
        assertEquals(1, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        states.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test");
        assertEquals(1, value("switchyard.mode", "state", "GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_GREEN"));
        assertEquals(0, value("switchyard.mode", "state", "DRAINING_TO_BLUE"));
    }

    @Test
    void desiredCaptureIsZeroForBothWhileUnknown() {
        if (states.current().capture() == null) {
            assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
            assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        }
        states.setCapture(CaptureState.RECORDING, "test");
        assertEquals(1, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(0, value("switchyard.capture.desired", "state", "SLEEPING"));
        states.setCapture(CaptureState.SLEEPING, "test");
        assertEquals(0, value("switchyard.capture.desired", "state", "RECORDING"));
        assertEquals(1, value("switchyard.capture.desired", "state", "SLEEPING"));
    }

    @Test
    void clusterReadinessIsPerCluster() {
        assertEquals(0, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "ready"));
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "not_ready"));
        readiness.update(ClusterName.BLUE, true);
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "ready"));
        assertEquals(0, value("switchyard.cluster.ready", "cluster", "BLUE", "state", "not_ready"));
        assertEquals(1, value("switchyard.cluster.ready", "cluster", "GREEN", "state", "not_ready"));
    }

    @Test
    void clusterCaptureIsUnknownWhileUnreachable() {
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        observed.put(ClusterName.BLUE, reported(ClusterName.BLUE, CaptureState.RECORDING));
        observed.put(ClusterName.GREEN, reported(ClusterName.GREEN, CaptureState.SLEEPING));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "RECORDING"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "SLEEPING"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "GREEN", "state", "SLEEPING"));
        observed.put(ClusterName.BLUE, new CaptureMonitor.Observed(observed.get(ClusterName.BLUE).report(), false, "down"));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "RECORDING"));
    }
}
