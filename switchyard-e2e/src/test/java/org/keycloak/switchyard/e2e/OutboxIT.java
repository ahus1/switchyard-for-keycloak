// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.REALM_PATH;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.awaitDelivered;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;
import static org.keycloak.switchyard.e2e.SharedEnvironment.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.Jaeger.Trace;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * The outbox on every supported version: what a cluster cannot send waits in its database, the relay sends it once the proxy answers, an
 * administrator requeues and removes dead letters, sleeping removes the ended cycle's entries, and a clone turns the other cluster's entries
 * into receipts (R-SPI-85, R-SPI-103, R-SPI-105, R-SPI-113).
 */
class OutboxIT {

    private static final String OUTBOX = REALM_PATH + "/switchyard/outbox";

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @AfterEach
    void restore() {
        environment.recordAgain();
        environment.greenNode().admin().send("DELETE", OUTBOX + "?all=true", "");
        awaitCapture("RECORDING");
        awaitDelivered();
    }

    @Test
    void pausedProxyLeavesEntriesThatTheRelaySends() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        TestUser onGreen = createUser(blueNode);
        TestUser onBlue = createUser(blueNode);
        awaitDelivered();
        long startMicros = System.currentTimeMillis() * 1000;

        String greenSid;
        String blueSid;
        environment.controller().pause();
        try {
            greenSid = sid(new Browser(environment.publicUrl(), greenNode.baseUrl()).login(onGreen.username(), onGreen.password(), clientSecret));
            blueSid = sid(new Browser(environment.publicUrl(), blueNode.baseUrl()).login(onBlue.username(), onBlue.password(), clientSecret));

            assertTrue(entities(greenNode.admin().get(OUTBOX).get("pending")).contains("session:" + greenSid), "the login's session waits on GREEN");
            assertTrue(entities(blueNode.admin().get(OUTBOX).get("pending")).contains("session:" + blueSid), "the login's session waits on BLUE");
        } finally {
            environment.controller().unpause();
            environment.controller().awaitClockAgreement();
        }

        awaitNoEntries(greenNode, "session:" + greenSid);
        Await.until(TIMEOUT, "GREEN's session on BLUE", () -> session(blueNode, onGreen.id(), greenSid) != null);
        awaitNoEntries(blueNode, "session:" + blueSid);
        Await.until(TIMEOUT, "BLUE's session on GREEN", () -> session(greenNode, onBlue.id(), blueSid) != null);

