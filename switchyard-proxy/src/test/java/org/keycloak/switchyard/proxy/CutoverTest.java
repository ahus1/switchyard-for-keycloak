// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** Cutover requests against stub clusters whose readiness the test controls (R-PRX-10 … R-PRX-13, R-PRX-15). */
@QuarkusTest
@TestProfile(CutoverTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CutoverTest {

    private static final int OLD_PORT = 19091;
    private static final int NEW_PORT = 19092;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.initial-mode", "NEW",
                    "switchyard.clusters.old.url", "http://localhost:" + OLD_PORT,
                    "switchyard.clusters.new.url", "http://localhost:" + NEW_PORT,
                    "switchyard.clusters.old.management-url", "http://localhost:" + OLD_PORT,
                    "switchyard.clusters.new.management-url", "http://localhost:" + NEW_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static final class Stub {
        final HttpServer server;
        volatile boolean ready;
        volatile Promise<Void> gate;

        Stub(Vertx vertx, int port) throws Exception {
            server = vertx.createHttpServer().requestHandler(request -> {
                if (request.path().equals("/health/ready")) {
                    request.response().setStatusCode(ready ? 200 : 503).end();
                    return;
                }
                request.body().onSuccess(body -> {
                    Promise<Void> g = gate;
                    if (g == null) {
                        request.response().setStatusCode(204).end();
                    } else {
                        g.future().onSuccess(v -> request.response().setStatusCode(204).end());
                    }
                });
            }).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static Vertx vertx;
    private static final Map<ClusterName, Stub> STUBS = new EnumMap<>(ClusterName.class);

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    ModeStore modes;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    Ingestion ingestion;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        STUBS.put(ClusterName.OLD, new Stub(vertx, OLD_PORT));
        STUBS.put(ClusterName.NEW, new Stub(vertx, NEW_PORT));
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> cutover(String query, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/cutover" + query))
                .POST(HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> cutover(Mode mode) throws Exception {
        return cutover("?mode=" + mode, "Bearer test-secret");
    }

    private void setReady(boolean oldReady, boolean newReady) throws Exception {
        STUBS.get(ClusterName.OLD).ready = oldReady;
        STUBS.get(ClusterName.NEW).ready = newReady;
        await(() -> readiness.isReady(ClusterName.OLD) == oldReady && readiness.isReady(ClusterName.NEW) == newReady);
    }

    private void setMode(Mode mode) {
        assertTrue(modes.compareAndSet(modes.current(), mode));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition not met in time");
            Thread.sleep(5);
        }
    }

    private static SwitchyardBatch batchFrom(ClusterName source) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "cutover-realm", 1L,
                List.of("cutover-user"), List.of(new SessionLogout("cutover-session", "cutover-user")));
    }

    @Test
    @Order(1)
    void startsInTheConfiguredInitialMode() {
        assertEquals(Mode.NEW, modes.current());
    }

    @Test
    void performsEveryAllowedTransition() throws Exception {
        setReady(true, true);
        record Step(Mode from, Mode to) {
        }
        for (Step step : List.of(
                new Step(Mode.OLD, Mode.DRAINING_TO_NEW),
                new Step(Mode.DRAINING_TO_NEW, Mode.NEW),
                new Step(Mode.DRAINING_TO_NEW, Mode.OLD),
                new Step(Mode.NEW, Mode.DRAINING_TO_OLD),
                new Step(Mode.DRAINING_TO_OLD, Mode.OLD),
                new Step(Mode.DRAINING_TO_OLD, Mode.NEW))) {
            setMode(step.from());
            var response = cutover(step.to());
            assertEquals(200, response.statusCode(), step.toString());
            assertEquals("{\"mode\":\"" + step.to() + "\"}", response.body());
            assertEquals(step.to(), modes.current());
        }
    }

    @Test
    void rejectsDisallowedTransitionsAndKeepsTheMode() throws Exception {
        setReady(true, true);
        setMode(Mode.OLD);
        for (Mode target : List.of(Mode.NEW, Mode.DRAINING_TO_OLD, Mode.OLD)) {
            var response = cutover(target);
            assertEquals(409, response.statusCode(), target.toString());
            assertTrue(response.body().contains("not allowed"));
            assertEquals(Mode.OLD, modes.current());
        }
    }

    @Test
    void rejectsATargetThatIsNotReady() throws Exception {
        setMode(Mode.OLD);
        setReady(true, false);
        var response = cutover(Mode.DRAINING_TO_NEW);
        assertEquals(409, response.statusCode());
        assertTrue(response.body().contains("NEW is not ready"));
        assertEquals(Mode.OLD, modes.current());

        setMode(Mode.DRAINING_TO_NEW);
        setReady(false, true);
        assertEquals(409, cutover(Mode.OLD).statusCode());
        assertEquals(Mode.DRAINING_TO_NEW, modes.current());
        assertEquals(200, cutover(Mode.NEW).statusCode());
    }

    @Test
    void rejectsATargetWithABacklog() throws Exception {
        setMode(Mode.OLD);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.NEW).gate = gate;
        try {
            store.store(batchFrom(ClusterName.OLD));
            await(() -> store.stats(ClusterName.NEW).inFlight() == 1);
            var response = cutover(Mode.DRAINING_TO_NEW);
            assertEquals(409, response.statusCode());
            assertTrue(response.body().contains("backlog"));
            assertEquals(Mode.OLD, modes.current());
        } finally {
            STUBS.get(ClusterName.NEW).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.NEW).inFlight() == 0 && store.stats(ClusterName.NEW).pending() == 0);
        assertEquals(200, cutover(Mode.DRAINING_TO_NEW).statusCode());
    }

    @Test
    void aBatchUnderSynchronousDeliveryIsNoBacklog() throws Exception {
        setMode(Mode.OLD);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.NEW).gate = gate;
        try {
            var future = ingestion.ingest(batchFrom(ClusterName.OLD));
            long seqId = future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).seqId();
            assertEquals(DeliveryOutcome.QUEUED, future.result().outcome());
            assertTrue(ingestion.synchronousSeqIds().contains(seqId));
            assertEquals(1, store.stats(ClusterName.NEW).inFlight());

            assertEquals(200, cutover(Mode.DRAINING_TO_NEW).statusCode());
            assertEquals(Mode.DRAINING_TO_NEW, modes.current());
        } finally {
            STUBS.get(ClusterName.NEW).gate = null;
            gate.complete();
        }
        await(() -> ingestion.synchronousSeqIds().isEmpty());
    }

    @Test
    void rejectsAMissingOrWrongSecret() throws Exception {
        setReady(true, true);
        setMode(Mode.OLD);
        assertEquals(401, cutover("?mode=DRAINING_TO_NEW", null).statusCode());
        assertEquals(401, cutover("?mode=DRAINING_TO_NEW", "Bearer wrong").statusCode());
        assertEquals(Mode.OLD, modes.current());
    }

    @Test
    void rejectsAMissingOrUnknownMode() throws Exception {
        assertEquals(400, cutover("", "Bearer test-secret").statusCode());
        assertEquals(400, cutover("?mode=SIDEWAYS", "Bearer test-secret").statusCode());
    }
}
