// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.proxy.ManagementRoutes;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

/** The clearing of failed batches (R-PRX-107, R-LOG-1, R-STA-25, D-285). */
@QuarkusTest
@TestProfile(FailedClearTest.Profile.class)
class FailedClearTest {

    private static final int GREEN_PORT = 19121;
    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static Vertx vertx;

    @BeforeAll
    static void startGreenStub() throws Exception {
        vertx = Vertx.vertx();
        vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.path().equals("/realms/master/switchyard/capture")) {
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
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final java.util.logging.Logger logger = java.util.logging.Logger.getLogger(ManagementRoutes.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            lines.add(record.getLevel() + " " + new java.util.logging.SimpleFormatter().formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void capture() {
        logger.setLevel(Level.INFO);
        logger.addHandler(handler);
    }

    @AfterEach
    void release() {
        logger.removeHandler(handler);
    }

    private HttpResponse<String> clear(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/queue/failed/clear"))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode green() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status")).header("Authorization", SECRET);
        return mapper.readTree(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body()).get("targets").get("GREEN");
    }

    private void fail(int count) {
        List<Long> seqIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            seqIds.add(store.store(batch(ClusterName.BLUE, "clear-u" + i)));
        }
        for (long seqId : seqIds) {
            assertTrue(store.claim(ClusterName.GREEN, seqId).isPresent());
            store.complete(seqId, DeliveryOutcome.FAILED, "bad");
        }
    }

    private boolean hasFailedBatchesCode(JsonNode target) {
        for (JsonNode code : target.get("codes")) {
            if (code.asText().equals("FAILED_BATCHES")) {
                return true;
            }
        }
        return false;
    }

    @Test
    void clearsTheListAndTheOmittedCountKeepsTheTotalAndLogsTheCaller() throws Exception {
        await("GREEN to be ready").pollInterval(Duration.ofMillis(10)).until(() -> readiness.isReady(ClusterName.GREEN));
        store.purge(ClusterName.GREEN);
        long failedBefore = green().get("failed").asLong();
        fail(103);

        JsonNode before = green();
        assertEquals(100, before.get("failedBatches").size());
        assertEquals(3, before.get("failedBatchesOmitted").asLong());
        assertEquals(failedBefore + 103, before.get("failed").asLong());
        assertTrue(hasFailedBatchesCode(before), before.toString());
        assertTrue(before.get("verdict").asText().equals("PROBLEM"), before.toString());

        lines.clear();
        var response = clear("{\"target\":\"GREEN\"}", SECRET);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(mapper.readTree("{\"target\":\"GREEN\",\"cleared\":103}"), mapper.readTree(response.body()));
        var logged = lines.stream().filter(l -> l.contains("Clearing of failed batches")).toList();
        assertEquals(1, logged.size(), lines.toString());
        assertTrue(logged.get(0).contains("INFO Clearing of failed batches by 127.0.0.1: target GREEN, 103 failed batches cleared"), logged.get(0));

        JsonNode after = green();
        assertEquals(0, after.get("failedBatches").size());
        assertEquals(0, after.get("failedBatchesOmitted").asLong());
        assertEquals(failedBefore + 103, after.get("failed").asLong());
        assertTrue(!hasFailedBatchesCode(after), after.toString());
        assertTrue(after.get("verdict").asText().equals("OK"), after.toString());

        assertEquals(0, mapper.readTree(clear("{\"target\":\"GREEN\"}", SECRET).body()).get("cleared").asLong(), "nothing open is not refused");
    }

    @Test
    void theVerdictHoldsWhileOnlyOmittedBatchesAreOpen() throws Exception {
        await("GREEN to be ready").pollInterval(Duration.ofMillis(10)).until(() -> readiness.isReady(ClusterName.GREEN));
        store.clearFailed(ClusterName.GREEN);
        fail(101);
        try {
            assertTrue(hasFailedBatchesCode(green()));
            assertEquals(1, green().get("failedBatchesOmitted").asLong());
        } finally {
            store.clearFailed(ClusterName.GREEN);
        }
    }

    @Test
    void needsTheSecret() throws Exception {
        assertEquals(401, clear("{\"target\":\"GREEN\"}", null).statusCode());
        assertEquals(401, clear("{\"target\":\"GREEN\"}", "Bearer wrong").statusCode());
    }

    @Test
    void refusesAMissingOrUnknownTarget() throws Exception {
        assertEquals(400, clear("not json", SECRET).statusCode());
        assertEquals(400, clear("{}", SECRET).statusCode());
        assertEquals(400, clear("{\"target\":\"RED\"}", SECRET).statusCode());
    }
}