        Jaeger jaeger = new Jaeger(environment);
        AtomicReference<String> linked = new AtomicReference<>();
        Await.until(TIMEOUT, "a relay span of GREEN that links to the trace of an entry", () -> {
            for (Trace trace : jaeger.traces("keycloak-green", "switchyard relay", startMicros)) {
                for (JsonNode span : trace.all("switchyard relay")) {
                    for (JsonNode reference : span.path("references")) {
                        String traceId = reference.path("traceID").asText();
                        if (!traceId.isEmpty() && !traceId.equals(trace.id())) {
                            linked.set(traceId);
                            return true;
                        }
                    }
                }
            }
            return false;
        });
        Trace entryTrace = jaeger.trace(linked.get());
        assertTrue(entryTrace.spans().stream().anyMatch(span -> "keycloak-green".equals(entryTrace.service(span))),
                "the linked trace is the request on GREEN that wrote the entry");
    }

    @Test
    void deadLettersAreRequeuedRemovedAndPurgedWhileLaterChangesGoThrough() {
        KeycloakNode blueNode = environment.blueNode();
        KeycloakNode greenNode = environment.greenNode();
        String clientSecret = environment.secrets().clientSecret();
        List<TestUser> users = List.of(createUser(blueNode), createUser(blueNode), createUser(blueNode));
        awaitDelivered();

        List<String> sids = new ArrayList<>();
        List<String> refreshTokens = new ArrayList<>();
        environment.controller().pause();
        try {
            for (TestUser user : users) {
                JsonNode tokens = new Browser(environment.publicUrl(), greenNode.baseUrl()).login(user.username(), user.password(), clientSecret);
                refreshTokens.add(tokens.get("refresh_token").asText());
                sids.add(sid(tokens));
            }
            for (String sid : sids) {
                // an entry the relay cannot read, as a payload of another release or a damaged row would be
                environment.queryGreenDatabase("UPDATE switchyard_outbox SET sealed_item = 'x' || sealed_item WHERE source_cluster = 'GREEN'"
                        + " AND owner_key = 'session:" + sid + "'");
            }
        } finally {
            environment.controller().unpause();
            environment.controller().awaitClockAgreement();
        }

        // the relay cannot read a group with a damaged entry, so the whole group becomes a dead letter (R-SPI-113)
        List<String> sessions = sids.stream().map(sid -> "session:" + sid).toList();
        Await.until(TIMEOUT, "the three sessions dead letters on GREEN", () -> {
            JsonNode listed = greenNode.admin().get(OUTBOX);
            return entities(listed.get("pending")).stream().noneMatch(sessions::contains)
                    && entities(listed.get("deadLetters")).containsAll(sessions);
        });
        int deadLetters = deadLetters(greenNode).size();
        Await.until(TIMEOUT, "the dead letters in the proxy's status",
                () -> environment.controller().status().get("targets").get("GREEN").get("capture").path("outbox").path("deadLetters").asLong() == deadLetters);

        new Browser(environment.publicUrl(), greenNode.baseUrl()).refresh(refreshTokens.get(0), clientSecret);
        Await.until(TIMEOUT, "a later change of a dead-lettered session on BLUE", () -> session(blueNode, users.get(0).id(), sids.get(0)) != null);

        // requeue the second after repairing it, remove the third, and leave the first for the sleep
        List<String> repaired = deadLetterIds(greenNode, sids.get(1));
        for (String id : repaired) {
            environment.queryGreenDatabase("UPDATE switchyard_outbox SET sealed_item = substr(sealed_item, 2) WHERE obligation_id = '" + id
                    + "' AND sealed_item LIKE 'x%'");
        }
        HttpResponse<String> requeued = greenNode.admin().send("POST", OUTBOX + "/requeue?" + query(repaired), "");
        assertEquals(200, requeued.statusCode(), requeued.body());
        assertTrue(requeued.body().contains("\"requeued\":" + repaired.size()), requeued.body());
        Await.until(TIMEOUT, "the requeued session on BLUE", () -> session(blueNode, users.get(1).id(), sids.get(1)) != null);

        List<String> removing = deadLetterIds(greenNode, sids.get(2));
        HttpResponse<String> removed = greenNode.admin().send("DELETE", OUTBOX + "?" + query(removing), "");
        assertEquals(200, removed.statusCode(), removed.body());
        assertTrue(removed.body().contains("\"removed\":" + removing.size()), removed.body());
        assertEquals(List.of(sessions.get(0)), entities(deadLetters(greenNode)).stream().distinct().toList(), "the first session's dead letters stay");

        environment.controller().capture("SLEEPING");
        awaitCapture("SLEEPING");
        awaitOutboxEmpty(greenNode);
        // R-SPI-85: sleeping ends the cycle, whose entries, dead letters included, the extension removes
        Await.until(TIMEOUT, "GREEN's entries removed",
                () -> "0".equals(environment.queryGreenDatabase("SELECT count(*) FROM switchyard_outbox WHERE source_cluster = 'GREEN'").strip()));
    }

    // R-SPI-105: a node starting on a database that holds the other cluster's entries turns them into receipts before it accepts batches
    @Test
    void cloneOfTheOtherClusterTurnsItsEntriesIntoReceipts() {
        KeycloakNode greenNode = environment.greenNode();
        String realmId = greenNode.admin().get(REALM_PATH).get("id").asText();
        String epoch = environment.queryGreenDatabase("SELECT epoch FROM switchyard_state WHERE epoch IS NOT NULL").strip();
        String obligation = UUID.randomUUID().toString();
        String group = UUID.randomUUID().toString();
        // an entry BLUE wrote before the clone; the restart sees it as a GREEN node starting on the cloned database does
        environment.queryGreenDatabase("INSERT INTO switchyard_dispatch (group_id, source_cluster, epoch, bucket, state, version) VALUES ('" + group
                + "', 'BLUE', '" + epoch + "', 0, 'PENDING', 0)");
        environment.queryGreenDatabase("INSERT INTO switchyard_outbox (obligation_id, source_cluster, epoch, realm_id, group_id, group_position, bucket,"
                + " kind, owner_key, sealed_item, created_at) VALUES ('" + obligation + "', 'BLUE', '" + epoch + "', '" + realmId + "', '" + group
                + "', 0, 0, 'USER_UPSERT', 'user:" + UUID.randomUUID() + "', '{}', 0)");
        assertEquals("1", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_outbox WHERE obligation_id = '" + obligation + "'").strip());

        KeycloakNode restarted = environment.restartGreen();

        assertEquals("0", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_outbox WHERE obligation_id = '" + obligation + "'").strip());
        assertEquals("0", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_dispatch WHERE group_id = '" + group + "'").strip());
        assertEquals("1", environment.queryGreenDatabase("SELECT count(*) FROM switchyard_receipt WHERE obligation_id = '" + obligation
                + "' AND source_cluster = 'BLUE'").strip(), "the receipt of BLUE's entry");
        assertTrue(restarted.logs().contains("Switchyard turned 1 outbox entries of the other cluster, which this database inherited, into receipts"),
                "GREEN logs the isolation");
    }

    private static String sid(JsonNode tokens) {
        return Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();
    }

    private static List<String> entities(JsonNode entries) {
        return entries.valueStream().map(entry -> entry.get("entity").asText()).toList();
    }

    private static JsonNode deadLetters(KeycloakNode node) {
        return node.admin().get(OUTBOX).get("deadLetters");
    }

    private static List<String> deadLetterIds(KeycloakNode node, String sid) {
        List<String> ids = deadLetters(node).valueStream().filter(entry -> ("session:" + sid).equals(entry.get("entity").asText()))
                .map(entry -> entry.get("id").asText()).toList();
        assertFalse(ids.isEmpty(), "dead letters of session " + sid);
        return ids;
    }

    private static String query(List<String> ids) {
        return String.join("&", ids.stream().map(id -> "id=" + id).toList());
    }

    // R-APL-37, R-TST-34: only the controller's secret settles outcomes, and an outcome of an attempt the store no longer holds changes nothing
    @Test
    void outcomesNeedTheSecretAndAStaleOneIsAcknowledged() {
        KeycloakNode blueNode = environment.blueNode();
        String secret = environment.secrets().switchyardSecret();
        String stale = "{\"source\":\"BLUE\",\"realm\":\"" + SwitchyardEnvironment.REALM + "\",\"recordingEpoch\":\"" + UUID.randomUUID()
                + "\",\"attempts\":[{\"attemptId\":\"" + UUID.randomUUID() + "\",\"failures\":[]}]}";

        assertEquals(401, outcomes(blueNode, "wrong-secret", stale).statusCode());
        HttpResponse<String> answer = outcomes(blueNode, secret, stale);
        assertEquals(204, answer.statusCode(), answer.body());
        HttpResponse<String> repeated = outcomes(blueNode, secret, stale);
        assertEquals(204, repeated.statusCode(), repeated.body());
        HttpResponse<String> otherSource = outcomes(blueNode, secret, stale.replace("\"BLUE\"", "\"GREEN\""));
        assertEquals(400, otherSource.statusCode(), otherSource.body());
    }

    private static HttpResponse<String> outcomes(KeycloakNode node, String secret, String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(node.baseUrl() + "/realms/" + SwitchyardEnvironment.REALM + "/switchyard/outcomes"))
                .header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void awaitNoEntries(KeycloakNode node, String entity) {
        Await.until(TIMEOUT, node.name() + " without entries of " + entity, () -> {
            JsonNode listed = node.admin().get(OUTBOX);
            return !entities(listed.get("pending")).contains(entity) && !entities(listed.get("deadLetters")).contains(entity);
        });
    }

    private static void awaitOutboxEmpty(KeycloakNode node) {
        Await.until(TIMEOUT, node.name() + "'s outbox empty", () -> {
            JsonNode listed = node.admin().get(OUTBOX);
            return listed.get("pending").isEmpty() && listed.get("deadLetters").isEmpty();
        });
    }

    private static void awaitCapture(String state) {
        Await.until(TIMEOUT, "both clusters " + state, () -> {
            JsonNode targets = environment.controller().status().get("targets");
            return state.equals(targets.get("BLUE").get("capture").path("state").asText())
                    && state.equals(targets.get("GREEN").get("capture").path("state").asText());
        });
    }
}
