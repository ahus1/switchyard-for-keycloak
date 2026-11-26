// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * A spill of the unserved cluster's queue end to end (R-TST-8, A-76): the proxy, with a memory size of {@code 16K}, reaches {@code GREEN} through a relay
 * that the test cuts, so {@code GREEN} keeps running and accepts writes past the proxy while it is behind its spill (D-231).
 * <p>
 * Only the Maven profile {@code extended} runs it (D-50).
 */
class SpillIT {

    private static final int MAX_SIGN_INS = 300;

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithRelayToGreen(Map.of("SWITCHYARD_QUEUE_MEMORY_SIZE", "16K"));
        environment.cloneBlueDatabase();
        environment.startGreen();
        awaitDelivered(environment);
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void writesOfAClusterBehindItsSpillConvergeOnceItCatchesUp() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser signingIn = createUser(blue);
        TestUser updated = createUser(blue);
        TestUser signedOut = createUser(blue);
        TestUser deleted = createUser(blue);
        String signedOutSid = sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(signedOut.username(), signedOut.password(), clientSecret));
        awaitDelivered(environment);
        assertNotNull(session(green, signedOut.id(), signedOutSid), "the session on GREEN before the spill");
        assertNotNull(green.admin().get(REALM_PATH + "/users/" + deleted.id()), "the user on GREEN before the spill");

        // 1. GREEN is unserved in mode BLUE; with the relay cut, its batches stay in the queue until it spills
        environment.relayToGreen(false);
        Await.until(TIMEOUT, "the proxy counts GREEN as not ready", () -> !green(proxy).get("ready").asBoolean());
        List<String> spilledSids = new ArrayList<>();
        while (!spill(proxy).get("spilling").asBoolean()) {
            assertTrue(spilledSids.size() < MAX_SIGN_INS, "GREEN's queue spills after " + MAX_SIGN_INS + " sign-ins: " + spill(proxy));
            spilledSids.add(sid(new Browser(environment.publicUrl(), environment.publicUrl()).login(signingIn.username(), signingIn.password(), clientSecret)));
        }

        // 2. writes on GREEN past the proxy, while GREEN is behind its spill
        String updatedPath = REALM_PATH + "/users/" + updated.id();
        ObjectNode representation = (ObjectNode) green.admin().get(updatedPath);
        representation.put("firstName", "Behind");
        green.admin().put(updatedPath, representation);
        green.admin().delete(REALM_PATH + "/sessions/" + signedOutSid);
        green.admin().delete(REALM_PATH + "/users/" + deleted.id());
        Await.until(TIMEOUT, "BLUE applies the sign-out and the delete that GREEN forwarded",
                () -> session(blue, signedOut.id(), signedOutSid) == null && blue.admin().get(REALM_PATH + "/users/" + deleted.id()) == null);
        Await.until(TIMEOUT, "the proxy parks the key of the update", () -> spill(proxy).get("parkedKeys").asLong() > 0);
        assertEquals("Test", blue.admin().get(updatedPath).get("firstName").asText(), "BLUE waits for the resync of the parked update");

        // 3. a cutover toward a cluster whose queue spills is refused
        HttpResponse<String> cutover = proxy.requestCutover("GREEN");
        assertEquals(409, cutover.statusCode(), cutover.body());
        assertTrue(cutover.body().contains("BACKLOG_SPILLED"), cutover.body());

        // 4. GREEN reads its spill back, catches up, and resyncs the parked key
        environment.relayToGreen(true);
        Await.until(TIMEOUT, "GREEN has caught up with its spill and its parked keys", () -> {
            JsonNode spill = spill(proxy);
            return !spill.get("spilling").asBoolean() && !spill.get("behindSpill").asBoolean() && spill.get("parkedKeys").asLong() == 0
                    && !spill.get("resyncRunning").asBoolean();
        });
        awaitDelivered(environment);

        // 5. both clusters agree
        JsonNode spill = spill(proxy);
        assertEquals(0, spill.get("lostBatches").asLong(), spill.toString());
        assertEquals(0, spill.get("lostKeys").asLong(), spill.toString());
        for (String sid : spilledSids) {
            assertNotNull(session(green, signingIn.id(), sid), "a session of a spilled batch on GREEN: " + sid);
        }
        for (KeycloakNode node : List.of(blue, green)) {
            assertEquals("Behind", node.admin().get(updatedPath).get("firstName").asText(), "the update on " + node.name());
            assertNull(session(node, signedOut.id(), signedOutSid), "the signed-out session on " + node.name());
            assertNull(node.admin().get(REALM_PATH + "/users/" + deleted.id()), "the deleted user on " + node.name());
        }
        HttpResponse<String> retried = proxy.requestCutover("GREEN");
        assertFalse(retried.body().contains("BACKLOG_SPILLED"), retried.body());
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static JsonNode green(ProxyNode proxy) {
        return proxy.status().get("targets").get("GREEN");
    }

    private static JsonNode spill(ProxyNode proxy) {
        return green(proxy).get("spill");
    }
}
