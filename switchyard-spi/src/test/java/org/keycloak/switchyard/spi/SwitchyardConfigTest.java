// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        assertEquals(100, config.resyncMaxEntries());
    }

    @Test
    void resyncMaxEntriesIsConfigurableAndPositive() {
        assertEquals(5, SwitchyardConfig.read(Map.of("cluster", "blue", "ingestion-url", "http://proxy/ingest", "secret", "s",
                "resync-max-entries", "5")::get).orElseThrow().resyncMaxEntries());
        assertThrows(IllegalArgumentException.class, () -> SwitchyardConfig.read(Map.of("cluster", "blue", "ingestion-url", "http://proxy/ingest",
                "secret", "s", "resync-max-entries", "0")::get));
    }
}
