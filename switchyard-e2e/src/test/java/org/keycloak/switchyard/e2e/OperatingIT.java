// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.accepted;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Operating switchyard between upgrades (D-81): it sleeps until an operator wakes it, sleeping removes the capture record and the ended cycle's
 * entries, a clone inherits it,
 * and a replaced proxy keeps its mode from the state file.
 * It carries the end-to-end scenario of the walking skeleton (R-E2E-1): a session from a login while {@code GREEN} is not running
 * survives the switch to {@code GREEN} and the rollback to {@code BLUE}.
 * <p>
 * The scenario replaces the shared {@code GREEN} with a fresh clone and restarts the proxy; it leaves the environment in mode
 * {@code BLUE} with both clusters recording.
 */
class OperatingIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RECEIPTS = "SELECT count(*) FROM switchyard_receipt";
    private static final String CAPTURE_RECORDS = "SELECT count(*) FROM server_config WHERE server_config_key = 'switchyard.capture'";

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

        // Step 1: before the environment woke switchyard, the controller's first use committed a sleeping decision on BLUE (R-PRX-157).
        JsonNode beforeWaking = environment.statusBeforeWaking();
        JsonNode blueBefore = beforeWaking.get("targets").get("BLUE").get("capture");
        assertEquals("SLEEPING", blueBefore.get("state").asText());
        assertTrue(blueBefore.get("stored").asBoolean(), "BLUE stores the first decision before waking");
        assertEquals("SLEEPING", beforeWaking.path("capture").asText(), "the first decision sleeps");

        // Step 2: asleep, a login creates no batch.
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        createUser(environment.blueNode());
        awaitDelivered();
        assertTrue(Long.parseLong(environment.queryGreenDatabase(RECEIPTS).strip()) > 0, "GREEN holds the receipt of the user");
        JsonNode slept = controller.capture("SLEEPING");
        assertEquals("SLEEPING", slept.get("capture").asText());
        awaitState(environment.blueNode(), "SLEEPING");
        awaitState(environment.greenNode(), "SLEEPING");
        // R-CAP-28: the sleep is a decision of its own, stored on the serving cluster and copied to the other, and it ends the epoch
        JsonNode asleep = report(environment.blueNode());
        assertTrue(asleep.get("stored").asBoolean(), "the sleep is stored as a decision");
        assertFalse(asleep.get("record").hasNonNull("recordingEpoch"), () -> "the sleep ends the recording epoch: " + asleep);
        assertEquals("0", environment.queryBlueDatabase(CAPTURE_RECORDS).strip(), "no capture record in SERVER_CONFIG");
        // R-SPI-85: the sleep ends the cycle, and the extension removes its entries; CycleStoreTest has the dead letters and a late commit
        Await.until(TIMEOUT, "GREEN's receipts removed", () -> "0".equals(environment.queryGreenDatabase(RECEIPTS).strip()));
        long toGreen = accepted("GREEN");
        long toBlue = accepted("BLUE");
        new Browser(proxy.publicUrl(), proxy.publicUrl()).login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        assertEquals(toGreen, accepted("GREEN"), "no batch for GREEN while asleep");
        assertEquals(toBlue, accepted("BLUE"), "no batch for BLUE while asleep");

        // R-CAP-25, R-CAP-27: a wake records only on the serving cluster; the running GREEN stays asleep until a clone replaces it
        controller.capture("RECORDING");
        awaitState(environment.blueNode(), "RECORDING");
        assertEquals("SLEEPING", report(environment.greenNode()).get("record").get("state").asText(), "the wake does not reach GREEN");

        // Step 3: GREEN does not run, and its database is a fresh clone; awake, a login is queued for GREEN before it completes (R-E2E-1 steps 1 to 4).
        awaitDelivered();
        environment.stopGreen();
        Await.until(TIMEOUT, "the proxy sees GREEN as not ready", () -> !controller.status().get("targets").get("GREEN").get("ready").asBoolean());
        environment.awaitCloneReady();
        environment.cloneBlueDatabase();
        JsonNode tokens = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        assertTrue(accepted("GREEN") > toGreen, "the login is queued for GREEN once awake");
        assertTrue(controller.status().get("targets").get("GREEN").get("pending").asLong() > 0, "the login's batches wait for GREEN");

        // Step 4: GREEN boots late, catches up, and the clone inherits the record that BLUE stored when it woke.
        KeycloakNode greenNode = environment.startGreen();
        JsonNode blueRecord = report(environment.blueNode()).get("record");
        JsonNode greenReport = report(greenNode);
        assertTrue(greenReport.get("stored").asBoolean());
        assertEquals("RECORDING", greenReport.get("record").get("state").asText());
        assertEquals(blueRecord.get("storedAt").asLong(), greenReport.get("record").get("storedAt").asLong(), "the record of the clone, not a push");

        // Step 5: cut over; the session from step 3 works on GREEN, and SSO issues a code without a login form (R-E2E-1 steps 5 to 9).
        String userId = environment.blueNode().admin().get(REALM_PATH + "/users?exact=true&username=" + SwitchyardEnvironment.USERNAME)
                .get(0).get("id").asText();
        Await.until(TIMEOUT, "the session " + sid + " on GREEN", () -> session(greenNode, userId, sid) != null);
        Await.until(TIMEOUT, "the proxy sees GREEN recording",
                () -> "RECORDING".equals(controller.status().get("targets").get("GREEN").get("capture").path("state").asText()));
        awaitDelivered();
        controller.cutover("GREEN");
        // GREEN's clock runs ahead (D-11), so the refresh moves the last refresh time without waiting.
        long lastAccessBefore = session(environment.blueNode(), userId, sid).get("lastAccess").asLong();
        greenNode.setTimeOffset(10);
        try {
            tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("access_token").asText()).get("sid").asText());
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());
            awaitDelivered();
            assertTrue(session(environment.blueNode(), userId, sid).get("lastAccess").asLong() > lastAccessBefore,
                    "BLUE has the later last refresh time");
            assertNotNull(Browser.codeOf(browser.authorizeWithSso()), "GREEN issues a code without a login form");
        } finally {
            greenNode.setTimeOffset(0);
            controller.awaitClockAgreement();
        }

        // Step 6: a new proxy with the state file keeps mode GREEN.
        awaitDelivered();
        ControllerNode restarted = environment.restartController();
        assertEquals(controller.managementUrl(), restarted.managementUrl(), "the same host port, so the clusters' hostname still matches");
        Await.until(TIMEOUT, "both clusters report to the restarted controller", () -> {
            JsonNode targets = restarted.status().path("targets");
            return java.util.stream.Stream.of("BLUE", "GREEN").allMatch(cluster -> {
                JsonNode nodes = targets.path(cluster).path("nodes");
                return !nodes.isEmpty() && nodes.valueStream().noneMatch(node -> node.path("silent").asBoolean());
            });
        });
        JsonNode status = restarted.status();
        assertEquals("GREEN", status.get("mode").asText());
        assertEquals("RECORDING", status.get("capture").asText());
        // R-STA-16, R-CAP-18: the timeline of the sleep and the wake survives the restart
        assertTrue(status.hasNonNull("captureSince"), "the status shows since when Switchyard records");
        var captureChanges = new java.util.ArrayList<String>();
        status.get("timeline").get("entries").forEach(entry -> {
            if ("CAPTURE".equals(entry.get("kind").asText())) {
                captureChanges.add(entry.get("to").asText());
            }
        });
        assertTrue(captureChanges.contains("SLEEPING") && captureChanges.lastIndexOf("RECORDING") > captureChanges.indexOf("SLEEPING"),
                "the timeline shows the sleep and then the wake: " + captureChanges);
        // R-STA-6: the versions come with the capture reports, before the new proxy carries a batch
        E2eSettings versions = E2eSettings.load();
        Await.until(TIMEOUT, "the restarted proxy names both versions",
                () -> versions.blueVersion().equals(restarted.status().get("targets").get("BLUE").path("keycloakVersion").asText())
                        && versions.greenVersion().equals(restarted.status().get("targets").get("GREEN").path("keycloakVersion").asText()));
        awaitDelivered();
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());

        // Step 7: neither the cluster that the mode routes to nor a cluster that is ready can be purged (R-PRX-38).
        var purgeGreen = restarted.purge("GREEN");
        assertEquals(409, purgeGreen.statusCode());
        assertTrue(purgeGreen.body().contains("\"reason\"") && purgeGreen.body().contains("\"next\""), purgeGreen.body());
        assertEquals(409, restarted.purge("BLUE").statusCode());

        // Step 8: back to BLUE, where the session still works, and its logout reaches GREEN (R-E2E-1 steps 10 to 13).
        awaitDelivered();
        restarted.cutover("BLUE");
        tokens = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());
        browser.logout(tokens.get("refresh_token").asText(), clientSecret);
        Await.until(TIMEOUT, "the session " + sid + " gone from GREEN", () -> session(greenNode, userId, sid) == null);
        awaitDelivered();
        JsonNode targets = restarted.status().get("targets");
        for (String target : new String[] {"BLUE", "GREEN"}) {
            assertEquals(0, targets.get(target).get("failed").asLong(), "failed batches for " + target);
        }
        E2eSettings settings = E2eSettings.load();
        assertEquals(settings.blueVersion(), targets.get("BLUE").get("keycloakVersion").asText());
        assertEquals(settings.greenVersion(), targets.get("GREEN").get("keycloakVersion").asText());
        String proxyVersion = restarted.status().get("proxyVersion").asText();
        assertEquals(proxyVersion, targets.get("BLUE").get("switchyardVersion").asText(), "the extension comes from the proxy's build");
        assertEquals(proxyVersion, targets.get("GREEN").get("switchyardVersion").asText());
    }

    // leaves the shared environment in mode BLUE with both clusters recording, also after a failure
    private static void restore() {
        ControllerNode controller = environment.controller();
        JsonNode status = controller.status();
        if (!"RECORDING".equals(status.path("capture").asText())) {
            controller.capture("RECORDING");
            // a new epoch needs a new clone (R-CAP-28)
            if (environment.greenNode() != null) {
                environment.stopGreen();
            }
        }
        switch (status.get("mode").asText()) {
            case "GREEN", "DRAINING_TO_GREEN", "DRAINING_TO_BLUE" -> controller.cutover("BLUE");
            default -> {
            }
        }
        if (environment.greenNode() == null) {
            environment.awaitCloneReady();
            environment.cloneBlueDatabase();
            environment.startGreen();
        }
    }

    private static void awaitState(KeycloakNode node, String state) {
        Await.until(TIMEOUT, node.name() + " reports " + state, () -> state.equals(report(node).get("record").get("state").asText()));
    }

    private static JsonNode report(KeycloakNode node) {
        return report(node, null);
    }

    private static JsonNode report(KeycloakNode node, String body) {
        try {
            return JSON.readTree(SharedEnvironment.capture(node, "master", environment.secrets().switchyardSecret(), body).body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
