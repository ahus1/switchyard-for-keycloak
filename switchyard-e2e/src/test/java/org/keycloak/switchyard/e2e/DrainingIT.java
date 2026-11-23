// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The draining split (R-E2E-2): while in {@code DRAINING_TO_GREEN}, a flow started on {@code BLUE} completes there, and
 * everything else, including a new flow with that flow's cookie, reaches {@code GREEN}.
 * A request for {@code GREEN} drains, closes and switches by itself; the closing step waits for a request that a held dispatch keeps in flight to {@code BLUE}.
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

        awaitDelivered();
        proxy.cutover("GREEN", Duration.ofMinutes(10));
        try {
            HttpResponse<String> drainingMode = proxy.requestCutover("DRAINING_TO_GREEN");
            assertEquals(400, drainingMode.statusCode(), drainingMode.body());
            assertTrue(drainingMode.body().contains("request GREEN instead"), drainingMode.body());

            String location = browser.submitLoginForm(user.username(), user.password());
            String code = Browser.codeOf(location);
            assertNotNull(code, "BLUE completes the flow it started: " + location);
            assertTrue(code.endsWith("~sy-blue"), "the code names BLUE: " + code);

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
            awaitDelivered();
            proxy.cutover("BLUE");
        }
    }

    // scenario step 4: the drain ends by itself, a login started on BLUE finishes on BLUE during it and one still open afterwards restarts on GREEN
    @Test
    void aDrainClosesAndSwitchesWithoutAFurtherRequest() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser during = new Browser(proxy.publicUrl(), proxy.publicUrl());
        during.openLoginForm();
        Browser late = new Browser(proxy.publicUrl(), proxy.publicUrl());
        late.openLoginForm();
        awaitDelivered();

        try {
            proxy.cutover("GREEN", Duration.ofSeconds(5));
            assertEquals("DRAINING_TO_GREEN", proxy.status().get("mode").asText());
            String code = Browser.codeOf(during.submitLoginForm(user.username(), user.password()));
            assertTrue(code.endsWith("~sy-blue"), "BLUE completes the login that it started: " + code);
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

            proxy.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
            assertTrue(timelineKinds(proxy).contains("CLOSING"), "the timeline shows the closing step");
            assertTrue(proxy.status().path("cutover").isMissingNode(), "no switch in progress");

            late.openLoginForm();
            assertTrue(late.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "the login that was open restarts on GREEN: " + late.cookie(AUTH_SESSION_ID));
        } finally {
            proxy.cutover("BLUE");
        }
    }

    @Test
    void aHeldDispatchOfARequestToBlueDelaysTheSwitch() {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        proxy.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = null;
        try {
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            lock = holdInDatabase(environment::queryBlueDatabase,
                    "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "2.5");
            CompletableFuture<JsonNode> redeemed = CompletableFuture.supplyAsync(
                    () -> new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret));
            Await.until(Duration.ofSeconds(10), "the request in flight to BLUE", () -> proxy.status().path("cutover").path("requestsInFlight").asLong() >= 1);

            proxy.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(proxy.status().path("cutover").path("step").asText()));
            JsonNode closing = proxy.status();
            assertEquals("DRAINING_TO_GREEN", closing.get("mode").asText(), "the switch waits for the request in flight");
            assertTrue(closing.get("cutover").get("codes").toString().contains("REQUESTS_IN_FLIGHT"), closing.get("cutover").toString());

            String sid = Browser.claims(redeemed.join().get("refresh_token").asText()).get("sid").asText();
            proxy.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the held request's session reached GREEN before the switch");
        } finally {
            if (lock != null) {
                lock.join();
            }
            awaitDelivered();
            proxy.cutover("BLUE");
        }
    }

    private static java.util.List<String> timelineKinds(ProxyNode proxy) {
        java.util.List<String> kinds = new java.util.ArrayList<>();
        proxy.status().get("timeline").get("entries").forEach(entry -> kinds.add(entry.get("kind").asText()));
        return kinds;
    }
}
