// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * The end-to-end scenario of the walking skeleton (R-E2E-1): a session survives the switch to {@code GREEN} and the rollback to {@code BLUE}.
 * <p>
 * {@code GREEN} boots late, so the scenario replaces the shared {@code GREEN} with a fresh clone (D-12); the fresh {@code GREEN}
 * stays for the following tests.
 */
class EndToEndIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void sessionSurvivesTheSwitchToGreenAndTheRollbackToBlue() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blueNode = environment.blueNode();
        Secrets secrets = environment.secrets();
        String clientSecret = secrets.clientSecret();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());

        // Steps 1 to 3: the proxy and BLUE run, GREEN does not, and the database clone is ready for it.
        assertEquals("BLUE", proxy.status().get("mode").asText());
        environment.stopGreen();
        Await.until(TIMEOUT, "the proxy sees GREEN as not ready", () -> !proxy.status().get("targets").get("GREEN").get("ready").asBoolean());
        environment.cloneBlueDatabase();

        // Step 4
        JsonNode tokens = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        JsonNode toGreen = proxy.status().get("targets").get("GREEN");
        assertTrue(toGreen.get("pending").asLong() > 0, "the login's batches are queued for GREEN before the login completes");
        assertFalse(toGreen.get("ready").asBoolean(), "GREEN is not running");

        // Step 5
        KeycloakNode greenNode = environment.startGreen();
        String userId = blueNode.admin().get(REALM_PATH + "/users?exact=true&username=" + SwitchyardEnvironment.USERNAME).get(0).get("id").asText();
        Await.until(TIMEOUT, "the session " + sid + " on GREEN", () -> session(greenNode, userId, sid) != null);
        awaitNoBacklog();

        // Step 6
        proxy.cutover("DRAINING_TO_GREEN");
        proxy.cutover("GREEN");

        // Steps 7 and 9: GREEN's clock runs ahead (D-11), so the refresh moves the last refresh time without waiting.
        long lastAccessBefore = session(blueNode, userId, sid).get("lastAccess").asLong();
        greenNode.setTimeOffset(10);
        try {
            JsonNode refreshed = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(refreshed.get("access_token").asText()).get("sid").asText());
            assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
            tokens = refreshed;
            long lastAccessAfter = session(blueNode, userId, sid).get("lastAccess").asLong();
            assertTrue(lastAccessAfter > lastAccessBefore, "BLUE has the later last refresh time when the response arrives");

            // Step 8
            String code = Browser.codeOf(browser.authorizeWithSso());
            assertNotNull(code, "GREEN issues a code without a login form");
        } finally {
            greenNode.setTimeOffset(0);
        }

        // Step 10
        awaitNoBacklog();
        proxy.cutover("DRAINING_TO_BLUE");
        proxy.cutover("BLUE");

        // Step 11
        JsonNode rolledBack = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(rolledBack.get("refresh_token").asText()).get("sid").asText());

        // Step 12
        browser.logout(rolledBack.get("refresh_token").asText(), clientSecret);
        Await.until(TIMEOUT, "the session " + sid + " gone from GREEN", () -> session(greenNode, userId, sid) == null);

        // Step 13
        awaitNoBacklog();
        for (String target : new String[] {"BLUE", "GREEN"}) {
            assertEquals(0, proxy.status().get("targets").get(target).get("failed").asLong(), "failed batches for " + target);
        }
        E2eSettings settings = E2eSettings.load();
        assertEquals(settings.keycloakBaselineVersion(), proxy.status().get("targets").get("BLUE").get("keycloakVersion").asText());
        assertEquals(settings.keycloakLatestVersion(), proxy.status().get("targets").get("GREEN").get("keycloakVersion").asText());
    }
}
