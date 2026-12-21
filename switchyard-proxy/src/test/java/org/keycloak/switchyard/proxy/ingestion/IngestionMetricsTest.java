// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.EnumMap;
import java.util.Map;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ObservedCapture;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

class IngestionMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final ReadinessMonitor readiness = new ReadinessMonitor();
    private final Map<ClusterName, ObservedCapture> observed = new EnumMap<>(ClusterName.class);

    @BeforeEach
    void register() {
        for (ClusterName cluster : ClusterName.values()) {
            observed.put(cluster, new ObservedCapture(null, false, "not yet"));
        }
        new IngestionMetrics(registry, readiness, observed::get);
    }

    private double value(String name, String... tags) {
        return registry.get(name).tags(tags).gauge().value();
    }

    private static ObservedCapture reported(ClusterName cluster, CaptureState state) {
        return new ObservedCapture(new CaptureReport(cluster, new CaptureRecord(state, null, null, null, null, null, null), true, 0L, 1000L), true, null);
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
        observed.put(ClusterName.BLUE, new ObservedCapture(observed.get(ClusterName.BLUE).report(), false, "down"));
        assertEquals(1, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "UNKNOWN"));
        assertEquals(0, value("switchyard.cluster.capture", "cluster", "BLUE", "state", "RECORDING"));
    }
}
