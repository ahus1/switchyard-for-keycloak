// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Operating switchyard between upgrades (D-81): it sleeps until an operator wakes it, a clone inherits the capture record,
 * and a replaced proxy keeps its mode from the state file.
 * <p>
 * The scenario replaces the shared {@code GREEN} with a fresh clone and restarts the proxy; it leaves the environment in mode
 * {@code BLUE} with both clusters recording.
 */
class OperatingIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void sleepWakeCloneCutoverAndRestartTheProxy() {
        try {
            scenario();
        } finally {
            restore();
        }
    }

    private void scenario() {
        Secrets secrets = environment.secrets();
        String clientSecret = secrets.clientSecret();

        // Step 1: before the environment woke switchyard, BLUE slept without a record, and the proxy without a state file knew no state.
        JsonNode beforeWaking = environment.statusBeforeWaking();
        JsonNode blueBefore = beforeWaking.get("targets").get("BLUE").get("capture");
        assertEquals("SLEEPING", blueBefore.get("state").asText());
        assertFalse(blueBefore.get("stored").asBoolean(), "no capture record before waking");
        assertTrue(beforeWaking.path("capture").isMissingNode(), "the desired state is unknown while GREEN is not running and BLUE sleeps");

        // Step 2: asleep, a login creates no batch; awake, it is queued for GREEN.
        ProxyNode proxy = environment.proxy();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        awaitNoBacklog();
        JsonNode slept = proxy.capture("SLEEPING");
        assertEquals("SLEEPING", slept.get("capture").asText());
        awaitState(environment.blueNode(), "SLEEPING");
        awaitState(environment.greenNode(), "SLEEPING");
        long toGreen = accepted("GREEN");
        long toBlue = accepted("BLUE");
        new Browser(proxy.publicUrl(), proxy.publicUrl()).login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        assertEquals(toGreen, accepted("GREEN"), "no batch for GREEN while asleep");
        assertEquals(toBlue, accepted("BLUE"), "no batch for BLUE while asleep");

        proxy.capture("RECORDING");
        awaitState(environment.blueNode(), "RECORDING");
        awaitState(environment.greenNode(), "RECORDING");
        JsonNode tokens = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        assertTrue(accepted("GREEN") > toGreen, "the login is queued for GREEN once awake");

        // Step 3: a fresh clone inherits the record that BLUE stored when it woke.
        awaitNoBacklog();
        environment.stopGreen();
        Await.until(TIMEOUT, "the proxy sees GREEN as not ready", () -> !proxy.status().get("targets").get("GREEN").get("ready").asBoolean());
        environment.cloneBlueDatabase();
        KeycloakNode greenNode = environment.startGreen();
        JsonNode blueRecord = report(environment.blueNode()).get("record");
        JsonNode greenReport = report(greenNode);
        assertTrue(greenReport.get("stored").asBoolean());
        assertEquals("RECORDING", greenReport.get("record").get("state").asText());
        assertEquals(blueRecord.get("storedAt").asLong(), greenReport.get("record").get("storedAt").asLong(), "the record of the clone, not a push");

        // Step 4: cut over; the session from step 2 works on GREEN.
        String userId = environment.blueNode().admin().get(REALM_PATH + "/users?exact=true&username=" + SwitchyardEnvironment.USERNAME)
                .get(0).get("id").asText();
        Await.until(TIMEOUT, "the session " + sid + " on GREEN", () -> session(greenNode, userId, sid) != null);
        Await.until(TIMEOUT, "the proxy sees GREEN recording",
                () -> "RECORDING".equals(proxy.status().get("targets").get("GREEN").get("capture").path("state").asText()));
        awaitNoBacklog();
        proxy.cutover("DRAINING_TO_GREEN");
        proxy.cutover("GREEN");
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());

        // Step 5: a new proxy with the state file keeps mode GREEN.
        awaitNoBacklog();
        ProxyNode restarted = environment.restartProxy();
        assertEquals(proxy.publicUrl(), restarted.publicUrl(), "the same host port, so the clusters' hostname still matches");
        JsonNode status = restarted.status();
        assertEquals("GREEN", status.get("mode").asText());
        assertEquals("RECORDING", status.get("capture").asText());
        awaitNoBacklog();
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());

        // Step 6: neither the cluster that the mode routes to nor a cluster that is ready can be purged (R-PRX-38).
        assertEquals(409, restarted.purge("GREEN").statusCode());
        assertEquals(409, restarted.purge("BLUE").statusCode());

        // Step 7: back to BLUE, where the session still works.
        awaitNoBacklog();
        restarted.cutover("DRAINING_TO_BLUE");
        restarted.cutover("BLUE");
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());
        browser.logout(tokens.get("refresh_token").asText(), clientSecret);
        awaitNoBacklog();
    }

    // leaves the shared environment in mode BLUE with both clusters recording, also after a failure
    private static void restore() {
        ProxyNode proxy = environment.proxy();
        JsonNode status = proxy.status();
        if (!"RECORDING".equals(status.path("capture").asText())) {
            proxy.capture("RECORDING");
        }
        switch (status.get("mode").asText()) {
            case "GREEN" -> {
                proxy.cutover("DRAINING_TO_BLUE");
                proxy.cutover("BLUE");
            }
            case "DRAINING_TO_GREEN", "DRAINING_TO_BLUE" -> proxy.cutover("BLUE");
            default -> {
            }
        }
        if (environment.greenNode() == null) {
            environment.cloneBlueDatabase();
            environment.startGreen();
        }
    }

    private static void awaitState(KeycloakNode node, String state) {
        Await.until(TIMEOUT, node.name() + " reports " + state, () -> state.equals(report(node).get("record").get("state").asText()));
    }

    private static JsonNode report(KeycloakNode node) {
        try {
            return JSON.readTree(SharedEnvironment.capture(node, "master", environment.secrets().switchyardSecret(), null).body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
