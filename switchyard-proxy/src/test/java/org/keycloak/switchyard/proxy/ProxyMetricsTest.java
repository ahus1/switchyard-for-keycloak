// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.ProxyRoleMetrics;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

class ProxyMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void buildInfoCarriesTheVersion() {
        new ProxyMetrics(registry, "1.2.3");
        assertEquals(1, registry.get("switchyard.build.info").tags("version", "1.2.3").gauge().value());
    }

    @Test
    void aProxyReportsItsAppliedModeFreezeAndVersionFromItsLocalSnapshotAlone() {
        var snapshot = new AtomicReference<ProxySnapshot>();
        var connected = new AtomicBoolean();
        var isolated = new AtomicBoolean();
        ProxyRoleMetrics.register(registry, snapshot::get, connected::get, isolated::get);

        for (Mode mode : Mode.values()) {
            assertEquals(0, registry.get("switchyard.proxy.applied.mode").tag("state", mode.name()).gauge().value(), "no mode before the first configuration");
        }
        assertEquals(0, registry.get("switchyard.proxy.applied.version").gauge().value());
        assertEquals(0, registry.get("switchyard.proxy.controller.connected").gauge().value());

        snapshot.set(new ProxySnapshot(7, "1.0", Mode.DRAINING_TO_GREEN, false, CaptureState.RECORDING, true, null, null, false, null));
        connected.set(true);
        assertEquals(1, registry.get("switchyard.proxy.applied.mode").tag("state", "DRAINING_TO_GREEN").gauge().value());
        assertEquals(0, registry.get("switchyard.proxy.applied.mode").tag("state", "BLUE").gauge().value());
        assertEquals(1, registry.get("switchyard.proxy.applied.frozen").gauge().value());
        assertEquals(7, registry.get("switchyard.proxy.applied.version").gauge().value());
        assertEquals(1, registry.get("switchyard.proxy.controller.connected").gauge().value());
        assertEquals(0, registry.get("switchyard.proxy.isolated").gauge().value());

        connected.set(false);
        isolated.set(true);
        assertEquals(0, registry.get("switchyard.proxy.controller.connected").gauge().value());
        assertEquals(1, registry.get("switchyard.proxy.isolated").gauge().value());
        assertEquals(7, registry.get("switchyard.proxy.applied.version").gauge().value(), "the applied state stays visible while the controller is lost");
        assertEquals(1, registry.get("switchyard.proxy.applied.mode").tag("state", "DRAINING_TO_GREEN").gauge().value());
    }

    @Test
    void noProxyRoleMeterCarriesAnIdentityOrTheControllersQueue() {
        ProxyRoleMetrics.register(registry, () -> null, () -> false, () -> false);

        for (Meter meter : registry.getMeters()) {
            String name = meter.getId().getName();
            assertTrue(name.startsWith("switchyard.proxy."), name);
            assertTrue(meter.getId().getTags().stream().allMatch(t -> t.getKey().equals("state")), meter.getId().toString());
            assertTrue(!name.contains("queue") && !name.contains("pending") && !name.contains("hold"), name);
        }
    }
}
