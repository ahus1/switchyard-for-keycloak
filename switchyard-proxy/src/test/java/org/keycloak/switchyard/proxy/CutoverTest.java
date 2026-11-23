// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;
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
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;

/** Cutover requests against stub clusters whose readiness the test controls (R-PRX-10 … R-PRX-13, R-PRX-15). */
@QuarkusTest
@TestProfile(CutoverTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CutoverTest {

    private static final int BLUE_PORT = 19091;
    private static final int GREEN_PORT = 19092;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.initial-mode", "GREEN",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static final class Stub {
        final HttpServer server;
        final ClusterName name;
        volatile boolean ready;
        volatile Promise<Void> gate;
        volatile CaptureState capture = CaptureState.RECORDING;
        volatile boolean acceptsCapture = true;

        Stub(Vertx vertx, ClusterName name, int port) throws Exception {
            this.name = name;
            server = vertx.createHttpServer().requestHandler(request -> {
                if (!ready && request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(503).end();
                    return;
                }
                request.body().onSuccess(body -> {
                    if (request.path().equals("/realms/master/switchyard/capture")) {
                        if (request.method().name().equals("POST") && acceptsCapture) {
                            capture = CaptureState.valueOf(body.toJsonObject().getString("state"));
                        }
                        request.response().putHeader("Content-Type", "application/json").end(
                                "{\"cluster\":\"" + this.name + "\",\"record\":{\"state\":\"" + capture + "\",\"storedAt\":1},"
                                        + "\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}");
                        return;
                    }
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

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    Ingestion ingestion;

    @Inject
    CaptureMonitor captures;

    @Inject
    NodeReports nodeReports;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        STUBS.put(ClusterName.BLUE, new Stub(vertx, ClusterName.BLUE, BLUE_PORT));
        STUBS.put(ClusterName.GREEN, new Stub(vertx, ClusterName.GREEN, GREEN_PORT));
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
        return cutover("?mode=" + mode, "Bearer test-secret-at-least-32-bytes-long");
    }

    private void setReady(boolean blueReady, boolean greenReady) throws Exception {
        STUBS.get(ClusterName.BLUE).ready = blueReady;
        STUBS.get(ClusterName.GREEN).ready = greenReady;
        await(() -> readiness.isReady(ClusterName.BLUE) == blueReady && readiness.isReady(ClusterName.GREEN) == greenReady
                && (!blueReady || captures.observed(ClusterName.BLUE).recording())
                && (!greenReady || captures.observed(ClusterName.GREEN).recording()));
    }

    private void setCaptureReports(CaptureState blue, CaptureState green) throws Exception {
        STUBS.get(ClusterName.BLUE).capture = blue;
        STUBS.get(ClusterName.GREEN).capture = green;
        await(() -> reported(ClusterName.BLUE) == blue && reported(ClusterName.GREEN) == green);
    }

    private CaptureState reported(ClusterName cluster) {
        var observed = captures.observed(cluster);
        return observed.report() == null ? null : observed.report().record().state();
    }

    private HttpResponse<String> capture(CaptureState state) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/capture"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}"));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void setMode(Mode mode) {
        assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition not met in time");
            Thread.sleep(5);
        }
    }

    private static SwitchyardBatch batchFrom(ClusterName source) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4", "0123456789abcdef", "cutover-realm", 1L,
                List.of("cutover-user"), List.of("cutover-session"), null, List.of(SwitchyardItem.of(new SessionLogout("cutover-session", "cutover-user"), NONCE, BODY)), null, null);
    }

    @Test
    @Order(1)
    void startsInTheConfiguredInitialMode() {
        assertEquals(Mode.GREEN, modes.current().mode());
    }

    @Test
    void performsEveryAllowedTransition() throws Exception {
        setReady(true, true);
        record Step(Mode from, Mode to) {
        }
        for (Step step : List.of(
                new Step(Mode.BLUE, Mode.DRAINING_TO_GREEN),
                new Step(Mode.DRAINING_TO_GREEN, Mode.GREEN),
                new Step(Mode.DRAINING_TO_GREEN, Mode.BLUE),
                new Step(Mode.GREEN, Mode.DRAINING_TO_BLUE),
                new Step(Mode.DRAINING_TO_BLUE, Mode.BLUE),
                new Step(Mode.DRAINING_TO_BLUE, Mode.GREEN))) {
            setMode(step.from());
            var response = cutover(step.to());
            assertEquals(200, response.statusCode(), step.toString());
            assertEquals("{\"mode\":\"" + step.to() + "\"}", response.body());
            assertEquals(step.to(), modes.current().mode());
        }
    }

    @Test
    void rejectsDisallowedTransitionsAndKeepsTheMode() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        for (Mode target : List.of(Mode.GREEN, Mode.DRAINING_TO_BLUE, Mode.BLUE)) {
            Refusals.assertRefusal(cutover(target), 409, StatusCode.TRANSITION_NOT_ALLOWED, "not allowed", "request one of the allowed modes");
            assertEquals(Mode.BLUE, modes.current().mode());
        }
    }

    @Test
    void rejectsATargetThatIsNotReady() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, false);
        Refusals.assertRefusal(cutover(Mode.DRAINING_TO_GREEN), 409, StatusCode.CLUSTER_NOT_READY, "GREEN is not ready", "start cluster GREEN");
        assertEquals(Mode.BLUE, modes.current().mode());

        setMode(Mode.DRAINING_TO_GREEN);
        var notReady = cutover(Mode.GREEN);
        Refusals.assertRefusal(notReady, 409, StatusCode.CLUSTER_NOT_READY, "GREEN is not ready: its capture endpoint http://localhost:", "start cluster GREEN and wait until it is ready");
        setReady(false, true);
        Refusals.assertRefusal(cutover(Mode.BLUE), 409, StatusCode.CLUSTER_NOT_READY, "BLUE is not ready", "start cluster BLUE");
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        assertEquals(200, cutover(Mode.GREEN).statusCode());
    }

    @Test
    void rejectsATargetWithABacklog() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            store.store(batchFrom(ClusterName.BLUE));
            await(() -> store.stats(ClusterName.GREEN).inFlight() == 1);
            Refusals.assertRefusal(cutover(Mode.DRAINING_TO_GREEN), 409, StatusCode.BACKLOG, "backlog", "wait until the queue of GREEN is empty");
            assertEquals(Mode.BLUE, modes.current().mode());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> store.stats(ClusterName.GREEN).inFlight() == 0 && store.stats(ClusterName.GREEN).pending() == 0);
        assertEquals(200, cutover(Mode.DRAINING_TO_GREEN).statusCode());
    }

    @Test
    void aBatchUnderSynchronousDeliveryIsNoBacklog() throws Exception {
        setMode(Mode.BLUE);
        setReady(true, true);
        Promise<Void> gate = Promise.promise();
        STUBS.get(ClusterName.GREEN).gate = gate;
        try {
            var future = ingestion.ingest(batchFrom(ClusterName.BLUE), 100);
            long seqId = future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).seqId();
            assertEquals(DeliveryOutcome.QUEUED, future.result().outcome());
            assertTrue(ingestion.synchronousSeqIds().contains(seqId));
            assertEquals(1, store.stats(ClusterName.GREEN).inFlight());

            assertEquals(200, cutover(Mode.DRAINING_TO_GREEN).statusCode());
            assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        } finally {
            STUBS.get(ClusterName.GREEN).gate = null;
            gate.complete();
        }
        await(() -> ingestion.synchronousSeqIds().isEmpty());
    }

    @Test
    void rejectsADrainingModeWhileAClusterDoesNotRecord() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        STUBS.values().forEach(stub -> stub.acceptsCapture = false);
        try {
            setCaptureReports(CaptureState.RECORDING, CaptureState.SLEEPING);
            Refusals.assertRefusal(cutover(Mode.DRAINING_TO_GREEN), 409, StatusCode.CLUSTER_NOT_RECORDING, "GREEN reports the capture state SLEEPING, not RECORDING", "wake Switchyard on cluster GREEN");
            assertEquals(Mode.BLUE, modes.current().mode());

            setMode(Mode.GREEN);
            setCaptureReports(CaptureState.SLEEPING, CaptureState.RECORDING);
            Refusals.assertRefusal(cutover(Mode.DRAINING_TO_BLUE), 409, StatusCode.CLUSTER_NOT_RECORDING, "BLUE reports the capture state SLEEPING", "wake Switchyard on cluster BLUE");
            assertEquals(Mode.GREEN, modes.current().mode());
        } finally {
            STUBS.values().forEach(stub -> stub.acceptsCapture = true);
            setCaptureReports(CaptureState.RECORDING, CaptureState.RECORDING);
        }
        assertEquals(200, cutover(Mode.DRAINING_TO_BLUE).statusCode());
    }

    private void report(String node, long sentAt) {
        nodeReports.put(new NodeReport(ClusterName.GREEN, node, CaptureState.RECORDING, 3_600_000L, "cutover-kc", new NodeReport.View("v1", List.of("cutover-a", "cutover-b")),
                List.of(), new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of()), sentAt));
    }

    @Test
    void rejectsADrainingModeWhileAMemberOfAReportedViewDoesNotReport() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        report("cutover-a", 1);
        Refusals.assertRefusal(cutover(Mode.DRAINING_TO_GREEN), 409, StatusCode.NODE_NOT_RECORDING, "cluster GREEN has nodes that do not record or do not report: cutover-b",
                "start or fix those nodes");
        assertEquals(Mode.BLUE, modes.current().mode());

        report("cutover-b", 1);
        assertEquals(200, cutover(Mode.DRAINING_TO_GREEN).statusCode());
    }

    @Test
    void rejectsACaptureChangeWhileDrainingAndAcceptsItOtherwise() throws Exception {
        setReady(true, true);
        setMode(Mode.DRAINING_TO_GREEN);
        Refusals.assertRefusal(capture(CaptureState.SLEEPING), 409, StatusCode.CAPTURE_CHANGE_WHILE_DRAINING, "DRAINING_TO_GREEN", "wait until draining ends");
        assertEquals(CaptureState.RECORDING, STUBS.get(ClusterName.BLUE).capture);

        setMode(Mode.GREEN);
        try {
            var response = capture(CaptureState.SLEEPING);
            assertEquals(200, response.statusCode());
            assertEquals(CaptureState.SLEEPING, modes.current().capture());
            assertEquals(CaptureState.SLEEPING, STUBS.get(ClusterName.BLUE).capture);
            assertEquals(CaptureState.SLEEPING, STUBS.get(ClusterName.GREEN).capture);
            Refusals.assertRefusal(cutover(Mode.DRAINING_TO_BLUE), 409, StatusCode.CLUSTER_NOT_RECORDING, "BLUE reports the capture state SLEEPING", "wake Switchyard");
        } finally {
            assertEquals(200, capture(CaptureState.RECORDING).statusCode());
            setCaptureReports(CaptureState.RECORDING, CaptureState.RECORDING);
        }
        assertEquals(200, cutover(Mode.DRAINING_TO_BLUE).statusCode());
    }

    @Test
    void rejectsAMissingOrWrongSecret() throws Exception {
        setReady(true, true);
        setMode(Mode.BLUE);
        assertEquals(401, cutover("?mode=DRAINING_TO_GREEN", null).statusCode());
        assertEquals(401, cutover("?mode=DRAINING_TO_GREEN", "Bearer wrong").statusCode());
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void rejectsAMissingOrUnknownMode() throws Exception {
        assertEquals(400, cutover("", "Bearer test-secret-at-least-32-bytes-long").statusCode());
        assertEquals(400, cutover("?mode=SIDEWAYS", "Bearer test-secret-at-least-32-bytes-long").statusCode());
    }
}
