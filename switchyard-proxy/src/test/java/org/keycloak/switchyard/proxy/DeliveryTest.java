// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;

/** Delivery against in-process Vert.x stubs of each cluster's apply endpoint and {@code /health/ready} (R-DLV-1 … R-DLV-8). */
class DeliveryTest {

    private static final long BACKOFF_MS = 30;
    private static final long MAX_BACKOFF_MS = 60;

    private static Vertx vertx;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A stub cluster; {@code label} of a request is the session ID of its first item. */
    private static final class Stub {
        final HttpServer server;
        volatile boolean ready;
        final AtomicInteger probes = new AtomicInteger();
        final List<String> arrivals = new CopyOnWriteArrayList<>();
        final Map<String, List<Long>> arrivalTimes = new ConcurrentHashMap<>();
        final List<String> requestLines = new CopyOnWriteArrayList<>();
        final List<String> authorizations = new CopyOnWriteArrayList<>();
        final Map<String, Promise<Integer>> gates = new ConcurrentHashMap<>();
        volatile Function<String, Integer> auto = label -> 204;
        volatile String body422 = "{\"error\":\"not_applicable\",\"item\":1,\"reason\":\"nope\"}";

        Stub() throws Exception {
            server = vertx.createHttpServer().requestHandler(request -> {
                if (request.path().equals("/health/ready")) {
                    probes.incrementAndGet();
                    request.response().setStatusCode(ready ? 200 : 503).end();
                    return;
                }
                request.body().onSuccess(body -> {
                    String label;
                    try {
                        label = MAPPER.readValue(body.getBytes(), SwitchyardBatch.class).items().stream()
                                .map(item -> ((SessionLogout) item).sessionId()).findFirst().orElseThrow();
                    } catch (Exception e) {
                        request.response().setStatusCode(400).end();
                        return;
                    }
                    requestLines.add(request.method() + " " + request.path());
                    authorizations.add(request.getHeader("Authorization"));
                    arrivalTimes.computeIfAbsent(label, k -> new CopyOnWriteArrayList<>()).add(System.nanoTime());
                    arrivals.add(label);
                    Integer status = auto == null ? null : auto.apply(label);
                    Future<Integer> answer = status != null ? Future.succeededFuture(status) : gate(label).future();
                    answer.onSuccess(code -> request.response().setStatusCode(code).end(code == 422 ? body422 : ""));
                });
            }).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        int port() {
            return server.actualPort();
        }

        Promise<Integer> gate(String label) {
            return gates.computeIfAbsent(label, k -> Promise.promise());
        }

        int arrivalsOf(String label) {
            return (int) arrivals.stream().filter(label::equals).count();
        }
    }

    private Stub oldStub;
    private Stub newStub;
    private SwitchyardEventStore store;
    private ReadinessMonitor readiness;
    private Deliverer deliverer;
    private DeliveryWorker worker;
    private Ingestion ingestion;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void setUp() throws Exception {
        oldStub = new Stub();
        newStub = new Stub();
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.secret", "s3cret");
        properties.put("switchyard.clusters.old.url", "http://localhost:" + oldStub.port());
        properties.put("switchyard.clusters.old.management-url", "http://localhost:" + oldStub.port());
        properties.put("switchyard.clusters.new.url", "http://localhost:" + newStub.port());
        properties.put("switchyard.clusters.new.management-url", "http://localhost:" + newStub.port());
        properties.put("switchyard.forward-timeout", "150ms");
        properties.put("switchyard.delivery.concurrency", "3");
        properties.put("switchyard.delivery.initial-backoff", BACKOFF_MS + "ms");
        properties.put("switchyard.delivery.max-backoff", MAX_BACKOFF_MS + "ms");
        properties.put("switchyard.delivery.poll-interval", "20ms");
        properties.put("switchyard.readiness.interval", "10ms");
        SwitchyardConfig config = ConfigTest.map(properties);

        store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        readiness = new ReadinessMonitor(vertx, config);
        deliverer = new Deliverer(vertx, config, store, MAPPER);
        worker = new DeliveryWorker(vertx, config, store, readiness, deliverer);
        ingestion = new Ingestion(store, readiness, deliverer, vertx, config);
        readiness.start();
        worker.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        worker.close();
        readiness.close();
        deliverer.close();
        oldStub.server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        newStub.server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static SwitchyardBatch batch(ClusterName source, String user, String label) {
        return new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "my realm", 1L, List.of(user),
                List.of(new SessionLogout(label, user)));
    }

