// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.keycloak.common.Version;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.NodeReport.CacheCluster;
import org.keycloak.switchyard.common.NodeReport.View;
import org.keycloak.switchyard.spi.capture.NodeReporter.Membership;
import org.keycloak.switchyard.spi.capture.NodeReporter.Row;

class NodeReporterTest {

    private static final Membership MEMBER = new Membership("blue-0", "blue", new View("3", List.of("blue-0", "blue-1")));

    @Test
    void groupsFreshRowsByCacheClusterAndIgnoresStaleOnes() {
        List<Row> rows = List.of(new Row("blue-1", "blue", 100L), new Row("blue-0", "blue", 95L), new Row("other-0", "other", 90L),
                new Row("gone-0", "other", 89L), new Row("old-0", "blue", null));

        assertEquals(List.of(new CacheCluster("blue", List.of("blue-0", "blue-1")), new CacheCluster("other", List.of("other-0"))),
                NodeReporter.cacheClusters(rows, 90, MEMBER));
    }

    @Test
    void reportsOnlyItsOwnCacheClusterWithoutFreshRowsOrTheColumn() {
        List<CacheCluster> own = List.of(new CacheCluster("blue", List.of("blue-0", "blue-1")));

        assertEquals(own, NodeReporter.cacheClusters(null, 90, MEMBER));
        assertEquals(own, NodeReporter.cacheClusters(List.of(new Row("old-0", "blue", 10L)), 90, MEMBER));
        assertEquals(List.of(), NodeReporter.cacheClusters(List.of(), 90, new Membership("local", null, new View(null, List.of("local")))));
    }

    // R-STA-9, R-STA-10: the proxy refuses a node of another release by this version
    @Test
    void theFactsCarryTheVersionOfTheExtensionsBuild() {
        NodeReport.Facts facts = NodeReporter.facts("key", 300, Map.of(), List.of(), 5_000);

        assertEquals(System.getProperty("switchyard.build-version"), facts.switchyardVersion());
        assertEquals(Version.VERSION, facts.keycloakVersion());
        assertEquals(5_000, facts.directApplyWindowMillis());
    }

    @Test
    void probesThePeerWhenTheRouteChangesAndWhileRecording() {
        assertTrue(NodeReporter.shouldProbePeer(CaptureState.SLEEPING, CaptureRoute.DIRECT, CaptureRoute.PROXY));
        assertTrue(NodeReporter.shouldProbePeer(CaptureState.RECORDING, CaptureRoute.DIRECT, CaptureRoute.DIRECT));
        assertFalse(NodeReporter.shouldProbePeer(CaptureState.SLEEPING, CaptureRoute.DIRECT, CaptureRoute.DIRECT));
    }
}
