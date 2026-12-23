// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.TestIngest;
import org.keycloak.switchyard.proxy.common.ClusterVersions;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.queue.Deliverer;
import org.keycloak.switchyard.proxy.queue.DeliveryWorker;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.ParkedKeyResync;
import org.keycloak.switchyard.proxy.queue.QueueMetrics;
import org.keycloak.switchyard.proxy.queue.QueueMetricsTest;
import org.keycloak.switchyard.proxy.queue.SpillDirectory;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.StateStore;

@QuarkusTest
@TestProfile(IngestionTest.Profile.class)
class IngestionTest {

    private static final int BLUE_PORT = 19121;
    private static final int GREEN_PORT = 19122;

    /** A controller of its own, so that it establishes the recording epoch of the stub clusters, whatever decision other tests left (R-ING-7). */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT, "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT);
        }
    }

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    @Inject
    InMemorySpanExporter spans;

    @Inject
    Vertx vertx;

    @Inject
    CutoverRun cutover;

    @Inject
    ParkedKeyResync parkedKeyResync;

    @Inject
    Tracing tracing;

    @Inject
    RoutingDecisions decisions;

    @Inject
    ReadinessMonitor readiness;

    private final HttpClient http = HttpClient.newHttpClient();

    private String epoch;

    @BeforeEach
    void epochEstablished() throws Exception {
        epoch = TestIngest.establish(decisions, readiness, BLUE_PORT, GREEN_PORT);
    }

    private HttpResponse<String> post(String authorization, String body) throws Exception {
        var source = java.util.regex.Pattern.compile("\"sourceCluster\":\"GREEN\"").matcher(body).find() ? ClusterName.GREEN : ClusterName.BLUE;
        var request = TestIngest.admitted(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/events")), store, source)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String envelope(ClusterName source) throws Exception {
        return envelope(source, null);
    }

    private String envelope(ClusterName source, Boolean resync) throws Exception {
        return mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4",
                "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY, null, null)), resync, null, epoch, null));
    }

    private long pending(ClusterName target) {
        return store.stats(target).pending();
    }

    @Test
    void acceptsBatchesFromBothClustersInEveryMode() throws Exception {
        long last = 0;
        for (Mode mode : Mode.values()) {
            for (ClusterName source : ClusterName.values()) {
                Mode before = modes.current().mode();
                assertTrue(modes.compareAndSet(before, mode, "test"));
                long pendingBefore = pending(source.peer());
                long othersBefore = pending(source);

                var response = post(SECRET, envelope(source));

                assertEquals(202, response.statusCode(), mode + " " + source);
                IngestResponse body = mapper.readValue(response.body(), IngestResponse.class);
                assertTrue(body.seqId() > last, "seqId must strictly increase");
                last = body.seqId();
                assertEquals(DeliveryOutcome.QUEUED, body.outcome());
                assertEquals(pendingBefore + 1, pending(source.peer()));
                assertEquals(othersBefore + (mode.draining() ? 1 : 0), pending(source), "the echo of the logout while draining (R-PRX-27)");
            }
        }
        modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
    }

    @Test
    void recordsNoSpanWhileTracingIsDisabled() throws Exception {
        spans.reset();
        var request = TestIngest.admitted(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/events")), store, ClusterName.BLUE)
                .header("Content-Type", "application/json")
                .header("Authorization", SECRET)
                .header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .POST(HttpRequest.BodyPublishers.ofString(envelope(ClusterName.BLUE))).build();

        assertEquals(202, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

        assertTrue(spans.getFinishedSpanItems().isEmpty());
    }

    @Test
    void refusesABatchOfAnotherEpochAWrongDeadlineOrAnotherQueueBeforeQueueingIt() throws Exception {
        long before = pending(ClusterName.GREEN);
        String queueId = store.queueId(ClusterName.GREEN);
        String url = "http://localhost:" + controllerPort + "/q/switchyard/events";
        String otherEpoch = envelope(ClusterName.BLUE).replace(epoch, "epoch-other");
        String valid = envelope(ClusterName.BLUE);
        var refusals = Map.of(
                StatusCode.EPOCH_MISMATCH, TestIngest.admitted(HttpRequest.newBuilder(URI.create(url)), store, ClusterName.BLUE)
                        .POST(HttpRequest.BodyPublishers.ofString(otherEpoch)),
                StatusCode.ACCEPT_BY_PASSED, HttpRequest.newBuilder(URI.create(url)).header(WireHeaders.ACCEPT_BY, String.valueOf(System.currentTimeMillis() - 1))
                        .header(WireHeaders.QUEUE_ID, queueId).POST(HttpRequest.BodyPublishers.ofString(valid)),
                StatusCode.QUEUE_CHANGED, HttpRequest.newBuilder(URI.create(url)).header(WireHeaders.ACCEPT_BY, String.valueOf(System.currentTimeMillis() + 60_000))
                        .header(WireHeaders.QUEUE_ID, "another-queue").POST(HttpRequest.BodyPublishers.ofString(valid)));
        for (var refusal : refusals.entrySet()) {
            var response = http.send(refusal.getValue().header("Content-Type", "application/json").header("Authorization", SECRET).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(409, response.statusCode(), refusal.getKey() + " " + response.body());
            var body = mapper.readTree(response.body());
            assertEquals(refusal.getKey().name(), body.path("code").asText());
            assertEquals(queueId, body.path("queueId").asText(), "the extension refreshes its expected queue from the answer (R-ING-10)");
        }
        assertEquals(before, pending(ClusterName.GREEN), "a refused batch is not queued");
    }

    @Test
    void rejectsMissingOrWrongSecretAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        for (String authorization : new String[] {null, "", "Bearer wrong", "test-secret-at-least-32-bytes-long", "Basic dGVzdC1zZWNyZXQtYXQtbGVhc3QtMzItYnl0ZXMtbG9uZw=="}) {
            assertEquals(401, post(authorization, envelope(ClusterName.BLUE)).statusCode(), String.valueOf(authorization));
        }
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void rejectsMalformedEnvelopesAndUnknownClustersAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        String valid = envelope(ClusterName.BLUE);
        String[] bodies = {
                "",
                "not json",
                "[]",
                "{}",
                valid.replace("\"BLUE\"", "\"OTHER\""),
                valid.replace("\"BLUE\"", "null"),
                valid.replace("\"schemaVersion\":4", "\"schemaVersion\":1"),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\",", ""),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\"", "\"sourceVersion\":\"\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\"", "\"batchId\":\"nope\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\",", ""),
                valid.replace("\"realm\":\"master\"", "\"realm\":\"\""),
                valid.replace("\"userIds\":[\"u1\"]", "\"userIds\":[\"u1\",null]"),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[\"s1\",null]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":null"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[{\"nonce\":\"n\",\"body\":\"b\"}]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[null]"),
                valid.replaceAll("\"body\":\"[^\"]*\"", "\"body\":\"not base64!\""),
        };
        for (String body : bodies) {
            assertEquals(400, post(SECRET, body).statusCode(), body);
        }
        String withKeys = mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(),
                ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), List.of("h1"),
                List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY, null, null)), null, null, null, null));
        assertEquals(400, post(SECRET, withKeys.replace("[\"h1\"]", "[\"h1\",null]")).statusCode());
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void acceptsAbsentOrEmptyUserIds() throws Exception {
        String valid = envelope(ClusterName.BLUE);
        for (String body : new String[] {
                valid.replace("\"userIds\":[\"u1\"],", ""),
                valid.replace("\"userIds\":[\"u1\"]", "\"userIds\":[]")}) {
            long before = pending(ClusterName.GREEN);
            assertEquals(202, post(SECRET, body).statusCode(), body);
            assertEquals(before + 1, pending(ClusterName.GREEN));
        }
    }

    @Test
    void acceptsAbsentOrEmptySessionIds() throws Exception {
        String valid = envelope(ClusterName.BLUE);
        for (String body : new String[] {
                valid.replace("\"sessionIds\":[\"s1\"],", ""),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[]")}) {
            long before = pending(ClusterName.GREEN);
            assertEquals(202, post(SECRET, body).statusCode(), body);
            assertEquals(before + 1, pending(ClusterName.GREEN));
        }
    }

    @Test
    void acceptsAResyncBatchOnlyInTheModeOfItsSource() throws Exception {
        try {
            for (Mode mode : Mode.values()) {
                for (ClusterName source : ClusterName.values()) {
                    assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
                    long before = pending(source.peer());
                    boolean allowed = mode.name().equals(source.name());

                    var response = post(SECRET, envelope(source, true));

                    assertEquals(allowed ? 202 : 409, response.statusCode(), mode + " " + source);
                    if (!allowed) {
                        Refusals.assertRefusal(response, 409, StatusCode.RESYNC_WRONG_MODE, "is accepted only in mode " + source, "resync again once the mode is " + source);
                    }
                    assertEquals(allowed ? before + 1 : before, pending(source.peer()), mode + " " + source);
                }
            }
        } finally {
            modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
        }
    }

    @Test
    void acceptsAResyncBatchOfTheClusterWhileItsParkedKeysResync() throws Exception {
        assertTrue(modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test"));
        long before = pending(ClusterName.BLUE);
        assertEquals(409, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode());

        parkedKeyResync.setRunning(ClusterName.GREEN, true);
        try {
            assertEquals(202, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode(), "while the run lasts");
        } finally {
            parkedKeyResync.setRunning(ClusterName.GREEN, false);
        }

        assertEquals(409, post(SECRET, envelope(ClusterName.GREEN, true)).statusCode(), "not after it");
        assertEquals(before + 1, pending(ClusterName.BLUE));
    }

    /** An ingestion of its own over one stub that serves the apply endpoint of both clusters, so that the answer per mode and step is observable (R-DLV-8). */
    private final class Harness implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger arrivals = new AtomicInteger();
        volatile Promise<Void> gate;
        final ReadinessMonitor readiness = new ReadinessMonitor();
        final InMemoryEventStore own;
        final InMemoryStateStore states;
        final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        final Deliverer deliverer;
        final DeliveryWorker worker;
        final Ingestion ingestion;

        Harness(Mode mode, String forwardTimeout) throws Exception {
            this(mode, forwardTimeout, null);
        }

        Harness(Mode mode, String forwardTimeout, java.nio.file.Path spillDirectory) throws Exception {
            this(mode, forwardTimeout, spillDirectory, null);
        }

        /** @param deliverable the delivery gate of the worker and the ingestion, or null for readiness alone */
        Harness(Mode mode, String forwardTimeout, java.nio.file.Path spillDirectory, Predicate<ClusterName> deliverable) throws Exception {
            own = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC(), spillDirectory, mapper);
            server = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
                arrivals.incrementAndGet();
                Promise<Void> held = gate;
                if (held == null) {
                    request.response().setStatusCode(204).end();
                } else {
                    held.future().onSuccess(v -> request.response().setStatusCode(204).end());
                }
            })).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
            properties.put("switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret");
            properties.put("switchyard.clusters.blue.url", "http://localhost:" + server.actualPort());
            properties.put("switchyard.clusters.green.url", "http://localhost:" + server.actualPort());
            properties.put("switchyard.forward-timeout", forwardTimeout);
            properties.put("switchyard.delivery.poll-interval", "1h");
            properties.put("switchyard.queue.memory-size", "150");
            SwitchyardConfig config = ConfigTest.map(properties);
            readiness.update(ClusterName.BLUE, true);
            readiness.update(ClusterName.GREEN, true);
            QueueMetrics metrics = QueueMetricsTest.create(registry, config, own);
            deliverer = new Deliverer(vertx, config, own, mapper, new ClusterVersions(), tracing, metrics);
            Predicate<ClusterName> gate = deliverable == null ? readiness::isReady : deliverable;
            worker = new DeliveryWorker(vertx, config, own, readiness, deliverer, gate);
            worker.start();
            states = new InMemoryStateStore(mode, Clock.systemUTC());
            ingestion = new Ingestion(own, readiness, deliverer, worker, cutover, vertx, config, states, tracing, metrics,
                    spillDirectory == null ? new SpillDirectory("", 0, 1024) : new SpillDirectory(spillDirectory.toString(), 1L << 30, 1024), gate);
        }

        IngestResponse ingest(ClusterName source) throws Exception {
            return ingestion.ingest(mapper.readValue(envelope(source), SwitchyardBatch.class), 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        IngestResponse ingest(SwitchyardBatch batch) throws Exception {
            return ingestion.ingest(batch, 100).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        long delivered(ClusterName target) {
            return own.stats(target).delivered();
        }

        @Override
        public void close() throws Exception {
            own.close();
            worker.close();
            deliverer.close();
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(2)).until(condition);
    }

    @Test
    void answersOnceQueuedInTheModesBlueAndGreenAndDeliversInTheBackground() throws Exception {
        for (Mode mode : List.of(Mode.BLUE, Mode.GREEN)) {
            try (Harness harness = new Harness(mode, "10s")) {
                harness.gate = Promise.promise();
                long start = System.nanoTime();

                IngestResponse response = harness.ingest(mode == Mode.BLUE ? ClusterName.BLUE : ClusterName.GREEN);

                assertEquals(DeliveryOutcome.QUEUED, response.outcome(), mode.name());
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "the answer must not wait for the target");
                assertEquals(1, harness.ingestion.backlog(mode == Mode.BLUE ? ClusterName.GREEN : ClusterName.BLUE), "a batch answered before its delivery is backlog");
                await(() -> harness.arrivals.get() == 1);
                harness.gate.complete();
                ClusterName target = mode == Mode.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
                await(() -> harness.delivered(target) == 1);
            }
        }
    }

    @Test
    void theBacklogCountsPendingInFlightAndSpilledBatchesButNotThoseUnderSynchronousDelivery(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            harness.gate = Promise.promise();
            for (int i = 0; i < 4; i++) {
                harness.ingest(ClusterName.BLUE);
            }
            await(() -> harness.arrivals.get() >= 1);
            assertEquals(4, harness.ingestion.backlog(ClusterName.GREEN));
            assertEquals(4, harness.own.stats(ClusterName.GREEN).pending() + harness.own.stats(ClusterName.GREEN).inFlight());
            assertEquals(0, harness.ingestion.backlog(ClusterName.BLUE));
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 4);
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN));
        }
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "100ms")) {
            harness.gate = Promise.promise();
            harness.ingest(ClusterName.BLUE);
            assertEquals(1, harness.own.stats(ClusterName.GREEN).inFlight());
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN), "a batch under synchronous delivery is no backlog");
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 1);
        }
    }

    @Test
    void deliversBeforeItAnswersWhileDraining() throws Exception {
        for (Mode mode : List.of(Mode.DRAINING_TO_GREEN, Mode.DRAINING_TO_BLUE)) {
            try (Harness harness = new Harness(mode, "10s")) {
                ClusterName target = mode == Mode.DRAINING_TO_GREEN ? ClusterName.GREEN : ClusterName.BLUE;

                IngestResponse response = harness.ingest(target.peer());

                assertEquals(DeliveryOutcome.APPLIED, response.outcome(), mode.name());
                assertEquals(1, harness.delivered(target));
            }
        }
    }

    @Test
    void answersQueuedOnceTheForwardTimeoutExpiresWhileDraining() throws Exception {
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "100ms")) {
            harness.gate = Promise.promise();

            IngestResponse response = harness.ingest(ClusterName.BLUE);

            assertEquals(DeliveryOutcome.QUEUED, response.outcome());
            assertEquals(1, harness.arrivals.get());
            assertEquals(0, harness.ingestion.backlog(ClusterName.GREEN), "the attempt that outlived the forward timeout is still under synchronous delivery");
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 1);
        }
    }

    @Test
    void deliversBeforeItAnswersInTheEntryStepOnlyTowardItsTarget() throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s")) {
            assertTrue(cutover.beginEntry(ClusterName.GREEN));
            try {
                assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.BLUE).outcome());

                harness.gate = Promise.promise();
                IngestResponse other = harness.ingest(ClusterName.GREEN);
                assertEquals(DeliveryOutcome.QUEUED, other.outcome());
                assertEquals(1, harness.ingestion.backlog(ClusterName.BLUE), "a batch queued behind the step is no synchronous delivery");
                harness.gate.complete();
                await(() -> harness.delivered(ClusterName.BLUE) == 1);
            } finally {
                cutover.endEntry();
            }
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "back to answering after queueing once the entry step ends");
        }
    }

    @Test
    void deliversBeforeItAnswersFromTheClosingStepIntoTheDirectRouteWithoutAGapAndKeepsTheForwardTimeout() throws Exception {
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "150ms")) {
            harness.states.setRoute(org.keycloak.switchyard.common.CaptureRoute.DIRECT);
            assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.BLUE).outcome(), "while draining");

            assertTrue(harness.states.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover"));
            assertEquals(org.keycloak.switchyard.proxy.routing.CutoverRun.RouteSwitch.OFF, cutover.routeSwitch(), "the ticker has not begun the switch yet");
            assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.BLUE).outcome(), "right after the mode changed, before the switch of routes begins");

            harness.gate = Promise.promise();
            long start = System.nanoTime();
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "the forward timeout still ends the wait");
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 3);

            harness.states.setRoute(org.keycloak.switchyard.common.CaptureRoute.PROXY);
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "a stable mode on the proxy route answers once queued");
        }
    }

    @Test
    void anEntryStepStartingRightAfterADirectHandoverStillDeliversBeforeItAnswersTowardTheOtherCluster() throws Exception {
        try (Harness harness = new Harness(Mode.GREEN, "150ms")) {
            harness.states.setRoute(org.keycloak.switchyard.common.CaptureRoute.DIRECT);
            assertTrue(cutover.beginEntry(ClusterName.BLUE));
            try {
                assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.BLUE).outcome(), "toward GREEN, which the entry step does not name");
                assertEquals(DeliveryOutcome.APPLIED, harness.ingest(ClusterName.GREEN).outcome(), "toward the entry's target");
            } finally {
                cutover.endEntry();
            }
        }
    }

    @Test
    void aBatchInFlightAtTheTransitionAndOneAcceptedRightAfterItAreBothDeliveredBeforeTheyAreAnswered() throws Exception {
        try (Harness harness = new Harness(Mode.DRAINING_TO_GREEN, "10s")) {
            harness.states.setRoute(org.keycloak.switchyard.common.CaptureRoute.DIRECT);
            harness.gate = Promise.promise();
            var before = harness.ingestion.ingest(mapper.readValue(envelope(ClusterName.BLUE), SwitchyardBatch.class), 40);
            await(() -> harness.own.stats(ClusterName.GREEN).inFlight() == 1);

            assertTrue(harness.states.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover"));
            // another realm and user, as a batch behind one of its own user's in flight is queued
            var after = harness.ingestion.ingest(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
                    "0123456789abcdef", "other", 1L, List.of("u2"), List.of("s2"), null, List.of(SwitchyardItem.of(new SessionLogout("s2", "u2"), NONCE, BODY, null, null)), null, null, null, null), 40);
            assertEquals(2, harness.own.stats(ClusterName.GREEN).inFlight(), "the batch after the transition is under delivery too");

            assertTrue(!before.isComplete() && !after.isComplete(), "neither is answered before its delivery ends");
            harness.gate.complete();
            assertEquals(DeliveryOutcome.APPLIED, before.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
            assertEquals(DeliveryOutcome.APPLIED, after.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).outcome());
        }
    }

    @Test
    void answersAtTheHandOffNotAfterTheWriteAndRejectsWhenTheWriterIsBehind(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            var release = new java.util.concurrent.CountDownLatch(1);
            harness.own.channelWrite = (channel, buffer, position) -> {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return channel.write(buffer, position);
            };
            harness.own.maxHandoffs = 1;
            harness.gate = Promise.promise();

            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome());
            assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome(), "answered while the write is blocked");
            var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class, () -> harness.ingest(ClusterName.BLUE));
            assertTrue(e.getCause() instanceof Ingestion.QueueFullException);
            assertTrue(e.getCause().getMessage().contains("spill's disk"), e.getCause().getMessage());
            assertEquals(1, harness.own.stats(ClusterName.GREEN).rejected());

            release.countDown();
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 2);
        }
    }

    @Test
    void answersWithoutASeqIdAndCountsParkedForABatchWhoseItemsAreAllParkedOrDropped(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            harness.gate = Promise.promise();
            for (int i = 0; i < 3; i++) {
                assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome());
            }
            assertTrue(harness.own.behindSpill(ClusterName.GREEN));
            SwitchyardBatch snapshots = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef",
                    "master", 1L, List.of("u1"), List.of(), null, InMemoryEventStoreTest.items(InMemoryEventStoreTest.upsert("u1")), null, null, null, null);

            assertEquals(null, harness.ingest(snapshots), "the answer without a seqId, which the route sends as 204");

            assertEquals(1, harness.registry.get("switchyard.queue.received").tags("target", "BLUE", "outcome", "parked").counter().count());
            assertEquals(0, harness.registry.get("switchyard.queue.received").tags("target", "BLUE", "outcome", "accepted").counter().count());
            assertEquals(0, harness.own.stats(ClusterName.BLUE).pending());
            assertEquals(1, harness.own.stats(ClusterName.GREEN).parkedKeys());
            harness.gate.complete();
        }
    }

    /** A batch of GREEN as one protected attempt: each item carries an obligation of one group. */
    private static SwitchyardBatch protectedBatch(org.keycloak.switchyard.common.SwitchyardPayload... payloads) {
        UUID group = UUID.randomUUID();
        List<SwitchyardItem> items = java.util.Arrays.stream(payloads).map(p -> SwitchyardItem.of(p, NONCE, BODY, UUID.randomUUID().toString(), group)).toList();
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.GREEN, "26.6.4", "0123456789abcdef", "master", 1L,
                List.of("u1"), List.of(), null, items, null, null, "epoch-1", UUID.randomUUID());
    }

    /** R-DLV-30: a protected batch whose items are all parked learns that their outcome comes by the callback, which the answer without a body cannot say. */
    @Test
    void answersQueuedForAProtectedBatchWhoseItemsAreAllParked(@org.junit.jupiter.api.io.TempDir java.nio.file.Path spillDir) throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s", spillDir)) {
            harness.gate = Promise.promise();
            for (int i = 0; i < 3; i++) {
                assertEquals(DeliveryOutcome.QUEUED, harness.ingest(ClusterName.BLUE).outcome());
            }
            assertTrue(harness.own.behindSpill(ClusterName.GREEN));

            IngestResponse answer = harness.ingest(protectedBatch(InMemoryEventStoreTest.upsert("u1")));

            assertEquals(DeliveryOutcome.QUEUED, answer.outcome());
            assertEquals(1, harness.own.stats(ClusterName.GREEN).parkedKeys());
            harness.gate.complete();
        }
    }

    /** R-PRX-25, R-DLV-30: a protected batch that a queued deletion superseded as a whole is done, and the answer says so. */
    @Test
    void answersAppliedForAProtectedBatchThatAQueuedDeletionSuperseded() throws Exception {
        try (Harness harness = new Harness(Mode.BLUE, "10s")) {
            harness.gate = Promise.promise();
            harness.ingest(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L,
                    List.of("u1"), List.of(), null, InMemoryEventStoreTest.items(new org.keycloak.switchyard.common.UserDelete("u1")), null, null, null, null));

            IngestResponse answer = harness.ingest(protectedBatch(InMemoryEventStoreTest.upsert("u1")));

            assertEquals(DeliveryOutcome.APPLIED, answer.outcome());
            assertEquals(0, harness.own.stats(ClusterName.BLUE).pending());
            harness.gate.complete();
        }
    }

    private SwitchyardBatch epochBatch(String epoch) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L,
                List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY, null, null)), null, null, epoch, null);
    }

    private static IngestResponse admit(Harness harness, SwitchyardBatch batch, SwitchyardEventStore.Admission admission) throws Exception {
        return harness.ingestion.admit(batch, 10, Context.root(), admission).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Ingestion.AdmissionRefusedException refused(Harness harness, SwitchyardBatch batch, SwitchyardEventStore.Admission admission) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> admit(harness, batch, admission));
        return assertInstanceOf(Ingestion.AdmissionRefusedException.class, failure.getCause());
    }

    private record AdmissionCase(String established, String epoch, String acceptBy, String expected, SwitchyardEventStore.Rejection reason) {
    }

    @Test
    void refusesAtAdmissionWithoutTheEstablishedEpochATimelyDeadlineOrTheCurrentQueueIdAndReturnsTheCurrentId() throws Exception {
        AtomicReference<String> established = new AtomicReference<>();
        InMemoryEventStoreTest.TestClock clock = new InMemoryEventStoreTest.TestClock();
        AdmissionFence fence = new AdmissionFence(established::get, clock);
        try (Harness harness = new Harness(Mode.BLUE, "10s")) {
            harness.gate = Promise.promise();
            long first = harness.ingest(ClusterName.BLUE).seqId();
            String queueId = harness.own.queueId(ClusterName.GREEN);
            String inTime = Long.toString(clock.millis() + 100);
            String past = Long.toString(clock.millis() - 1);
            List<AdmissionCase> cases = List.of(
                    new AdmissionCase(null, "e1", inTime, queueId, SwitchyardEventStore.Rejection.EPOCH),
                    new AdmissionCase("e1", null, inTime, queueId, SwitchyardEventStore.Rejection.EPOCH),
                    new AdmissionCase("e1", "e0", inTime, queueId, SwitchyardEventStore.Rejection.EPOCH),
                    new AdmissionCase("e1", "e1", null, queueId, SwitchyardEventStore.Rejection.DEADLINE),
                    new AdmissionCase("e1", "e1", "soon", queueId, SwitchyardEventStore.Rejection.DEADLINE),
                    new AdmissionCase("e1", "e1", past, queueId, SwitchyardEventStore.Rejection.DEADLINE),
                    new AdmissionCase("e1", "e1", inTime, null, SwitchyardEventStore.Rejection.QUEUE_ID),
                    new AdmissionCase("e1", "e1", inTime, UUID.randomUUID().toString(), SwitchyardEventStore.Rejection.QUEUE_ID));
            for (AdmissionCase c : cases) {
                established.set(c.established());
                SwitchyardBatch batch = epochBatch(c.epoch());

                Ingestion.AdmissionRefusedException refusal = refused(harness, batch, fence.admission(batch, c.acceptBy(), c.expected()));

                assertEquals(c.reason(), refusal.reason(), c.toString());
                assertEquals(queueId, refusal.queueId(), c.toString());
                assertEquals(1, harness.own.stats(ClusterName.GREEN).pending() + harness.own.stats(ClusterName.GREEN).inFlight(), c.toString());
                assertEquals(0, harness.own.stats(ClusterName.GREEN).rejected(), c.toString());
            }
            established.set("e1");
            SwitchyardBatch batch = epochBatch("e1");
            String atTheDeadline = Long.toString(clock.millis());

            IngestResponse accepted = admit(harness, batch, fence.admission(batch, atTheDeadline, queueId));

            assertEquals(first + 1, accepted.seqId(), "the refused batches took no seqId");
            assertEquals(DeliveryOutcome.QUEUED, accepted.outcome());
            assertEquals(queueId, accepted.queueId(), "the answer carries the ID that accepted the batch (R-ING-8)");
            harness.gate.complete();
            await(() -> harness.delivered(ClusterName.GREEN) == 2);
            harness.own.purge(ClusterName.GREEN);
            Ingestion.AdmissionRefusedException stale = refused(harness, batch, fence.admission(batch, atTheDeadline, queueId));
            assertEquals(SwitchyardEventStore.Rejection.QUEUE_ID, stale.reason(), "a purge replaced the ID the source expects");
            assertEquals(harness.own.queueId(ClusterName.GREEN), stale.queueId());
        }
    }

    @Test
    void checksTheDeadlineAtAdmissionAndDeliversAnAdmittedBatchOnlyOnceItsTargetJoinedTheEpochWhateverTheDeadline() throws Exception {
        for (Mode mode : List.of(Mode.BLUE, Mode.DRAINING_TO_GREEN)) {
            InMemoryEventStoreTest.TestClock clock = new InMemoryEventStoreTest.TestClock();
            AdmissionFence fence = new AdmissionFence(() -> "e1", clock);
            ReadinessMonitor ready = new ReadinessMonitor();
            EpochGate epochs = new EpochGate(ready, () -> "e1");
            try (Harness harness = new Harness(mode, "10s", null, epochs)) {
                ready.update(ClusterName.GREEN, true);
                String queueId = harness.own.queueId(ClusterName.GREEN);
                SwitchyardBatch late = epochBatch("e1");
                SwitchyardEventStore.Admission arrivedInTime = fence.admission(late, Long.toString(clock.millis() + 100), queueId);
                clock.advance(Duration.ofMillis(101));
                assertEquals(SwitchyardEventStore.Rejection.DEADLINE, refused(harness, late, arrivedInTime).reason(),
                        mode + ": a request that arrived in time but reached admission after its deadline is refused (R-ING-9)");
                SwitchyardBatch batch = epochBatch("e1");

                IngestResponse accepted = admit(harness, batch, fence.admission(batch, Long.toString(clock.millis() + 100), queueId));

                assertEquals(DeliveryOutcome.QUEUED, accepted.outcome(), mode + ": a target outside the epoch is not delivered to before the answer either");
                clock.advance(Duration.ofSeconds(1));
                harness.worker.wake(ClusterName.GREEN);
                Awaitility.await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2)).until(() -> harness.arrivals.get() == 0);
                assertEquals(1, harness.own.stats(ClusterName.GREEN).pending(), mode + ": the work waits in the queue (R-ING-6)");
                epochs.joined(ClusterName.GREEN, "e0");
                harness.worker.wake(ClusterName.GREEN);
                Awaitility.await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2)).until(() -> harness.arrivals.get() == 0);
                epochs.joined(ClusterName.GREEN, "e1");
                harness.worker.wake(ClusterName.GREEN);
                await(() -> harness.delivered(ClusterName.GREEN) == 1);
            }
        }
    }
}
