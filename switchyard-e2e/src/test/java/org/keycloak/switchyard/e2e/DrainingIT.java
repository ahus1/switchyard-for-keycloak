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
 * The draining split (R-E2E-2): while in {@code DRAINING_TO_NEW}, a flow started on {@code OLD} completes there, and
 * everything else reaches {@code NEW}.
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
    void flowStartedOnOldBeforeTheSwitchCompletesOnOld() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.oldNode());
        assertEquals("OLD", proxy.status().get("mode").asText());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-old"), "the flow cookie names OLD: " + browser.cookie(AUTH_SESSION_ID));

        awaitNoBacklog();
        proxy.cutover("DRAINING_TO_NEW");
        try {
            String location = browser.submitLoginForm(user.username(), user.password());
            String code = Browser.codeOf(location);
            assertNotNull(code, "OLD completes the flow it started: " + location);
            assertTrue(code.startsWith("sy-old~"), "the code names OLD: " + code);

            // Without cookies, only the code's marker routes the request; OLD accepts the code only without the marker.
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
            assertNotNull(session(environment.oldNode(), user.id(), sid), "the session on OLD");

            Browser other = new Browser(proxy.publicUrl(), proxy.publicUrl());
            other.openLoginForm();
            assertTrue(other.cookie(AUTH_SESSION_ID).endsWith("~sy-new"), "a request without flow cookies reaches NEW: " + other.cookie(AUTH_SESSION_ID));
        } finally {
            awaitNoBacklog();
            proxy.cutover("OLD");
        }
    }
}
