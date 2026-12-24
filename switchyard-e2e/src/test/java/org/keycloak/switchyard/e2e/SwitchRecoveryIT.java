// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The extended recovery scenarios of 031 on the activated protocol (T-437): switches, restarts and losses on the real routes,
 * each ending with the shared environment back in mode {@code BLUE} and recording.
 */
class SwitchRecoveryIT {

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    /**
     * R-TST-46: in the closing step in both directions, the change that an in-flight request commits while the controller does not answer,
     * and that the controller then accepts and loses on a restart, reaches the target before the switch completes.
     */
    @Test
    void closingWaitsForAnUndispatchedChangeAcrossAControllerRestartInBothDirections() throws Exception {
        try {
            closeAcrossARestart("BLUE", "GREEN");
            closeAcrossARestart("GREEN", "BLUE");
        } finally {
            backToBlue();
        }
    }

    // the shared environment's state for the next test: mode BLUE, and every change delivered
    private static void backToBlue() {
        ProxyNode proxy = environment.proxy();
        if (!"BLUE".equals(proxy.status().path("mode").asText())) {
            proxy.cutover("BLUE");
        }
        awaitDelivered();
    }

    private static void closeAcrossARestart(String source, String target) throws Exception {
        ProxyNode proxy = environment.proxy();
        String clientSecret = environment.secrets().clientSecret();
        KeycloakNode sourceNode = node(source);
        KeycloakNode targetNode = node(target);
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        proxy.cutover(target, Duration.ofMinutes(10));
        boolean nodePaused = false;
        boolean controllerPaused = false;
        boolean targetPaused = false;
        try {
            // the login's submit creates the session, so it is the request in flight while the drain closes
            sourceNode.pause();
            nodePaused = true;
            CompletableFuture<String> submitted = CompletableFuture.supplyAsync(() -> browser.submitLoginForm(user.username(), user.password()));
            Await.until(Duration.ofSeconds(30), "the request in flight to " + source,
                    () -> proxy.status().path("cutover").path("requestsInFlight").asLong() >= 1);
            proxy.cutover(target, Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(proxy.status().path("cutover").path("step").asText()));

            proxy.pause();
            controllerPaused = true;
            sourceNode.unpause();
            nodePaused = false;
            String code = Browser.codeOf(submitted.get(60, TimeUnit.SECONDS));
            assertTrue(code.endsWith("~sy-" + source.toLowerCase(Locale.ROOT)), source + " completes the login that it started: " + code);
            String sid = code.split("\\.")[1];
            assertEquals("PENDING", dispatchState(source, "session:" + sid), "the committed change waits unsent in " + source + "'s outbox");
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());
            // the target is not ready, so the accepted batch is still in the controller's queue when it restarts
            targetNode.pause();
            targetPaused = true;
            proxy.unpause();
            controllerPaused = false;
            Await.until(TIMEOUT, target + " is not ready", () -> !proxy.status().path("targets").path(target).path("ready").asBoolean(true));
            Await.until(TIMEOUT, "the controller accepts the change",
                    () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState(source, "session:" + sid)));
            String lost = incarnation(source, "session:" + sid);
            assertEquals("DRAINING_TO_" + target, proxy.status().get("mode").asText(), "the switch waits for the accepted change");

            ProxyNode restarted = environment.restartProxy();
            Await.until(TIMEOUT, source + " sends the change to the new queue", () -> {
                String incarnation = incarnation(source, "session:" + sid);
                return incarnation.isEmpty() || !lost.equals(incarnation);
            });
            assertEquals("DRAINING_TO_" + target, restarted.status().get("mode").asText(), "the switch still waits for the lost change");
            targetNode.unpause();
            targetPaused = false;

            restarted.awaitMode(target);
            assertNotNull(session(node(target), user.id(), sid), "the lost change reached " + target + " before the switch completed");
            tokens = new Browser(restarted.publicUrl(), restarted.publicUrl()).refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText(), "the same session on " + target);
            awaitDelivered();
        } finally {
            if (targetPaused) {
                targetNode.unpause();
            }
            if (nodePaused) {
                sourceNode.unpause();
            }
            if (controllerPaused) {
                environment.proxy().unpause();
            }
        }
    }

    private static KeycloakNode node(String cluster) {
        return "BLUE".equals(cluster) ? environment.blueNode() : environment.greenNode();
    }

    private static UnaryOperator<String> database(String cluster) {
        return "BLUE".equals(cluster) ? environment::queryBlueDatabase : environment::queryGreenDatabase;
    }

    // the state of the newest group of a cluster's outbox entries for an owner, or an empty string without one
    private static String dispatchState(String cluster, String owner) {
        return newestGroup(cluster, owner, "d.state");
    }

    private static String incarnation(String cluster, String owner) {
        return newestGroup(cluster, owner, "coalesce(d.incarnation, '')");
    }

    private static String newestGroup(String cluster, String owner, String column) {
        return database(cluster).apply("SELECT " + column + " FROM switchyard_dispatch d JOIN switchyard_outbox o ON o.group_id = d.group_id"
                + " AND o.source_cluster = d.source_cluster WHERE o.source_cluster = '" + cluster + "' AND o.owner_key = '" + owner
                + "' ORDER BY o.created_at DESC LIMIT 1").strip();
    }
}
