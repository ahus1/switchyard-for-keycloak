// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.releaseInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The draining split (R-E2E-2): while in {@code DRAINING_TO_GREEN}, a flow started on {@code BLUE} completes there, and
 * everything else, including a new flow with that flow's cookie, reaches {@code GREEN}.
 * A request for {@code GREEN} drains, closes and switches by itself; the closing step waits for a request in flight to {@code BLUE}.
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
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        assertEquals("BLUE", controller.status().get("mode").asText());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-blue"), "the flow cookie names BLUE: " + browser.cookie(AUTH_SESSION_ID));
        Browser stale = new Browser(proxy.publicUrl(), proxy.publicUrl());
        stale.openLoginForm();

        awaitDelivered();
        controller.cutover("GREEN", Duration.ofMinutes(10));
        try {
            controller.awaitMode("DRAINING_TO_GREEN");
            HttpResponse<String> drainingMode = controller.requestCutover("DRAINING_TO_GREEN");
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
            controller.cutover("BLUE");
        }
    }

    // scenario step 4: the drain ends by itself, a login started on BLUE finishes on BLUE during it and one still open afterwards restarts on GREEN
    @Test
    void aDrainClosesAndSwitchesWithoutAFurtherRequest() {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser during = new Browser(proxy.publicUrl(), proxy.publicUrl());
        during.openLoginForm();
        Browser late = new Browser(proxy.publicUrl(), proxy.publicUrl());
        late.openLoginForm();
        awaitDelivered();

        try {
            controller.cutover("GREEN", Duration.ofSeconds(5));
            assertEquals("DRAINING_TO_GREEN", controller.status().get("mode").asText());
            String code = Browser.codeOf(during.submitLoginForm(user.username(), user.password()));
            assertTrue(code.endsWith("~sy-blue"), "BLUE completes the login that it started: " + code);
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

            controller.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the session on GREEN");
            assertTrue(timelineKinds(controller).contains("CLOSING"), "the timeline shows the closing step");
            assertTrue(controller.status().path("cutover").isMissingNode(), "no switch in progress");

            late.openLoginForm();
            assertTrue(late.cookie(AUTH_SESSION_ID).endsWith("~sy-green"), "the login that was open restarts on GREEN: " + late.cookie(AUTH_SESSION_ID));
        } finally {
            controller.cutover("BLUE");
        }
    }

    @Test
    void aRequestInFlightToBlueDelaysTheSwitch() throws Exception {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        boolean paused = false;
        try {
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            environment.blueNode().pause();
            paused = true;
            CompletableFuture<JsonNode> redeemed = CompletableFuture.supplyAsync(
                    () -> new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret));
            Await.until(Duration.ofSeconds(30), "the request in flight to BLUE", () -> controller.status().path("cutover").path("requestsInFlight").asLong() >= 1);

            controller.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(controller.status().path("cutover").path("step").asText()));
            JsonNode closing = controller.status();
            assertEquals("DRAINING_TO_GREEN", closing.get("mode").asText(), "the switch waits for the request in flight");
            assertTrue(closing.get("cutover").get("codes").toString().contains("REQUESTS_IN_FLIGHT"), closing.get("cutover").toString());

            environment.blueNode().unpause();
            paused = false;
            String sid = Browser.claims(redeemed.get(20, TimeUnit.SECONDS).get("refresh_token").asText()).get("sid").asText();
            controller.awaitMode("GREEN");
            awaitDelivered();
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the held request's session reached GREEN before the switch");
        } finally {
            if (paused) {
                environment.blueNode().unpause();
            }
            awaitDelivered();
            controller.cutover("BLUE");
        }
    }

    /** R-TST-11: the closing step waits for the late batch's apply on GREEN, not only for its delivery to start. */
    @Test
    void aHeldApplyOfALateBatchDelaysTheSwitch() throws Exception {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = null;
        try {
            lock = holdInDatabase(environment::queryGreenDatabase,
                    "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR UPDATE", "30.5");
            String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
            assertTrue(code.endsWith("~sy-blue"), "BLUE completes the login that it started: " + code);
            String sid = Browser.claims(new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret)
                    .get("refresh_token").asText()).get("sid").asText();

            controller.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(controller.status().path("cutover").path("step").asText()));
            long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (System.nanoTime() < until) {
                assertEquals("DRAINING_TO_GREEN", controller.status().get("mode").asText(), "the switch waits for the held apply");
                Thread.sleep(100);
            }
            assertNull(session(environment.greenNode(), user.id(), sid), "the held apply has not reached GREEN yet");

            releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            lock = null;
            controller.awaitMode("GREEN");
            assertNotNull(session(environment.greenNode(), user.id(), sid), "the late batch applied on GREEN before the switch");
        } finally {
            if (lock != null) {
                releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            }
            awaitDelivered();
            controller.cutover("BLUE");
        }
    }

    // scenario step 6: under a steady load of logins in mode BLUE, a request for GREEN enters the drain after the entry step, without a refusal (R-DLV-12)
    @Test
    void aRequestUnderASteadyLoadEntersTheDrainWithoutARefusal() throws Exception {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong logins = new AtomicLong();
        Thread load = new Thread(() -> {
            while (running.get()) {
                try {
                    Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
                    browser.openLoginForm();
                    browser.submitLoginForm(user.username(), user.password());
                    logins.incrementAndGet();
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    // a login that the switch interrupts is no failure of this test
                }
            }
        }, "steady-login-load");
        load.start();
        try {
            Await.until(Duration.ofSeconds(30), "the steady load of logins", () -> logins.get() >= 3);
            assertEquals("BLUE", controller.status().get("mode").asText());
            controller.cutover("GREEN", Duration.ZERO);
            controller.awaitMode("GREEN");
            assertFalse(timelineKinds(controller).contains("REFUSED"), "the entry step refused nothing: " + timelineKinds(controller));
        } finally {
            running.set(false);
            load.interrupt();
            load.join(Duration.ofSeconds(30).toMillis());
            awaitDelivered();
            if (!"BLUE".equals(controller.status().get("mode").asText())) {
                controller.cutover("BLUE");
            }
        }
    }

    // scenario step 7: a delivery that keeps failing while GREEN is ready ends in a dead letter on the source (R-DLV-5, R-DLV-32, R-SPI-113), which
    // keeps the closing step waiting (R-PRX-159, R-PRX-45) until an administrator requeues it by the entries that the failed batch names (R-LOG-13)
    @Test
    void aBatchThatKeepsFailingHoldsTheClosingStepUntilItsDeadLetterIsRequeued() throws Exception {
        ControllerNode controller = environment.controller();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        long failedBefore = controller.status().get("targets").get("GREEN").get("failed").asLong();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "30.5");
        try {
            environment.blueNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Retried"));
            Await.until(Duration.ofSeconds(10), "the batch queued for GREEN", () -> controller.status().get("targets").get("GREEN").get("pending").asLong()
                    + controller.status().get("targets").get("GREEN").get("inFlight").asLong() > 0);

            controller.cutover("GREEN", Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(controller.status().path("cutover").path("step").asText()));

            Await.until(Duration.ofSeconds(20), "the controller gives up on the batch",
                    () -> controller.status().get("targets").get("GREEN").get("failed").asLong() > failedBefore);
            JsonNode green = controller.status().get("targets").get("GREEN");
            JsonNode dropped = green.get("failedBatches").get(green.get("failedBatches").size() - 1);
            assertTrue(dropped.get("reason").asText().startsWith("gave up after"), dropped.toString());
            assertFalse(dropped.has("resync"), dropped.toString());
            List<String> named = dropped.get("entries").valueStream().map(JsonNode::asText).toList();
            assertFalse(named.isEmpty(), dropped.toString());
            assertTrue(controller.logs().lines().anyMatch(line -> line.contains("ERROR") && line.contains("Gave up delivering batch " + dropped.get("batchId").asText())
                    && line.contains("outbox of BLUE, entries " + named.getFirst())), "the ERROR line with the source's outbox entries");
            assertEquals("CLOSING", controller.status().path("cutover").path("step").asText(), "the failed change still holds the closing step");
            assertEquals("DRAINING_TO_GREEN", controller.status().get("mode").asText(), "the switch waits for the change");

            String outbox = SharedEnvironment.REALM_PATH + "/switchyard/outbox";
            Await.until(Duration.ofSeconds(20), "the dead letter on BLUE", () -> environment.blueNode().admin().get(outbox).get("deadLetters").valueStream()
                    .anyMatch(entry -> ("user:" + user.id()).equals(entry.get("entity").asText())));
            List<String> deadLetters = environment.blueNode().admin().get(outbox).get("deadLetters").valueStream()
                    .filter(entry -> ("user:" + user.id()).equals(entry.get("entity").asText())).map(entry -> entry.get("id").asText()).toList();
            assertTrue(deadLetters.containsAll(named), "the failed batch names the dead letters: " + named + " in " + deadLetters);
            List<String> ids = named.stream().map(id -> "id=" + id).toList();
            assertEquals("CLOSING", controller.status().path("cutover").path("step").asText(), "the dead letter holds the closing step");

            releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            HttpResponse<String> requeued = environment.blueNode().admin().send("POST", outbox + "/requeue?" + String.join("&", ids), "");
            assertEquals(200, requeued.statusCode(), requeued.body());
            controller.awaitMode("GREEN");
            assertEquals("Retried", environment.greenNode().admin().get(SharedEnvironment.REALM_PATH + "/users/" + user.id()).get("firstName").asText(),
                    "the requeued change");
        } finally {
            releaseInDatabase(environment::queryGreenDatabase, "30.5", lock);
            awaitDelivered();
            if (!"BLUE".equals(controller.status().get("mode").asText())) {
                controller.cutover("BLUE");
            }
        }
    }

    // scenario step 8: a forced cutover does not wait for the batch pending toward the target, logs and records its source's outbox entries, users and sessions
    // (R-PRX-46, R-LOG-14, L-32); the operator can remove exactly those entries from the source's outbox (R-APL-33)
    @Test
    void aForcedCutoverSwitchesWithABatchPendingAndNamesItsOutboxEntries() {
        ControllerNode controller = environment.controller();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        controller.cutover("GREEN");
        // The drain begins before the batch is queued, as the entry step would wait for that batch.
        controller.cutover("BLUE", Duration.ofMinutes(10));
        CompletableFuture<String> lock = holdInDatabase(environment::queryBlueDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR NO KEY UPDATE", "12");
        try {
            environment.greenNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Forced"));
            Await.until(Duration.ofSeconds(10), "the batch queued for BLUE", () -> controller.status().get("targets").get("BLUE").get("pending").asLong()
                    + controller.status().get("targets").get("BLUE").get("inFlight").asLong() > 0);

            HttpResponse<String> forced = controller.requestForcedCutover("BLUE");
            assertEquals(200, forced.statusCode(), forced.body());
            controller.awaitMode("BLUE");
            JsonNode status = controller.status();
            assertTrue(status.get("forcedCutover").get("pendingBatches").asLong() >= 1, status.get("forcedCutover").toString());
            JsonNode pending = status.get("forcedCutover").get("pending").get(0);
            assertEquals("GREEN", pending.get("source").asText(), pending.toString());
            assertTrue(pending.get("users").toString().contains(user.id()), pending.toString());
            List<String> entries = pending.get("entries").valueStream().map(JsonNode::asText).toList();
            assertFalse(entries.isEmpty(), pending.toString());
            assertTrue(controller.logs().lines().anyMatch(line -> line.contains("ERROR") && line.contains("Forced cutover by") && line.contains(user.id())
                    && line.contains(entries.getFirst())), "the ERROR line with the users and the outbox entries");

            // the entries were handed to the controller, which still holds their batch; removing them keeps the outbox from sending them again
            String outbox = SharedEnvironment.REALM_PATH + "/switchyard/outbox";
            assertTrue(environment.greenNode().admin().get(outbox).get("pending").valueStream().map(e -> e.get("id").asText()).toList().containsAll(entries),
                    "the listed entries are GREEN's pending entries");
            HttpResponse<String> removed = environment.greenNode().admin().send("DELETE",
                    outbox + "?" + String.join("&", entries.stream().map(id -> "id=" + id).toList()), "");
            assertEquals(200, removed.statusCode(), removed.body());
            assertTrue(removed.body().contains("\"removed\":" + entries.size()), removed.body());
            assertTrue(environment.greenNode().admin().get(outbox).get("pending").valueStream().noneMatch(entry -> entries.contains(entry.get("id").asText())),
                    "the listed entries are gone");
            JsonNode entry = null;
            for (JsonNode e : status.get("timeline").get("entries")) {
                if (e.has("forcedPending")) {
                    entry = e;
                }
            }
            assertNotNull(entry, "the timeline entry of the forced cutover");
            assertTrue(entry.get("forcedPending").asLong() >= 1, entry.toString());

            releaseInDatabase(environment::queryBlueDatabase, "12", lock);
            Await.until(Duration.ofSeconds(20), "the queued batch delivered to BLUE", () -> "Forced".equals(
                    environment.blueNode().admin().get(SharedEnvironment.REALM_PATH + "/users/" + user.id()).get("firstName").asText()));
        } finally {
            releaseInDatabase(environment::queryBlueDatabase, "12", lock);
            awaitDelivered();
            if (!"BLUE".equals(controller.status().get("mode").asText())) {
                controller.cutover("BLUE");
            }
        }
    }

    private static java.util.List<String> timelineKinds(ControllerNode controller) {
        java.util.List<String> kinds = new java.util.ArrayList<>();
        controller.status().get("timeline").get("entries").forEach(entry -> kinds.add(entry.get("kind").asText()));
        return kinds;
    }

    // D-183: the confirmation needs the logout's authentication session, which only the cluster that showed the page has
    @Test
    void aLogoutConfirmationShownByBlueIsConfirmedThereWhileDraining() {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        TestUser user = createUser(environment.blueNode());
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        String sid = Browser.claims(browser.login(user.username(), user.password(), environment.secrets().clientSecret())
                .get("refresh_token").asText()).get("sid").asText();
        Element confirmation = browser.openLogoutConfirmation();
        assertTrue(browser.cookie(AUTH_SESSION_ID).endsWith("~sy-blue"), "the logout's cookie names BLUE: " + browser.cookie(AUTH_SESSION_ID));
        awaitDelivered();

        controller.cutover("GREEN", Duration.ofMinutes(10));
        try {
            HttpResponse<String> confirmed = browser.confirmLogout(confirmation);
            assertTrue(confirmed.statusCode() == 200 || confirmed.statusCode() == 302, "BLUE completes the logout: " + confirmed.statusCode() + ": " + confirmed.body());
            assertNull(session(environment.blueNode(), user.id(), sid), "the session is gone on BLUE");
        } finally {
            awaitDelivered();
            controller.cutover("BLUE");
        }
        assertNull(session(environment.greenNode(), user.id(), sid), "the session is gone on GREEN");
    }
}
