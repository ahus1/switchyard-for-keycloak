// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.holdInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.releaseInDatabase;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
            closeAcrossARestart("BLUE", "GREEN", true);
            closeAcrossARestart("GREEN", "BLUE", true);
        } finally {
            backToBlue();
        }
    }

    /**
     * R-TST-40 and the lost reply of R-TST-31: the confirmation of an applied change is lost, the clusters switch, the target changes the same user,
     * and the replay after a controller restart, a new attempt through the new queue, changes nothing on the target.
     */
    @Test
    void aReplayAfterALostConfirmationDoesNotUndoALaterChange() throws Exception {
        ProxyNode proxy = environment.proxy();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        awaitDelivered();
        String owner = "user:" + user.id();
        String userPath = REALM_PATH + "/users/" + user.id();

        boolean greenPaused = false;
        CompletableFuture<String> lock = null;
        try {
            green.pause();
            greenPaused = true;
            ObjectNode representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Applied");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "the controller accepts the change", () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState("BLUE", owner)));
            String group = newestGroup("BLUE", owner, "d.group_id");
            List<String> obligations = environment.queryBlueDatabase("SELECT obligation_id FROM switchyard_outbox WHERE source_cluster = 'BLUE' AND group_id = '"
                    + group + "'").lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
            assertFalse(obligations.isEmpty(), "the change has obligations");

            // BLUE's settle of the outcome waits for the row, so the confirmation is still open when the controller restarts
            lock = holdInDatabase(environment::queryBlueDatabase, "SELECT 1 FROM switchyard_dispatch WHERE group_id = '" + group + "' FOR UPDATE", "120.5");
            green.unpause();
            greenPaused = false;
            Await.until(TIMEOUT, "GREEN applies the change", () -> "Applied".equals(green.admin().get(userPath).path("firstName").asText()));
            Await.until(TIMEOUT, "BLUE's settle waits for the row", () -> !waitingSettles().isBlank());

            proxy.cutover("GREEN");
            ObjectNode later = (ObjectNode) green.admin().get(userPath);
            later.put("firstName", "Later");
            green.admin().put(userPath, later);
            Await.until(TIMEOUT, "BLUE has GREEN's later change", () -> "Later".equals(blue.admin().get(userPath).path("firstName").asText()));

            // read before the restart, so that the new queue's sweep, which also waits for the row, is not among them
            String settles = waitingSettles().strip().lines().map(String::strip).collect(Collectors.joining(","));
            proxy = environment.restartProxy();
            // the settle that waited never commits: the reply of the first attempt is lost
            var unused = environment.queryBlueDatabase("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE pid IN (" + settles + ")");
            releaseInDatabase(environment::queryBlueDatabase, "120.5", lock);
            lock = null;

            // only a new attempt can confirm the change now, as the settle of the first one was cancelled
            Await.until(TIMEOUT, "BLUE replays the change through the new queue and learns its outcome", () -> environment.queryBlueDatabase(
                    "SELECT count(*) FROM switchyard_dispatch WHERE group_id = '" + group + "'").strip().equals("0"));
            assertTrue(proxy.status().path("targets").path("GREEN").path("delivered").asLong() >= 1, "the restarted controller delivered the replay to GREEN");
            assertEquals("Later", green.admin().get(userPath).path("firstName").asText(), "the replay did not undo GREEN's later change");
            assertEquals(String.valueOf(obligations.size()), environment.queryGreenDatabase("SELECT count(*) FROM switchyard_receipt WHERE obligation_id IN ('"
                    + String.join("','", obligations) + "')").strip(), "GREEN applied each obligation once");
        } finally {
            if (lock != null) {
                releaseInDatabase(environment::queryBlueDatabase, "120.5", lock);
            }
            if (greenPaused) {
                green.unpause();
            }
            backToBlue();
        }
        assertEquals("Later", blue.admin().get(userPath).path("firstName").asText(), "BLUE keeps GREEN's later change after the rollback");
    }

    /**
     * R-TST-39 during an expired drain and after a rollback: a controller that lost its state file finds the route in the clusters' decisions,
     * waits for both clusters, resumes the closing step of the expired drain, and later adopts the rollback with recording intact.
     */
    @Test
    void aControllerWithoutItsStateResumesAnExpiredDrainAndAdoptsARollback() throws Exception {
        try {
            closeAcrossARestart("BLUE", "GREEN", false);
            environment.proxy().cutover("BLUE");
            ProxyNode adopted = environment.restartControllerWithoutState();
            Await.until(TIMEOUT, "the new controller adopts the rollback while recording", () -> {
                JsonNode status = adopted.status();
                return "BLUE".equals(status.path("mode").asText()) && "RECORDING".equals(status.path("capture").asText());
            });
            KeycloakNode blue = environment.blueNode();
            TestUser user = createUser(blue);
            String userPath = REALM_PATH + "/users/" + user.id();
            ObjectNode representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Adopted");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "GREEN receives BLUE's change after the rollback",
                    () -> "Adopted".equals(environment.greenNode().admin().get(userPath).path("firstName").asText()));
        } finally {
            backToBlue();
        }
    }

    // the BLUE database sessions that wait for a lock on a dispatch row, one ID per line
    private static String waitingSettles() {
        return environment.queryBlueDatabase("SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%switchyard_dispatch%'"
                + " AND pid <> pg_backend_pid()");
    }

    // the shared environment's state for the next test: mode BLUE, and every change delivered
    private static void backToBlue() {
        ProxyNode proxy = environment.proxy();
        if (!"BLUE".equals(proxy.status().path("mode").asText())) {
            proxy.cutover("BLUE");
        }
        awaitDelivered();
    }

    // keepState false: the controller restarts without its state file, finds the drain in the clusters' decisions once both answer (R-TST-39)
    private static void closeAcrossARestart(String source, String target, boolean keepState) throws Exception {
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

            ProxyNode restarted = keepState ? environment.restartProxy() : environment.restartControllerWithoutState();
            if (!keepState) {
                // without its file, the controller decides nothing and accepts no batch until both clusters answer
                targetNode.unpause();
                targetPaused = false;
            }
            Await.until(TIMEOUT, source + " sends the change to the new queue", () -> {
                String incarnation = incarnation(source, "session:" + sid);
                return incarnation.isEmpty() || !lost.equals(incarnation);
            });
            if (keepState) {
                assertEquals("DRAINING_TO_" + target, restarted.status().get("mode").asText(), "the switch still waits for the lost change");
                targetNode.unpause();
                targetPaused = false;
            }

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
