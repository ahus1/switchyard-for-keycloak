// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ObligationOutcomes;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.OutcomeCallbacks.Outcome;
import org.keycloak.switchyard.proxy.queue.OutcomeLedger.Disposition;

/** The callbacks that report settled outcomes to their source and free the slots of the window (R-DLV-28, R-DLV-31, R-DLV-32, D-376). */
class OutcomeCallbacksTest {

    private static final ClusterName GREEN = ClusterName.GREEN;
    private static final String SECRET = "s3cret-s3cret-s3cret-s3cret-s3cret";
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private record Call(String path, String authorization, ObligationOutcomes body) {
    }

    private static Vertx vertx;

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private volatile IntSupplier status = () -> 204;
    private HttpServer server;
    private OutcomeLedger ledger;
    private ReadinessMonitor readiness;
    private InMemoryEventStore store;
    private OutcomeCallbacks callbacks;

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
        server = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            try {
                calls.add(new Call(request.path(), request.getHeader("Authorization"), MAPPER.readValue(body.getBytes(), ObligationOutcomes.class)));
            } catch (Exception e) {
                calls.add(new Call(request.path(), request.getHeader("Authorization"), null));
            }
            request.response().setStatusCode(status.getAsInt()).end();
        })).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ledger = new OutcomeLedger();
        store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        readiness = new ReadinessMonitor();
        readiness.update(GREEN, true);
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.secret", SECRET);
        properties.put("switchyard.clusters.green.url", "http://localhost:" + server.actualPort() + "/");
        properties.put("switchyard.delivery.initial-backoff", "10ms");
        properties.put("switchyard.delivery.max-backoff", "20ms");
        properties.put("switchyard.delivery.poll-interval", "10ms");
        callbacks = new OutcomeCallbacks(vertx, ConfigTest.map(properties), ledger, store, readiness, MAPPER);
    }

    @AfterEach
    void tearDown() throws Exception {
        callbacks.close();
        server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void await(String what, Callable<Boolean> condition) {
        Awaitility.await(what).pollInterval(Duration.ofMillis(2)).until(condition);
    }

    /** Settles an attempt of GREEN in the realm, holding its slot as a started delivery does; failed for the reason unless it is null. */
    private SwitchyardBatch settle(String realm, String reason) {
        SwitchyardBatch b = OutcomeLedgerTest.attempt(itemBatch(GREEN, upsert("u")), UUID.randomUUID(), "o-" + UUID.randomUUID());
        SwitchyardBatch attempt = new SwitchyardBatch(b.schemaVersion(), b.batchId(), b.sourceCluster(), b.sourceVersion(), b.keyId(), realm, b.createdAt(),
                b.userIds(), b.sessionIds(), b.singleUseKeys(), b.items(), b.unguarded(), b.recordingEpoch(), b.attemptId());
        ledger.accepted(attempt);
        assertTrue(ledger.holdSlot(attempt));
        if (reason == null) {
            ledger.resolve(OutcomeLedger.refs(attempt, attempt.items()), Disposition.APPLIED);
        } else {
            ledger.fail(OutcomeLedger.refs(attempt, attempt.items()), reason);
        }
        return attempt;
    }

    @Test
    void reportsTheOutcomesOfARealmInOneCallAndFreesTheirSlotsOnceStored() {
        SwitchyardBatch applied = settle("r1", null);
        settle("r 2", null);
        SwitchyardBatch failed = settle("r1", "expired");

        callbacks.start();

        await("both realms reported", () -> calls.size() == 2 && ledger.slotsHeld(GREEN) == 0);
        Call first = calls.getFirst();
        assertEquals("/realms/r1/switchyard/outcomes", first.path());
        assertEquals("Bearer " + SECRET, first.authorization());
        assertEquals(GREEN, first.body().source());
        assertEquals("r1", first.body().realm());
        assertEquals("epoch-1", first.body().recordingEpoch());
        assertEquals(List.of(applied.attemptId(), failed.attemptId()), first.body().attempts().stream().map(ObligationOutcomes.Attempt::attemptId).toList());
        assertTrue(first.body().attempts().get(0).confirmed());
        assertEquals("expired", first.body().attempts().get(1).failures().getFirst().reason());
        assertEquals("/realms/r%202/switchyard/outcomes", calls.get(1).path());
        assertEquals(2, callbacks.calls(GREEN, Outcome.STORED));
        assertEquals(0, ledger.negativePending(GREEN));
    }

    // R-WIRE-21
    @Test
    void eachCallSaysWhetherTheQueueTowardTheSourcesPeerAcceptsBatches() {
        settle("r1", "expired");
        callbacks.start();
        await("reported", () -> calls.size() == 1);
        assertTrue(calls.getFirst().body().accepting());

        var limits = SwitchyardEventStore.Limits.inMemory(100);
        store.store(InMemoryEventStoreTest.batch(GREEN, "a"), 90, limits, false);
        store.store(InMemoryEventStoreTest.batch(GREEN, "b"), 20, limits, false);
        settle("r2", "expired");
        await("reported again", () -> calls.size() == 2);
        assertFalse(calls.get(1).body().accepting(), "BLUE's queue refuses, though every outcome of the call is negative");
    }

    @Test
    void retriesACallThatDidNotReachTheSourceWithoutDeliveringTheBatchAgain() {
        settle("r1", null);
        int[] answered = {0};
        status = () -> ++answered[0] <= 2 ? 503 : 204;

        callbacks.start();

        await("stored on the third call", () -> callbacks.calls(GREEN, Outcome.STORED) == 1);
        assertEquals(2, callbacks.calls(GREEN, Outcome.RETRIED));
        assertEquals(3, calls.size());
        assertEquals(calls.get(0).body(), calls.get(2).body(), "the same outcomes again");
        assertTrue(calls.stream().allMatch(call -> call.path().endsWith("/switchyard/outcomes")), "only callbacks, no delivery");
        assertEquals(0, ledger.slotsHeld(GREEN));
    }

    @Test
    void dropsOutcomesTheSourceRefusesForGood() {
        settle("r1", "expired");
        status = () -> 400;

        callbacks.start();

        await("dropped", () -> callbacks.calls(GREEN, Outcome.DROPPED) == 1);
        assertEquals(0, ledger.slotsHeld(GREEN));
        assertEquals(0, ledger.negativePending(GREEN));
        assertEquals(1, calls.size(), "a refusal for good is not retried");
    }

    @Test
    void waitsWhileTheSourceIsNotReady() throws Exception {
        readiness.update(GREEN, false);
        settle("r1", null);
        callbacks.start();

        Thread.sleep(100);
        assertEquals(List.of(), calls);
        assertEquals(1, ledger.slotsHeld(GREEN));

        readiness.update(GREEN, true);
        await("reported once ready", () -> ledger.slotsHeld(GREEN) == 0);
        assertEquals(1, calls.size());
    }
}
