// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class SwitchyardMetricsTest {

    /** R-MET-19: Micrometer's global registry has no registries while Keycloak's metrics are off. */
    @Test
    void noOpWithoutARegistry() {
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(global);

        assertSame(SwitchyardMetrics.NONE, metrics);
        metrics.applied(204);
        metrics.skippedEvent("user");
        assertEquals(0, global.getMeters().size());
    }

    /** R-MET-19: every meter with its fixed tags is there before the first count. */
    @Test
    void metersFromTheStart() {
        MeterRegistry registry = new SimpleMeterRegistry();
        CompositeMeterRegistry global = new CompositeMeterRegistry();
        global.add(registry);

        assertNotSame(SwitchyardMetrics.NONE, SwitchyardMetrics.of(global));
        assertEquals(1, registry.get(SwitchyardMetrics.BUILD_INFO).tag("version", Switchyard.VERSION).gauge().value());
        for (String outcome : new String[] {"applied", "rejected"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", outcome).counter().count());
        }
        for (String kind : new String[] {"user", "admin"}) {
            assertEquals(0, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", kind).counter().count());
        }
    }

    /** R-MET-8: a 204 counts as applied, every other answer as rejected. */
    @Test
    void countsTheApplyOutcomes() {
        MeterRegistry registry = new SimpleMeterRegistry();
        SwitchyardMetrics metrics = SwitchyardMetrics.of(registry);

        metrics.applied(204);
        metrics.applied(422);
        metrics.applied(400);
        metrics.skippedEvent("admin");

        assertEquals(1, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "applied").counter().count());
        assertEquals(2, registry.get(SwitchyardMetrics.APPLY_BATCHES).tag("outcome", "rejected").counter().count());
        assertEquals(1, registry.get(SwitchyardMetrics.SKIPPED_EVENTS).tag("kind", "admin").counter().count());
    }
}
