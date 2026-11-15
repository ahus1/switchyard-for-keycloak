// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;

class SwitchyardConfigTest {

    @Test
    void missingOptionDisablesSwitchyard() {
        assertTrue(SwitchyardConfig.read(Map.of("cluster", "blue", "ingestion-url", "http://proxy/ingest", "secret", " ")::get).isEmpty());
    }

    @Test
    void completeOptionsWithDefaultTimeout() {
        SwitchyardConfig config = SwitchyardConfig.read(Map.of("cluster", "green", "ingestion-url", "http://proxy/ingest", "secret", "s")::get).orElseThrow();
        assertEquals(ClusterName.GREEN, config.cluster());
        assertEquals(Duration.ofMillis(300), config.dispatchTimeout());
    }
}
