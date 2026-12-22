// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.state.StateStore;
@QuarkusTest
@TestProfile(PurgeTest.Profile.class)
class PurgeTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static final int GREEN_PORT = 19093;
    private static volatile boolean greenReady;
    private static Vertx vertx;

    @BeforeAll
    static void startGreenStub() throws Exception {
        vertx = Vertx.vertx();
        vertx.createHttpServer()
                .requestHandler(request -> {
                    if (greenReady && request.path().equals("/realms/master/switchyard/capture")) {
                        request.response().putHeader("Content-Type", "application/json").end(
                                "{\"cluster\":\"GREEN\",\"record\":{\"state\":\"SLEEPING\",\"storedAt\":1},"
                                        + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}");
                    } else {
                        request.response().setStatusCode(503).end();
                    }
                })
                .listen(GREEN_PORT).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopGreenStub() throws Exception {
        greenReady = false;
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Inject
    ReadinessMonitor readiness;

    private void awaitGreenReady(boolean expected) {
        greenReady = expected;
        await("GREEN readiness to become " + expected).pollInterval(Duration.ofMillis(10))
                .until(() -> readiness.isReady(ClusterName.GREEN) == expected);
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> purge(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/queue/purge"))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> purge(String target) throws Exception {
        return purge("{\"target\":\"" + target + "\"}", "Bearer test-secret-at-least-32-bytes-long");
    }

    private long store(ClusterName source, String user) {
        return store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4",
                "0123456789abcdef", "purge-realm", 1L, List.of(user), List.of(), null, List.of(), null, null, null, null));
    }

    private void setMode(Mode mode) {
        assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
    }

    private List<String> queueIds() {
        return List.of(store.queueId(ClusterName.BLUE), store.queueId(ClusterName.GREEN));
    }

    @Test
    void purgesTheQueueOfTheClusterThatIsNotRoutedTo() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        List<String> ids = queueIds();
        long first = store(ClusterName.BLUE, "purge-u1");
        store(ClusterName.BLUE, "purge-u2");
        long last = store(ClusterName.BLUE, "purge-u3");
        long claimed = store(ClusterName.BLUE, "purge-u4");
        assertTrue(store.claim(ClusterName.GREEN, claimed).isPresent());

        var response = purge("GREEN");
        assertEquals(200, response.statusCode());
        assertEquals(ids.get(0), store.queueId(ClusterName.BLUE), "a purge replaces only the purged queue's ID (R-PRX-37)");
        assertNotEquals(ids.get(1), store.queueId(ClusterName.GREEN));
        JsonNode body = mapper.readTree(response.body());
        assertEquals("GREEN", body.get("target").asText());
        assertEquals(3, body.get("purged").asLong());
        assertEquals(first, body.get("fromSeqId").asLong());
        assertEquals(last, body.get("toSeqId").asLong());
        assertEquals(1, store.open(ClusterName.GREEN).size());
        assertEquals(claimed, store.open(ClusterName.GREEN).getFirst().seqId());
        assertEquals(1, store.stats(ClusterName.GREEN).inFlight());
        assertEquals(0, store.stats(ClusterName.GREEN).pending());

        JsonNode none = mapper.readTree(purge("GREEN").body());
        assertEquals(0, none.get("purged").asLong());
        assertTrue(none.get("fromSeqId").isNull());
        store.complete(claimed, org.keycloak.switchyard.common.DeliveryOutcome.APPLIED, null);
    }

    // R-PRX-37
    @Test
    void purgesTheSpilledBatchesAndTheParkedKeysAndAnswersWithTheirNumber() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        var limits = new SwitchyardEventStore.Limits(300, 16L * 1024 * 1024 + 100_000, true);
        long first = 0;
        long last = 0;
        for (int i = 0; i < 4; i++) {
            last = store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "purge-realm", 1L,
                    List.of("purge-s" + i), List.of(), null, List.of(), null, null, null, null), 100, limits, false).seqIdOrThrow();
            first = i == 0 ? last : first;
        }
        store.store(InMemoryEventStoreTest.itemBatch(ClusterName.GREEN, InMemoryEventStoreTest.upsert("purge-parked")), 1,
                new SwitchyardEventStore.Limits(1_000_000, 1_000_000, false, true), false);
        assertEquals(1, store.stats(ClusterName.GREEN).spilledBatches());
        assertEquals(1, store.stats(ClusterName.GREEN).parkedKeys());

        JsonNode body = mapper.readTree(purge("GREEN").body());

        assertEquals(4, body.get("purged").asLong(), "three in memory and one spilled");
        assertEquals(first, body.get("fromSeqId").asLong());
        assertEquals(last, body.get("toSeqId").asLong());
        assertEquals(1, body.get("parkedKeys").asLong());
        var stats = store.stats(ClusterName.GREEN);
        assertEquals(0, stats.spilledBatches());
        assertEquals(0, stats.parkedKeys());
        assertFalse(stats.behindSpill());
        assertEquals(0, mapper.readTree(purge("GREEN").body()).get("parkedKeys").asLong());
    }

    // R-PRX-37
    @Test
    void clearsTheFailedBatchesAndAnswersWithTheirNumber() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        List<Long> stored = new java.util.ArrayList<>();
        for (int i = 0; i < 102; i++) {
            stored.add(store(ClusterName.BLUE, "purge-failed" + i));
        }
        for (long seqId : stored) {
            assertTrue(store.claim(ClusterName.GREEN, seqId).isPresent());
            store.complete(seqId, org.keycloak.switchyard.common.DeliveryOutcome.FAILED, "bad");
        }
        long failedTotal = store.stats(ClusterName.GREEN).failed();
        assertEquals(100, store.failed(ClusterName.GREEN).size());

        JsonNode body = mapper.readTree(purge("GREEN").body());

        assertEquals(102, body.get("failedBatches").asLong(), "the list and the omitted count");
        assertEquals(0, body.get("purged").asLong());
        assertEquals(List.of(), store.failed(ClusterName.GREEN));
        var stats = store.stats(ClusterName.GREEN);
        assertEquals(0, stats.failedOmitted());
        assertEquals(0, stats.failedOpen());
        assertEquals(failedTotal, stats.failed());
        assertEquals(0, mapper.readTree(purge("GREEN").body()).get("failedBatches").asLong());
    }

    @Test
    void rejectsARequestWithoutOrWithAWrongSecret() throws Exception {
        assertEquals(401, purge("{\"target\":\"GREEN\"}", null).statusCode());
        assertEquals(401, purge("{\"target\":\"GREEN\"}", "Bearer wrong").statusCode());
    }

    @Test
    void rejectsAMalformedBodyOrAnUnknownTarget() throws Exception {
        setMode(Mode.BLUE);
        assertEquals(400, purge("not json", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(400, purge("{}", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(400, purge("RED").statusCode());
    }

    @Test
    void rejectsAPurgeWhileDrainingAndKeepsTheQueue() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        store(ClusterName.BLUE, "purge-draining");
        setMode(Mode.DRAINING_TO_GREEN);
        List<String> ids = queueIds();
        for (ClusterName target : ClusterName.values()) {
            Refusals.assertRefusal(purge(target.name()), 409, StatusCode.PURGE_WHILE_DRAINING, "DRAINING_TO_GREEN", "wait until draining ends");
        }
        assertEquals(1, store.stats(ClusterName.GREEN).pending());
        assertEquals(ids, queueIds(), "a refused purge changes neither ID (R-TST-35)");
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
    }

    @Test
    void rejectsAPurgeForTheClusterTheModeRoutesTo() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        List<String> ids = queueIds();
        Refusals.assertRefusal(purge("BLUE"), 409, StatusCode.PURGE_ROUTED_TARGET, "routes to it", "switch to a mode that does not route to BLUE");
        assertEquals(ids, queueIds(), "a refused purge changes neither ID (R-TST-35)");

        setMode(Mode.GREEN);
        store(ClusterName.BLUE, "purge-routed");
        Refusals.assertRefusal(purge("GREEN"), 409, StatusCode.PURGE_ROUTED_TARGET, "routes to it", "switch to a mode");
        assertEquals(1, store.stats(ClusterName.GREEN).pending());
        assertEquals(200, purge("BLUE").statusCode());
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
    }

    @Test
    void rejectsAPurgeForAClusterThatIsReadyUntilItIsDown() throws Exception {
        setMode(Mode.BLUE);
        store.purge(ClusterName.GREEN);
        awaitGreenReady(true);
        List<String> ids = queueIds();
        try {
            Refusals.assertRefusal(purge("GREEN"), 409, StatusCode.PURGE_READY_TARGET, "is ready", "stop cluster GREEN");
            assertEquals(ids, queueIds(), "a refused purge changes neither ID (R-TST-35)");
        } finally {
            awaitGreenReady(false);
        }
        assertEquals(200, purge("GREEN").statusCode());
    }
}
