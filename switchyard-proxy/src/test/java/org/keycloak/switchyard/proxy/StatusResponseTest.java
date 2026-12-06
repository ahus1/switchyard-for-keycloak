// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;

/** What the status shows of the route (R-STA-28). */
class StatusResponseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode node(CaptureRoute route, Boolean peerReachable) {
        return mapper.valueToTree(new StatusResponse.Node("a", CaptureState.RECORDING, route, peerReachable, "kc", null, List.of(), null, false));
    }

    @Test
    void showsTheRouteOfANodeAndWhetherItReachesTheOtherCluster() {
        JsonNode node = node(CaptureRoute.DIRECT, true);
        assertEquals("direct", node.path("route").asText());
        assertEquals(true, node.path("peerReachable").asBoolean());
    }

    @Test
    void leavesOutTheReachabilityUntilTheNodeChecked() {
        JsonNode node = node(CaptureRoute.PROXY, null);
        assertEquals("proxy", node.path("route").asText());
        assertFalse(node.has("peerReachable"));
    }
}
