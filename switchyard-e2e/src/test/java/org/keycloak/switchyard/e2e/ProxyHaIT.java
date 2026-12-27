// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.releaseInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.DockerClientFactory;

/** Two public proxies share the controller's state while BLUE and GREEN run real Keycloak. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProxyHaIT {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECOND = "test-proxy-2";
    private static SwitchyardEnvironment environment;

    @BeforeAll
    static void start() {
        environment = SwitchyardEnvironment.startWithProxy();
        environment.cloneBlueDatabase();
        environment.startGreen();
        environment.startSecondProxy();
        awaitDelivered(environment);
        Await.until(Duration.ofSeconds(30), "both proxies report their applied state", () -> environment.controller().status().path("controller").path("proxies")
                .valueStream().filter(p -> "ACTIVE".equals(p.path("state").asText()) && p.has("applied")).count() == 2);
    }

    @AfterAll
    static void stop() {
        if (environment != null) {
            environment.close();
        }
    }

    @Test
    @Order(1)
    void bothProxiesRouteTheSameSessionThroughSwitchAndRollback() {
        ProxyNode first = environment.proxy();
        ControllerNode controller = environment.controller();
        ProxyNode second = environment.secondProxy();
        var user = createUser(environment.blueNode());
        awaitDelivered(environment);
        Browser browser = new Browser(first.publicUrl(), second.publicUrl());
        JsonNode tokens = browser.login(user.username(), user.password(), environment.secrets().clientSecret());
        String sid = Browser.claims(tokens.path("refresh_token").asText()).path("sid").asText();
        awaitDelivered(environment);
        assertNotNull(session(environment.greenNode(), user.id(), sid));
        try {
            controller.cutover("GREEN");
            tokens = browser.refresh(tokens.path("refresh_token").asText(), environment.secrets().clientSecret());
            assertEquals(sid, Browser.claims(tokens.path("refresh_token").asText()).path("sid").asText());
            awaitDelivered(environment);
            controller.cutover("BLUE");
            tokens = browser.refresh(tokens.path("refresh_token").asText(), environment.secrets().clientSecret());
            assertEquals(sid, Browser.claims(tokens.path("refresh_token").asText()).path("sid").asText());
            assertTrue(controller.status().path("controller").path("proxies").size() >= 2);
        } finally {
            if (!"BLUE".equals(controller.status().path("mode").asText())) {
                controller.cutover("BLUE");
            }
        }
    }

    @Test
    @Order(2)
    void freezeAndOperatorRulesReachBothProxies() {
        String path = "/admin/realms/switchyard/switchyard-test/users/example/credentials";
        String rules = """
                rules:
                  - path: /admin/realms/{realm}/switchyard-test/users/{id}/credentials
                    methods: [POST]
                    category: frozen
                    status: 403
                    message: Frozen by the test
                """;
        try {
            assertEquals(200, environment.controller().replaceRules(rules).statusCode());
            for (ProxyNode proxy : new ProxyNode[] {environment.proxy(), environment.secondProxy()}) {
                assertEquals(403, publicPost(proxy, path).statusCode(), "the custom rule applies to " + proxy.publicUrl());
                assertEquals(409, publicPost(proxy, "/admin/realms/switchyard/roles").statusCode(), "the built-in freeze applies");
            }
        } finally {
            assertEquals(200, environment.controller().replaceRules(ControllerNode.EMPTY_RULES).statusCode());
        }
    }

    @Test
    @Order(3)
    void anIsolatedProxyKeepsServingAndBlocksStoppingAfterReturnUntilItReconnects() {
        ControllerNode controller = environment.controller();
        ProxyNode second = environment.secondProxy();
        environment.relaySecondProxy(false);
        try {
            awaitIsolated(second);
            assertEquals(409, publicPost(second, "/admin/realms/switchyard/roles").statusCode(), "the isolated proxy retains the freeze");
            controller.cutover("GREEN", Duration.ofSeconds(30));
            controller.cutover("BLUE");
            Await.until(Duration.ofSeconds(10), "the return barrier names the isolated proxy",
                    () -> controller.status().path("controller").path("returnBarrier").path("waitingFor").toString().contains(SECOND));
            var refused = controller.captureResponse("SLEEPING");
            assertEquals(409, refused.statusCode(), refused.body());
            assertTrue(refused.body().contains("PROXY_NOT_APPLIED"), refused.body());
        } finally {
            environment.relaySecondProxy(true);
        }
        Await.until(Duration.ofSeconds(30), "the returned proxy applies the return",
                () -> !controller.status().path("controller").path("returnBarrier").path("waitingFor").toString().contains(SECOND));
        controller.capture("SLEEPING");
        environment.recordAgain();
    }

    @Test
    @Order(4)
    void closingUsesTheBoundForAReportedInFlightRequest() throws Exception {
        ProxyNode first = environment.proxy();
        ControllerNode controller = environment.controller();
        var user = createUser(environment.blueNode());
        awaitDelivered(environment);
        // a login started on BLUE stays there while draining; a request without its marker, such as the admin API, goes to GREEN
        Browser browser = new Browser(first.publicUrl(), environment.secondProxy().publicUrl());
        browser.openLoginForm();
        CompletableFuture<String> lock = null;
        try {
            controller.cutover("GREEN", Duration.ofSeconds(30));
            // BLUE keeps answering the controller, as closing needs its fixed cut, while the login waits to store its session
            lock = holdInDatabase(environment::queryBlueDatabase, "LOCK TABLE offline_user_session IN SHARE MODE", "13");
            CompletableFuture<String> loggedIn = CompletableFuture.supplyAsync(() -> browser.submitLoginForm(user.username(), user.password()));
            Await.until(Duration.ofSeconds(10), "the login waits to store its session on BLUE", () -> !environment.queryBlueDatabase(
                    "SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%offline_user_session%' AND pid <> pg_backend_pid()").isBlank());
            Await.until(Duration.ofSeconds(10), "a request reported in flight to BLUE",
                    () -> controller.status().path("cutover").path("requestsInFlight").asLong() >= 1);
            controller.cutover("GREEN", Duration.ZERO);
            controller.awaitMode("GREEN");
            assertTrue(!loggedIn.isDone(), "the switch used the bound while the request was still running");
            releaseInDatabase(environment::queryBlueDatabase, "13", lock);
            lock = null;
            assertNotNull(Browser.codeOf(loggedIn.get(20, TimeUnit.SECONDS)));
        } finally {
            if (lock != null) {
                releaseInDatabase(environment::queryBlueDatabase, "13", lock);
            }
            awaitDelivered(environment);
            controller.cutover("BLUE");
        }
    }

    @Test
    @Order(5)
    void proxiesExpireTheDrainAndBypassHoldsWhileTheControllerIsDown() {
        ProxyNode first = environment.proxy();
        ControllerNode controller = environment.controller();
        ProxyNode second = environment.secondProxy();
        var user = createUser(environment.blueNode());
        awaitDelivered(environment);
        Browser browser = new Browser(first.publicUrl(), second.publicUrl());
        browser.openLoginForm();
        controller.cutover("GREEN", Duration.ofSeconds(5));
        long afterDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        Await.until(Duration.ofSeconds(10), "the second proxy applies the drain",
                () -> "DRAINING_TO_GREEN".equals(member(controller, SECOND).path("applied").path("mode").asText()));
        controller.pause();
        try {
            awaitIsolated(second);
            Await.until(Duration.ofSeconds(10), "the local drain deadline passes", () -> System.nanoTime() >= afterDeadline);
            long start = System.nanoTime();
            var response = publicGet(second, "/admin/realms/switchyard/users/" + user.id());
            assertEquals(401, response.statusCode());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(2)) < 0,
                    "the isolated proxy forwards a keyed request without waiting for a hold");
            int greenLogLength = environment.greenNode().logs().length();
            assertThrows(IllegalStateException.class, () -> browser.submitLoginForm(user.username(), user.password()),
                    "the BLUE flow cannot continue there after the local deadline");
            Await.until(Duration.ofSeconds(10), "GREEN rejects the expired BLUE flow",
                    () -> environment.greenNode().logs().substring(greenLogLength).contains("error=\"expired_code\""));
        } finally {
            controller.unpause();
        }
        controller.awaitMode("GREEN");
        controller.cutover("BLUE");
    }

    @Test
    @Order(6)
    void holdsResumeAfterTheControllerRecovers() {
        ControllerNode controller = environment.controller();
        ProxyNode second = environment.secondProxy();
        var user = createUser(environment.blueNode());
        awaitDelivered(environment);
        Await.until(Duration.ofSeconds(30), "the second proxy applies BLUE",
                () -> "BLUE".equals(member(controller, SECOND).path("applied").path("mode").asText()));
        controller.cutover("GREEN", Duration.ofSeconds(30));
        Await.until(Duration.ofSeconds(10), "the second proxy applies the drain",
                () -> "DRAINING_TO_GREEN".equals(member(controller, SECOND).path("applied").path("mode").asText()));
        CompletableFuture<String> lock = holdInDatabase(environment::queryGreenDatabase,
                "SELECT 1 FROM user_entity WHERE id = '" + user.id() + "' FOR UPDATE", "12");
        try {
            environment.blueNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Held"));
            Await.until(Duration.ofSeconds(10), "the change in flight to GREEN",
                    () -> controller.status().path("targets").path("GREEN").path("inFlight").asLong() > 0);
            double before = heldForGreen(second);
            assertEquals(401, publicGet(second, "/admin/realms/switchyard/users/" + user.id()).statusCode());
            assertTrue(heldForGreen(second) > before, "the recovered proxy held the request for the queued change");
        } finally {
            releaseInDatabase(environment::queryGreenDatabase, "12", lock);
            awaitDelivered(environment);
            controller.cutover("BLUE");
        }
    }

    @Test
    @Order(7)
    void aRestartShowsTheLostQueueAndTheSourceResendsIt() {
        ControllerNode controller = environment.controller();
        var user = createUser(environment.blueNode());
        awaitDelivered(environment);
        environment.greenNode().pause();
        boolean paused = true;
        try {
            environment.blueNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("firstName", "Queued"));
            Await.until(Duration.ofSeconds(20), "the first change in flight to GREEN",
                    () -> controller.status().path("targets").path("GREEN").path("inFlight").asLong() > 0);
            environment.blueNode().admin().put(SharedEnvironment.REALM_PATH + "/users/" + user.id(), java.util.Map.of("lastName", "Lost"));
            Await.until(Duration.ofSeconds(20), "the second change queued for GREEN",
                    () -> controller.status().path("targets").path("GREEN").path("pending").asLong() > 0);
            ControllerNode restarted = environment.restartController();
            JsonNode timeline = restarted.status().path("timeline").path("entries");
            assertTrue(timeline.valueStream().anyMatch(e -> "STOP".equals(e.path("kind").asText())
                    && e.path("counters").path("GREEN").path("pending").asLong() > 0), timeline.toString());
            assertTrue(environment.stoppedControllerLogs().contains("Completed the graceful shutdown of the controller role"), "the completion line");
            environment.greenNode().unpause();
            paused = false;
            awaitDelivered(environment);
            // the source resends the groups accepted into the lost queue once the node report shows the new queue (QueueRecovery)
            assertEquals("Lost", environment.greenNode().admin().get(SharedEnvironment.REALM_PATH + "/users/" + user.id()).path("lastName").asText());
        } finally {
            if (paused) {
                environment.greenNode().unpause();
            }
        }
    }

    @Test
    @Order(8)
    void aControllerWithoutItsStateReadoptsRecordingAndBothProxiesReconnect() {
        ControllerNode restarted = environment.restartControllerWithoutState();
        Await.until(Duration.ofSeconds(60), "the new controller adopts recording and both proxies rejoin",
                () -> {
                    JsonNode status = restarted.status();
                    return "RECORDING".equals(status.path("capture").asText())
                            && status.path("controller").path("proxies").valueStream()
                                    .filter(p -> "ACTIVE".equals(p.path("state").asText()) && p.path("applied").path("frozen").asBoolean()).count() == 2;
                });
        for (ProxyNode proxy : new ProxyNode[] {environment.proxy(), environment.secondProxy()}) {
            assertEquals(409, publicPost(proxy, "/admin/realms/switchyard/roles").statusCode());
        }
    }

    @Test
    @Order(9)
    void aMissingClosingAcknowledgementSurvivesRestartUntilAnOperatorFencesTheProxy() throws Exception {
        ControllerNode controller = environment.controller();
        ProxyNode second = environment.secondProxy();
        environment.relaySecondProxy(false);
        awaitIsolated(second);
        controller.cutover("GREEN", Duration.ZERO);
        Await.until(Duration.ofSeconds(15), "the missing proxy holds closing",
                () -> "CLOSING".equals(controller.status().path("cutover").path("step").asText())
                        && member(controller, SECOND).path("delays").toString().contains("CLOSING"));
        long afterBound = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        Await.until(Duration.ofSeconds(5), "the closing bound passes", () -> System.nanoTime() >= afterBound);
        assertEquals("DRAINING_TO_GREEN", controller.status().path("mode").asText());
        ControllerNode restarted = environment.restartController();
        Await.until(Duration.ofSeconds(30), "the restarted controller still waits for the missing proxy",
                () -> member(restarted, SECOND).path("delays").toString().contains("CLOSING"));
        assertEquals("DRAINING_TO_GREEN", restarted.status().path("mode").asText());

        JsonNode missing = member(restarted, SECOND);
        DockerClientFactory.instance().client().killContainerCmd(second.container().getContainerId()).exec();
        String body = JSON.writeValueAsString(java.util.Map.of("instanceId", SECOND, "incarnationId", missing.path("incarnationId").asText(),
                "registrationCounter", missing.path("registrationCounter").asLong(), "externallyFenced", true));
        var response = HTTP.send(HttpRequest.newBuilder(URI.create(restarted.managementUrl() + "/q/switchyard/proxies/fence"))
                .header("Authorization", "Bearer " + environment.secrets().switchyardSecret())
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        restarted.awaitMode("GREEN");
        restarted.cutover("BLUE");
    }

    private static JsonNode member(ControllerNode controller, String id) {
        return controller.status().path("controller").path("proxies").valueStream()
                .filter(p -> id.equals(p.path("instanceId").asText())).findFirst().orElseThrow();
    }

    private static void awaitIsolated(ProxyNode proxy) {
        Await.until(Duration.ofSeconds(30), "the proxy detects loss of controller contact",
                () -> metrics(proxy).contains("switchyard_proxy_isolated 1.0"));
    }

    private static String metrics(ProxyNode proxy) {
        try {
            String url = proxy.metricsUrl() + "/q/metrics";
            return HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static double heldForGreen(ProxyNode proxy) {
        return metrics(proxy).lines()
                .filter(line -> line.startsWith("switchyard_hold_requests_total{") && line.contains("target=\"GREEN\""))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.indexOf('}') + 1).trim().split(" ")[0])).sum();
    }

    private static HttpResponse<String> publicPost(ProxyNode proxy, String path) {
        try {
            return HTTP.send(HttpRequest.newBuilder(URI.create(proxy.publicUrl() + path))
                    .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> publicGet(ProxyNode proxy, String path) {
        try {
            return HTTP.send(HttpRequest.newBuilder(URI.create(proxy.publicUrl() + path)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
