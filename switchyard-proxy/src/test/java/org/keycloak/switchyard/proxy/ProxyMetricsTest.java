// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class ProxyMetricsTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void buildInfoCarriesTheVersion() {
        new ProxyMetrics(registry, "1.2.3");
        assertEquals(1, registry.get("switchyard.build.info").tags("version", "1.2.3").gauge().value());
    }
}