    private Future<IngestResponse> toNew(String user, String label) {
        return ingestion.ingest(batch(ClusterName.OLD, user, label));
    }

    private Future<IngestResponse> toOld(String user, String label) {
        return ingestion.ingest(batch(ClusterName.NEW, user, label));
    }

    private static void await(String what, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + what);
            }
            Thread.sleep(2);
        }
    }

    private static IngestResponse get(Future<IngestResponse> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void holdsBatchesWhileNotReadyAndDeliversThemInOrderOnceReady() throws Exception {
        int probes = newStub.probes.get();
        List<Long> seqIds = new ArrayList<>();
        for (String label : List.of("a1", "a2", "b1")) {
            IngestResponse response = get(toNew(label.substring(0, 1), label));
            assertEquals(DeliveryOutcome.QUEUED, response.outcome());
            seqIds.add(response.seqId());
        }
        await("further readiness probes", () -> newStub.probes.get() >= probes + 3);
        assertTrue(newStub.arrivals.isEmpty(), "nothing may be sent to a cluster that is not ready");
        assertEquals(3, store.stats(ClusterName.NEW).pending());

        newStub.ready = true;
        await("catch-up", () -> store.stats(ClusterName.NEW).delivered() == 3);

        assertEquals(3, newStub.arrivals.size());
        assertTrue(newStub.arrivals.indexOf("a1") < newStub.arrivals.indexOf("a2"));
        assertEquals(0, store.stats(ClusterName.NEW).pending());
        assertEquals(List.of("POST /realms/my%20realm/switchyard/apply"), newStub.requestLines.stream().distinct().toList());
        assertEquals(List.of("Bearer s3cret"), newStub.authorizations.stream().distinct().toList());
    }

    @Test
    void deliversSynchronouslyWhenTheTargetIsReady() throws Exception {
        newStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        IngestResponse response = get(toNew("u", "x"));

        assertEquals(DeliveryOutcome.APPLIED, response.outcome());
        assertEquals(1, store.stats(ClusterName.NEW).delivered());
        assertTrue(ingestion.synchronousSeqIds().isEmpty());
    }

    @Test
    void deliversOneUsersBatchesInOrderAndOtherUsersConcurrently() throws Exception {
        newStub.ready = true;
        newStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        toNew("a", "a1");
        toNew("a", "a2");
        toNew("a", "a3");
        toNew("b", "b1");
        toNew("c", "c1");
        toNew("d", "d1");

        await("three users in flight", () -> newStub.arrivals.containsAll(List.of("a1", "b1", "c1")));
        assertFalse(newStub.arrivals.contains("a2"), "a user's next batch waits for the previous one");
        assertFalse(newStub.arrivals.contains("d1"), "the concurrency limit is 3");

        newStub.gate("b1").complete(204);
        await("d1 takes the free slot", () -> newStub.arrivals.contains("d1"));
        assertFalse(newStub.arrivals.contains("a2"));

        newStub.gate("a1").complete(204);
        await("a2", () -> newStub.arrivals.contains("a2"));
        assertFalse(newStub.arrivals.contains("a3"));
        newStub.gate("a2").complete(204);
        await("a3", () -> newStub.arrivals.contains("a3"));
        newStub.gate("a3").complete(204);
        newStub.gate("c1").complete(204);
        newStub.gate("d1").complete(204);
        await("all delivered", () -> store.stats(ClusterName.NEW).delivered() == 6);
    }

    @Test
    void marksRejectedBatchesFailedAndContinues() throws Exception {
        newStub.ready = true;
        newStub.auto = label -> label.equals("r1") ? 422 : 204;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        assertEquals(DeliveryOutcome.FAILED, get(toNew("u", "r1")).outcome());
        assertEquals(DeliveryOutcome.APPLIED, get(toNew("u", "r2")).outcome());

        assertEquals(1, newStub.arrivalsOf("r1"), "a rejection is final");
        List<FailedBatch> failed = store.failed(ClusterName.NEW);
        assertEquals(1, failed.size());
        assertEquals("item 1: nope", failed.get(0).reason());
        assertEquals(1, store.stats(ClusterName.NEW).delivered());
    }

    @Test
    void retriesWithBackoffAndBlocksOnlyTheAffectedUser() throws Exception {
        newStub.ready = true;
        AtomicInteger attempts = new AtomicInteger();
        newStub.auto = label -> label.equals("a1") && attempts.incrementAndGet() <= 3 ? 500 : 204;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        assertEquals(DeliveryOutcome.QUEUED, get(toNew("a", "a1")).outcome());
        toNew("a", "a2");
        toNew("b", "b1");

        await("everything delivered", () -> store.stats(ClusterName.NEW).delivered() == 3);

        assertEquals(4, newStub.arrivalsOf("a1"));
        assertTrue(newStub.arrivals.indexOf("b1") < newStub.arrivals.lastIndexOf("a1"), "b1 is not held back by a1's retries");
        assertTrue(newStub.arrivals.lastIndexOf("a1") < newStub.arrivals.indexOf("a2"), "a2 waits until a1 is applied");
        List<Long> times = newStub.arrivalTimes.get("a1");
        long[] minimumGapMs = {BACKOFF_MS, 2 * BACKOFF_MS, MAX_BACKOFF_MS};
        for (int i = 1; i < times.size(); i++) {
            long gapMs = TimeUnit.NANOSECONDS.toMillis(times.get(i) - times.get(i - 1));
            assertTrue(gapMs >= minimumGapMs[i - 1], "gap " + i + " was " + gapMs + " ms");
        }
    }

    @Test
    void aBlockedTargetDoesNotBlockTheOther() throws Exception {
        newStub.ready = true;
        newStub.auto = label -> 500;
        oldStub.ready = true;
        await("readiness", () -> readiness.isReady(ClusterName.NEW) && readiness.isReady(ClusterName.OLD));

        assertEquals(DeliveryOutcome.QUEUED, get(toNew("u", "n1")).outcome());
        await("a retry", () -> newStub.arrivalsOf("n1") >= 2);

        assertEquals(DeliveryOutcome.APPLIED, get(toOld("u", "o1")).outcome());
        assertEquals(DeliveryOutcome.APPLIED, get(toOld("u", "o2")).outcome());
        assertEquals(2, store.stats(ClusterName.OLD).delivered());
        assertEquals(1, store.stats(ClusterName.NEW).pending() + store.stats(ClusterName.NEW).inFlight());
        assertEquals(0, store.stats(ClusterName.NEW).delivered());
    }

    @Test
    void answersQueuedAfterTheForwardTimeoutAndTracksTheSynchronousDelivery() throws Exception {
        newStub.ready = true;
        newStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        IngestResponse response = get(toNew("u", "slow"));

        assertEquals(DeliveryOutcome.QUEUED, response.outcome());
        assertEquals(1, newStub.arrivalsOf("slow"));
        assertEquals(java.util.Set.of(response.seqId()), ingestion.synchronousSeqIds());
        assertEquals(1, store.stats(ClusterName.NEW).inFlight());

        newStub.gate("slow").complete(204);
        await("the delivery to finish on its own", () -> store.stats(ClusterName.NEW).delivered() == 1);
        await("tracking to end", () -> ingestion.synchronousSeqIds().isEmpty());
        assertEquals(1, newStub.arrivalsOf("slow"));
    }

    @Test
    void aBatchBehindAnInFlightOneOfTheSameUserStaysQueuedAndIsNotTracked() throws Exception {
        newStub.ready = true;
        newStub.auto = null;
        await("readiness", () -> readiness.isReady(ClusterName.NEW));

        toNew("u", "first");
        IngestResponse second = get(toNew("u", "second"));

        assertEquals(DeliveryOutcome.QUEUED, second.outcome());
        assertFalse(ingestion.synchronousSeqIds().contains(second.seqId()));
        newStub.gate("first").complete(204);
        await("second to follow", () -> newStub.arrivals.contains("second"));
        newStub.gate("second").complete(204);
        await("both delivered", () -> store.stats(ClusterName.NEW).delivered() == 2);
    }
}
