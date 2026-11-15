// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * The end-to-end scenario of the walking skeleton (R-E2E-1): a session survives the switch to {@code NEW} and the rollback to {@code OLD}.
 */
class EndToEndIT {

    private static final Duration TIMEOUT = Duration.ofMinutes(2);
    private static final String REALM_PATH = "/" + SwitchyardEnvironment.REALM;

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(() -> environment == null ? "no environment" : environment.diagnostics());

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy();
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    void sessionSurvivesTheSwitchToNewAndTheRollbackToOld() {
        ProxyNode proxy = environment.proxy();
        KeycloakNode oldNode = environment.oldNode();
        Secrets secrets = environment.secrets();
        String clientSecret = secrets.clientSecret();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());

        // Steps 1 to 3 are the environment: the proxy and OLD run, NEW does not, and the database clone is ready for it.
        assertEquals("OLD", proxy.status().get("mode").asText());
        environment.cloneOldDatabase();

        // Step 4
        JsonNode tokens = browser.login(SwitchyardEnvironment.USERNAME, secrets.userPassword(), clientSecret);
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
        JsonNode toNew = proxy.status().get("targets").get("NEW");
        assertTrue(toNew.get("pending").asLong() > 0, "the login's batches are queued for NEW before the login completes");
        assertFalse(toNew.get("ready").asBoolean(), "NEW is not running");
        assertEquals(0, toNew.get("delivered").asLong());

        // Step 5
        KeycloakNode newNode = environment.startNew();
        String userId = oldNode.admin().get(REALM_PATH + "/users?exact=true&username=" + SwitchyardEnvironment.USERNAME).get(0).get("id").asText();
        Await.until(TIMEOUT, "the session " + sid + " on NEW", () -> session(newNode, userId, sid) != null);
        awaitNoBacklog(proxy);

        // Step 6
        proxy.cutover("DRAINING_TO_NEW");
        proxy.cutover("NEW");

        // Steps 7 and 9: NEW's clock runs ahead (D-11), so the refresh moves the last refresh time without waiting.
        long lastAccessBefore = session(oldNode, userId, sid).get("lastAccess").asLong();
        newNode.setTimeOffset(10);
        try {
            JsonNode refreshed = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(refreshed.get("access_token").asText()).get("sid").asText());
            assertEquals(sid, Browser.claims(refreshed.get("refresh_token").asText()).get("sid").asText());
            tokens = refreshed;
            long lastAccessAfter = session(oldNode, userId, sid).get("lastAccess").asLong();
            assertTrue(lastAccessAfter > lastAccessBefore, "OLD has the later last refresh time when the response arrives");

            // Step 8
            String code = Browser.codeOf(browser.authorizeWithSso());
            assertNotNull(code, "NEW issues a code without a login form");
        } finally {
            newNode.setTimeOffset(0);
        }

        // Step 10
        awaitNoBacklog(proxy);
        proxy.cutover("DRAINING_TO_OLD");
        proxy.cutover("OLD");

        // Step 11
        JsonNode rolledBack = browser.refresh(tokens.get("refresh_token").asText(), clientSecret);
        assertEquals(sid, Browser.claims(rolledBack.get("refresh_token").asText()).get("sid").asText());

        // Step 12
        browser.logout(rolledBack.get("refresh_token").asText(), clientSecret);
        Await.until(TIMEOUT, "the session " + sid + " gone from NEW", () -> session(newNode, userId, sid) == null);

        // Step 13
        awaitNoBacklog(proxy);
        for (String target : new String[] {"OLD", "NEW"}) {
            assertEquals(0, proxy.status().get("targets").get(target).get("failed").asLong(), "failed batches for " + target);
        }
    }

    private static void awaitNoBacklog(ProxyNode proxy) {
        Await.until(TIMEOUT, "no pending or in-flight batches", () -> {
            JsonNode targets = proxy.status().get("targets");
            for (String target : new String[] {"OLD", "NEW"}) {
                JsonNode stats = targets.get(target);
                if (!stats.get("ready").asBoolean() || stats.get("pending").asLong() != 0 || stats.get("inFlight").asLong() != 0) {
                    return false;
                }
            }
            return true;
        });
    }

    private static JsonNode session(KeycloakNode node, String userId, String sid) {
        JsonNode sessions = node.admin().get(REALM_PATH + "/users/" + userId + "/sessions");
        for (JsonNode session : sessions) {
            if (session.get("id").asText().equals(sid)) {
                return session;
            }
        }
        return null;
    }
}
