// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitNoBacklog;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The draining split (R-E2E-2): while in {@code DRAINING_TO_GREEN}, a flow started on {@code BLUE} completes there, and
 * everything else, including a new flow with that flow's cookie, reaches {@code GREEN}.
 */
class DrainingIT {

    private static final String AUTH_SESSION_ID = "AUTH_SESSION_ID";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void flowStartedOnBlueBeforeTheSwitchCompletesOnBlue() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        assertEquals("BLUE", proxy.status().get("mode").asText());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-blue"), "the flow cookie names BLUE: " + browser.cookie(AUTH_SESSION_ID));
        Browser stale = new Browser(proxy.publicUrl(), proxy.publicUrl());
        stale.openLoginForm();

        awaitNoBacklog();
        proxy.cutover("DRAINING_TO_GREEN");
        try {
            String location = browser.submitLoginForm(user.username(), user.password());
            String code = Browser.codeOf(location);
            assertNotNull(code, "BLUE completes the flow it started: " + location);
            assertTrue(code.startsWith("sy-blue~"), "the code names BLUE: " + code);

            // Without cookies, only the code's marker routes the request; BLUE accepts the code only without the marker.
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertNotNull(session(environment.blueNode(), user.id(), sid), "the session on BLUE");

            Browser other = new Browser(proxy.publicUrl(), proxy.publicUrl());
            other.openLoginForm();
            assertTrue(other.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "a request without flow cookies reaches GREEN: " + other.cookie(AUTH_SESSION_ID));

            // The cookie outlives its flow, so a new flow with the cookie of a flow started on BLUE reaches GREEN.
            stale.openLoginForm();
            assertTrue(stale.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "a new flow reaches GREEN: " + stale.cookie(AUTH_SESSION_ID));
        } finally {
            awaitNoBacklog();
            proxy.cutover("BLUE");
        }
    }
}
