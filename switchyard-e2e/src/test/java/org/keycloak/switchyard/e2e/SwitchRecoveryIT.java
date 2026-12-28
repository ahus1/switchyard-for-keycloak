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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The extended recovery scenarios of 031 on the activated protocol (T-437): switches, restarts and losses on the real routes,
 * each ending with the shared environment back in mode {@code BLUE} and recording.
 */
class SwitchRecoveryIT {

    private static final String OUTBOX = REALM_PATH + "/switchyard/outbox";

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
     * The target's later change needs the row that holds the confirmation open (R-APL-42), so it becomes a dead letter, which the test then
     * handles as the operations guide tells an operator: requeue it on the cluster that recorded it and clear the controller's failed batches.
     */
    @Test
    void aReplayAfterALostConfirmationDoesNotUndoALaterChange() throws Exception {
        ControllerNode controller = environment.controller();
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

            controller.cutover("GREEN");
            ObjectNode later = (ObjectNode) green.admin().get(userPath);
            later.put("firstName", "Later");
            green.admin().put(userPath, later);
            // BLUE's apply of the later change settles its own change of the user, which waits for the row (R-APL-42)
            Await.until(TIMEOUT, "the controller gives up GREEN's later change", () -> !deadLetterIds(green, owner).isEmpty());
            assertEquals("Applied", blue.admin().get(userPath).path("firstName").asText(), "BLUE does not have the later change yet");

            // read before the restart, so that the new queue's sweep, which also waits for the row, is not among them
            String settles = waitingSettles().strip().lines().map(String::strip).collect(Collectors.joining(","));
            controller = environment.restartController();
            // the settle that waited never commits: the reply of the first attempt is lost
            var unused = environment.queryBlueDatabase("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE pid IN (" + settles + ")");
            releaseInDatabase(environment::queryBlueDatabase, "120.5", lock);
            lock = null;

            // only a new attempt can confirm the change now, as the settle of the first one was cancelled
            Await.until(TIMEOUT, "BLUE replays the change through the new queue and learns its outcome", () -> environment.queryBlueDatabase(
                    "SELECT count(*) FROM switchyard_dispatch WHERE group_id = '" + group + "'").strip().equals("0"));
            assertTrue(controller.status().path("targets").path("GREEN").path("delivered").asLong() >= 1, "the restarted controller delivered the replay to GREEN");
            assertEquals("Later", green.admin().get(userPath).path("firstName").asText(), "the replay did not undo GREEN's later change");
            assertEquals(String.valueOf(obligations.size()), environment.queryGreenDatabase("SELECT count(*) FROM switchyard_receipt WHERE obligation_id IN ('"
                    + String.join("','", obligations) + "')").strip(), "GREEN applied each obligation once");

            // the operator, with the cause gone: requeue the dead letter where it was recorded, then clear the controller's failed batches
            List<String> deadLetters = deadLetterIds(green, owner);
            var requeued = green.admin().send("POST", OUTBOX + "/requeue?" + deadLetters.stream().map(id -> "id=" + id).collect(Collectors.joining("&")), "");
            assertEquals(200, requeued.statusCode(), requeued.body());
            var cleared = controller.clearFailed("BLUE");
            assertEquals(200, cleared.statusCode(), cleared.body());
            Await.until(TIMEOUT, "BLUE has GREEN's later change", () -> "Later".equals(blue.admin().get(userPath).path("firstName").asText()));
            Await.until(TIMEOUT, "GREEN's requeued change is confirmed", () -> deadLetterIds(green, owner).isEmpty());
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
            environment.controller().cutover("BLUE");
            ControllerNode adopted = environment.restartControllerWithoutState();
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
                    () -> {
                        JsonNode copy = environment.greenNode().admin().get(userPath);
                        return copy != null && "Adopted".equals(copy.path("firstName").asText());
                    });
        } finally {
            backToBlue();
        }
    }

    /**
     * R-TST-35, R-TST-30, R-TST-39 and R-DLV-33 around a sleep: the sleep clears BLUE's outstanding work instead of redelivering it, the controller
     * discards the ended epoch's batches so that both queues drain to 0 without a purge, GREEN, offline at the
     * sleep, returns still recording the ended epoch and is put to sleep, a controller without its state keeps both asleep, and after a wake
     * another one adopts the wake before cloning, so that the fresh clone receives the new epoch's changes.
     */
    @Test
    void aSleepEndsTheEpochsWorkAndAControllerWithoutItsStateFollowsTheSleepAndTheWake() {
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        awaitDelivered();
        String owner = "user:" + user.id();
        String userPath = REALM_PATH + "/users/" + user.id();
        boolean greenPaused = false;
        try {
            ControllerNode controller = environment.controller();
            green.pause();
            greenPaused = true;
            ObjectNode representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Unsent");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "the controller accepts the change", () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState("BLUE", owner)));
            Await.until(TIMEOUT, "GREEN is not ready", () -> !controller.status().path("targets").path("GREEN").path("ready").asBoolean(true));

            // the freeze stays until GREEN confirms the stop too, so this waits only for the sleep that BLUE committed
            assertEquals(202, controller.captureResponse("SLEEPING").statusCode());
            Await.until(TIMEOUT, "BLUE sleeps", () -> "SLEEPING".equals(controller.status().path("capture").asText()));
            Await.until(TIMEOUT, "the sleep clears BLUE's work of the ended epoch",
                    () -> "0".equals(environment.queryBlueDatabase("SELECT count(*) FROM switchyard_dispatch").strip()));
            // R-DLV-33: the controller discards the ended epoch's batches without a purge, also the one in delivery to the paused GREEN
            Await.until(TIMEOUT, "both queues drain to 0 without a purge", () -> {
                JsonNode targets = controller.status().path("targets");
                return targets.path("GREEN").path("pending").asLong(-1) == 0 && targets.path("GREEN").path("inFlight").asLong(-1) == 0
                        && targets.path("BLUE").path("pending").asLong(-1) == 0;
            });
            // the epoch's end discards a queued batch at once, and one still in delivery to the paused GREEN when its delivery fails
            assertTrue(controller.logs().lines().anyMatch(line -> line.contains(" INFO ") && (line.contains("Discarded what cluster GREEN waited for of recording epoch")
                    || line.matches(".*Discarded \\d+ batches for cluster GREEN of a recording epoch that ended.*"))), "the controller logs what it discarded");

            ControllerNode asleep = environment.restartControllerWithoutState();
            green.unpause();
            greenPaused = false;
            Await.until(TIMEOUT, "the new controller keeps both clusters asleep and puts GREEN to sleep", () -> {
                JsonNode status = asleep.status();
                return "SLEEPING".equals(status.path("capture").asText())
                        && "SLEEPING".equals(status.path("targets").path("BLUE").path("capture").path("state").asText())
                        && "SLEEPING".equals(status.path("targets").path("GREEN").path("capture").path("state").asText());
            });
            assertFalse("Unsent".equals(green.admin().get(userPath).path("firstName").asText()), "the ended epoch's change does not reach GREEN");

            asleep.capture("RECORDING");
            Await.until(TIMEOUT, "BLUE records", () -> "RECORDING".equals(asleep.status().path("targets").path("BLUE").path("capture").path("state").asText()));
            ControllerNode awake = environment.restartControllerWithoutState();
            Await.until(TIMEOUT, "the new controller adopts the wake before cloning", () -> "RECORDING".equals(awake.status().path("capture").asText()));
            environment.recordAgain();
            representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Woken");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "the fresh clone receives the new epoch's change", () -> "Woken".equals(environment.greenNode().admin().get(userPath)
                    .path("firstName").asText()));
        } finally {
            if (greenPaused) {
                green.unpause();
            }
            environment.recordAgain();
            backToBlue();
        }
    }

    /**
     * R-TST-30: repeated switches in one recording epoch, each after a change on the serving cluster, deliver every change, keep the session and
     * never start another epoch on either cluster.
     */
    @Test
    void repeatedSwitchesInOneEpochKeepEveryChangeTheSessionAndTheEpoch() {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        String secret = environment.secrets().switchyardSecret();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        String epoch = SharedEnvironment.epoch();
        assertNotNull(epoch);
        String userPath = REALM_PATH + "/users/" + user.id();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        String code = Browser.codeOf(browser.submitLoginForm(user.username(), user.password()));
        String sid = code.split("\\.")[1];
        JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
        try {
            String serving = "BLUE";
            for (int i = 1; i <= 4; i++) {
                String target = serving.equals("BLUE") ? "GREEN" : "BLUE";
                String firstName = "Switch" + i;
                ObjectNode representation = (ObjectNode) node(serving).admin().get(userPath);
                representation.put("firstName", firstName);
                node(serving).admin().put(userPath, representation);
                controller.cutover(target);
                assertEquals(firstName, node(target).admin().get(userPath).path("firstName").asText(), "the change before switch " + i + " reached " + target);
                tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).refresh(tokens.get("refresh_token").asText(), clientSecret);
                assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText(), "the same session on " + target);
                serving = target;
            }
            assertEquals(epoch, SharedEnvironment.epoch(environment.blueNode(), secret), "BLUE records the same epoch");
            assertEquals(epoch, SharedEnvironment.epoch(environment.greenNode(), secret), "GREEN records the same epoch");
        } finally {
            backToBlue();
        }
    }

    /**
     * R-TST-35: a refused purge changes neither the queue nor the source's attempt, and an accepted purge of the queue of a cluster that is not ready
     * makes the source send its outstanding change again, to the new queue, so the cluster receives it once it returns.
     */
    @Test
    void anAcceptedPurgeRedeliversTheOutstandingChangeAndARefusedOneChangesNothing() {
        ControllerNode controller = environment.controller();
        KeycloakNode blue = environment.blueNode();
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(blue);
        awaitDelivered();
        String owner = "user:" + user.id();
        String userPath = REALM_PATH + "/users/" + user.id();
        boolean greenPaused = false;
        try {
            green.pause();
            greenPaused = true;
            ObjectNode representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Purged");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "the controller accepts the change", () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState("BLUE", owner)));
            Await.until(TIMEOUT, "GREEN is not ready", () -> !controller.status().path("targets").path("GREEN").path("ready").asBoolean(true));
            String queued = incarnation("BLUE", owner);
            assertFalse(queued.isEmpty(), "the change names the queue that accepted it");

            var routed = controller.purge("BLUE");
            assertEquals(409, routed.statusCode(), routed.body());
            assertTrue(routed.body().contains("PURGE_ROUTED_TARGET"), routed.body());
            assertEquals(queued, incarnation("BLUE", owner), "a refused purge changes neither ID");

            var purged = controller.purge("GREEN");
            assertEquals(200, purged.statusCode(), purged.body());
            Await.until(TIMEOUT, "BLUE sends the change again to GREEN's new queue", () -> {
                String incarnation = incarnation("BLUE", owner);
                return !incarnation.isEmpty() && !queued.equals(incarnation);
            });
            green.unpause();
            greenPaused = false;
            Await.until(TIMEOUT, "GREEN receives the change after its return",
                    () -> "Purged".equals(green.admin().get(userPath).path("firstName").asText()));
            awaitDelivered();
        } finally {
            if (greenPaused) {
                green.unpause();
            }
            backToBlue();
        }
    }

    /**
     * R-TST-33 with a real clone marker: a batch sealed in an epoch that a sleep ended, delivered only after a wake and a fresh clone, changes nothing
     * on GREEN, neither does the same batch relabelled with the new epoch or a batch without an epoch, while a batch of the new epoch applies.
     */
    @Test
    void aBatchDelayedAcrossSleepAndWakeOrRelabelledChangesNothingOnTheFreshClone() {
        String key = environment.secrets().encryptionKey();
        String secret = environment.secrets().switchyardSecret();
        String version = E2eSettings.load().blueVersion();
        String delayedUser = UUID.randomUUID().toString();
        String currentUser = UUID.randomUUID().toString();
        List<String> delayedObligations = List.of(UUID.randomUUID().toString());
        List<String> currentObligations = List.of(UUID.randomUUID().toString());
        String endedEpoch = SharedEnvironment.epoch();
        assertNotNull(endedEpoch);
        SwitchyardBatch delayed = Sealing.protectedBatch(key, ClusterName.BLUE, version, List.of(delayedUser), List.of(), endedEpoch, delayedObligations,
                List.of(upsert(delayedUser, "delayed-" + delayedUser.substring(0, 8))));
        try {
            environment.controller().capture("SLEEPING");
            environment.recordAgain();
            String epoch = SharedEnvironment.epoch();
            assertNotNull(epoch);
            assertFalse(endedEpoch.equals(epoch), "the wake starts a new epoch");
            KeycloakNode green = environment.greenNode();
            SwitchyardBatch current = Sealing.protectedBatch(key, ClusterName.BLUE, version, List.of(currentUser), List.of(), epoch, currentObligations,
                    List.of(upsert(currentUser, "current-" + currentUser.substring(0, 8))));
            Map<String, Integer> statuses = new LinkedHashMap<>();
            statuses.put("delayed", SharedEnvironment.apply(green, secret, delayed).statusCode());
            statuses.put("relabelled", SharedEnvironment.apply(green, secret, withEpoch(delayed, epoch)).statusCode());
            statuses.put("missing", SharedEnvironment.apply(green, secret, withEpoch(current, null)).statusCode());
            assertEquals(Map.of("delayed", 409, "relabelled", 422, "missing", 400), statuses);
            assertEquals(404, green.admin().send("GET", REALM_PATH + "/users/" + delayedUser, "").statusCode(), "the delayed batch changes nothing");
            assertEquals(404, green.admin().send("GET", REALM_PATH + "/users/" + currentUser, "").statusCode(), "a batch without an epoch changes nothing");
            assertEquals("0", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_receipt WHERE obligation_id IN ('" + delayedObligations.get(0)
                    + "', '" + currentObligations.get(0) + "')").strip(), "a refused batch commits no receipt");

            assertEquals(200, SharedEnvironment.apply(green, secret, current).statusCode());
            assertEquals(200, green.admin().send("GET", REALM_PATH + "/users/" + currentUser, "").statusCode(), "a batch of the new epoch applies");
        } finally {
            environment.recordAgain();
            backToBlue();
        }
    }

    private static UserUpsert upsert(String userId, String username) {
        return new UserUpsert(userId, username, username + "@example.org", true, "Sealed", "User", true, null, List.of(), 0, null, Map.of(), List.of(),
                List.of(), List.of(), Map.of(), List.of(), List.of(), List.of(), List.of(), null, null);
    }

    private static SwitchyardBatch withEpoch(SwitchyardBatch batch, String epoch) {
        return new SwitchyardBatch(batch.schemaVersion(), batch.batchId(), batch.sourceCluster(), batch.sourceVersion(), batch.keyId(), batch.realm(),
                batch.createdAt(), batch.userIds(), batch.sessionIds(), batch.singleUseKeys(), batch.items(), batch.unguarded(), epoch,
                batch.attemptId());
    }

    /**
     * T-410 repeated with the state and obligations that the application created (R-SPI-87): a change that BLUE records while GREEN does not answer
     * keeps its obligation and BLUE's state across a restart of BLUE and of the controller, which loses its queue, and reaches GREEN once it answers.
     */
    @Test
    void obligationsAndStateThatTheApplicationCreatedSurviveARestartOfTheSourceAndReachTheTarget() {
        KeycloakNode green = environment.greenNode();
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        String owner = "user:" + user.id();
        String userPath = REALM_PATH + "/users/" + user.id();
        String state = blueState();
        try {
            green.pause();
            KeycloakNode blue = environment.blueNode();
            ObjectNode representation = (ObjectNode) blue.admin().get(userPath);
            representation.put("firstName", "Restarted");
            blue.admin().put(userPath, representation);
            Await.until(TIMEOUT, "the controller accepts the change", () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState("BLUE", owner)));
            String obligations = obligations(owner);
            assertFalse(obligations.isBlank(), "the change's obligations");

            environment.stopBlue();
            environment.restartController();
            environment.startStoppedBlue();
            assertEquals(state, blueState(), "BLUE's recording state survives its restart");
            assertEquals(obligations, obligations(owner), "the change's obligations survive BLUE's restart");
        } finally {
            green.unpause();
        }
        Await.until(TIMEOUT, "GREEN applies the change that only BLUE's outbox still holds",
                () -> "Restarted".equals(green.admin().get(userPath).path("firstName").asText()));
        Await.until(TIMEOUT, "BLUE's outbox confirms the change", () -> dispatchState("BLUE", owner).isEmpty());
        awaitDelivered();
    }

    // BLUE's recording state that the decisions wrote, without the columns a restart may refresh
    private static String blueState() {
        return environment.queryBlueDatabase("SELECT capture_mode, route, active_source, epoch, generation, destination, clone_marker FROM switchyard_state").strip();
    }

    // the obligation IDs of an owner's outbox entries on BLUE, one per line
    private static String obligations(String owner) {
        return environment.queryBlueDatabase("SELECT obligation_id FROM switchyard_outbox WHERE source_cluster = 'BLUE' AND owner_key = '" + owner
                + "' ORDER BY obligation_id").strip();
    }

    // the IDs of a cluster's dead letters of an entity, such as user:<id>
    private static List<String> deadLetterIds(KeycloakNode node, String entity) {
        return node.admin().get(OUTBOX).get("deadLetters").valueStream().filter(entry -> entity.equals(entry.path("entity").asText()))
                .map(entry -> entry.get("id").asText()).toList();
    }

    // the BLUE database sessions that wait for a lock on a dispatch row, one ID per line
    private static String waitingSettles() {
        return environment.queryBlueDatabase("SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%switchyard_dispatch%'"
                + " AND pid <> pg_backend_pid()");
    }

    // the shared environment's state for the next test: mode BLUE, and every change delivered
    private static void backToBlue() {
        ControllerNode controller = environment.controller();
        if (!"BLUE".equals(controller.status().path("mode").asText())) {
            controller.cutover("BLUE");
        }
        awaitDelivered();
    }

    // keepState false: the controller restarts without its state file, finds the drain in the clusters' decisions once both answer (R-TST-39)
    private static void closeAcrossARestart(String source, String target, boolean keepState) throws Exception {
        ProxyNode proxy = environment.proxy();
        ControllerNode controller = environment.controller();
        String clientSecret = environment.secrets().clientSecret();
        UnaryOperator<String> sourceDatabase = database(source);
        KeycloakNode targetNode = node(target);
        TestUser user = createUser(environment.blueNode());
        awaitDelivered();
        Browser browser = new Browser(proxy.publicUrl(), proxy.publicUrl());
        browser.openLoginForm();
        awaitDelivered();

        controller.cutover(target, Duration.ofMinutes(10));
        CompletableFuture<String> lock = null;
        boolean controllerPaused = false;
        boolean targetPaused = false;
        try {
            // the drain sends the login to the source, where its last step waits to store the session, so that step is in flight while the drain closes
            lock = holdInDatabase(sourceDatabase, "LOCK TABLE offline_user_session IN SHARE MODE", "46");
            CompletableFuture<String> submitted = CompletableFuture.supplyAsync(() -> browser.submitLoginForm(user.username(), user.password()));
            Await.until(Duration.ofSeconds(30), "the login waits to store its session on " + source, () -> !sourceDatabase.apply(
                    "SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE '%offline_user_session%' AND pid <> pg_backend_pid()").isBlank());
            controller.cutover(target, Duration.ZERO);
            Await.until(Duration.ofSeconds(10), "the closing step", () -> "CLOSING".equals(controller.status().path("cutover").path("step").asText()));

            controller.pause();
            controllerPaused = true;
            releaseInDatabase(sourceDatabase, "46", lock);
            lock = null;
            String code = Browser.codeOf(submitted.get(60, TimeUnit.SECONDS));
            assertTrue(code.endsWith("~sy-" + source.toLowerCase(Locale.ROOT)), source + " completes the login that it started: " + code);
            String sid = code.split("\\.")[1];
            assertEquals("PENDING", dispatchState(source, "session:" + sid), "the committed change waits unsent in " + source + "'s outbox");
            JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl()).redeem(code, clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText());
            // the target is not ready, so the accepted batch is still in the controller's queue when it restarts
            targetNode.pause();
            targetPaused = true;
            controller.unpause();
            controllerPaused = false;
            Await.until(TIMEOUT, target + " is not ready", () -> !controller.status().path("targets").path(target).path("ready").asBoolean(true));
            Await.until(TIMEOUT, "the controller accepts the change",
                    () -> Set.of("QUEUED", "IN_FLIGHT").contains(dispatchState(source, "session:" + sid)));
            String lost = incarnation(source, "session:" + sid);
            assertEquals("DRAINING_TO_" + target, controller.status().get("mode").asText(), "the switch waits for the accepted change");

            ControllerNode restarted = keepState ? environment.restartController() : environment.restartControllerWithoutState();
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
            // the kept state lists the proxy as active before it has polled the restarted controller, and until then it holds requests
            Await.until(TIMEOUT, "the proxy polls the restarted controller", () -> restarted.status().path("controller").path("proxies").valueStream()
                    .allMatch(p -> "CURRENT".equals(p.path("counters").path("availability").asText())));
            assertNotNull(session(node(target), user.id(), sid), "the lost change reached " + target + " before the switch completed");
            tokens = new Browser(environment.proxy().publicUrl(), environment.proxy().publicUrl()).refresh(tokens.get("refresh_token").asText(), clientSecret);
            assertEquals(sid, Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText(), "the same session on " + target);
            awaitDelivered();
        } finally {
            if (targetPaused) {
                targetNode.unpause();
            }
            if (lock != null) {
                releaseInDatabase(sourceDatabase, "46", lock);
            }
            if (controllerPaused) {
                environment.controller().unpause();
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
