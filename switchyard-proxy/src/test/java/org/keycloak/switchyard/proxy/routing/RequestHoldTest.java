// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SingleUseKeys;
import org.keycloak.switchyard.proxy.common.BearerCaller;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.common.Tracing;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;

class RequestHoldTest {

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final Tracing tracing = new Tracing(OpenTelemetrySdk.builder().setTracerProvider(
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build()).build(), false);

    private RequestHold hold(String maxRequests) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", "150ms");
        properties.put("switchyard.hold.max-requests", maxRequests);
        SwitchyardConfig config = ConfigTest.map(properties);
        RequestHold hold = new RequestHold();
        hold.vertx = vertx;
        hold.config = config;
        hold.controller = ControllerHoldTest.controllerHold(vertx, config, store);
        hold.metrics = new RoutingMetrics(registry);
        hold.tracing = tracing;
        return hold;
    }

    private double held(String target, String outcome) {
        return registry.get("switchyard.hold.requests").tags("target", target, "outcome", outcome).counter().count();
    }

    private static void wait(Future<Void> future) throws Exception {
        future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void countsAHeldRequestReleasedWhenItsBatchIsApplied() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        vertx.setTimer(40, id -> store.complete(seqId, DeliveryOutcome.APPLIED, null));

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(1, held("GREEN", "released"));
        assertEquals(0, held("GREEN", "timeout"));
        assertEquals(0, held("BLUE", "released"));
    }

    @Test
    void countsAHeldRequestThatTimedOut() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(1, held("GREEN", "timeout"));
        assertEquals(0, held("GREEN", "released"));
    }

    @Test
    void doesNotCountARequestThatOverflowsTheLimitOrNeedsNoHold() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        RequestHold hold = hold("1");

        Future<Void> first = hold.await(ClusterName.GREEN, Set.of("u:a"));
        wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
        wait(hold.await(ClusterName.GREEN, Set.of("u:other")));
        assertEquals(0, held("GREEN", "timeout") + held("GREEN", "released"), "neither the overflow nor the free request counts");
        wait(first);

        assertEquals(1, held("GREEN", "timeout") + held("GREEN", "released"));
        assertTrue(hold.overflows(ClusterName.GREEN) == 1);
    }

    @Test
    void aHeldRequestWhoseConnectionClosesFreesItsSlotAtOnce() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        RequestHold hold = hold("1");
        io.vertx.core.Promise<Void> gone = io.vertx.core.Promise.promise();

        Future<Void> held = hold.await(ClusterName.GREEN, Set.of("u:a"), gone.future());
        assertEquals(1, hold.current(ClusterName.GREEN));
        gone.complete();
        wait(held);

        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(0, held("GREEN", "timeout"));
        wait(hold.await(ClusterName.GREEN, Set.of("u:a"), io.vertx.core.Promise.<Void>promise().future()));
        assertEquals(0, hold.overflows(ClusterName.GREEN));
    }

    @Test
    void aHeldRequestAsksAgainAtEachEndUntilNoBatchIsLeft() throws Exception {
        long first = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        long second = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "b"));
        store.claimNext(ClusterName.GREEN, 2);
        Future<Void> held = hold("10").await(ClusterName.GREEN, Set.of("u:a", "u:b"));

        vertx.setTimer(20, id -> store.complete(second, DeliveryOutcome.APPLIED, null));
        vertx.setTimer(60, id -> store.complete(first, DeliveryOutcome.APPLIED, null));
        wait(held);

        assertEquals(1, held("GREEN", "released"));
        assertEquals(0, held("GREEN", "timeout"));
    }

    @Test
    void aHeldRequestThatTimedOutDoesNotCountAgainWhenItsBatchEndsLater() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        RequestHold hold = hold("10");
        AtomicInteger scheduled = new AtomicInteger();
        hold.vertx = recordingVertx(scheduled);

        wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        Thread.sleep(50);

        assertEquals(1, held("GREEN", "timeout"));
        assertEquals(0, held("GREEN", "released"));
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(0, scheduled.get(), "the timed-out waiter's action must not run when its batch ends");
    }

    /** A Vert.x whose contexts count the tasks handed to them, which only a waiter's action does here. */
    private static Vertx recordingVertx(AtomicInteger scheduled) {
        return (Vertx) Proxy.newProxyInstance(Vertx.class.getClassLoader(), new Class<?>[] {Vertx.class}, (proxy, method, args) -> {
            Object result = invoke(method, vertx, args);
            if (method.getName().equals("getOrCreateContext")) {
                Context real = (Context) result;
                return Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class}, (p, m, a) -> {
                    if (m.getName().equals("runOnContext")) {
                        scheduled.incrementAndGet();
                    }
                    return invoke(m, real, a);
                });
            }
            return result;
        });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    void theHoldSpanLinksTheIngestSpansOfTheBatchesItWaitsForAndFailsOnATimeout() throws Exception {
        io.opentelemetry.context.Context queued = tracing.startIngest(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"), io.opentelemetry.context.Context.root());
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"), 100, new SwitchyardEventStore.Limits(1 << 20, 1 << 20, false), false, queued);

        wait(hold("10").await(ClusterName.GREEN, Set.of("u:a")));

        var span = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard hold")).findFirst().orElseThrow();
        assertEquals("timeout", span.getAttributes().get(Tracing.OUTCOME));
        assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, span.getStatus().getStatusCode());
        assertEquals(1, span.getLinks().size());
        assertEquals(Span.fromContext(queued).getSpanContext().getSpanId(), span.getLinks().getFirst().getSpanContext().getSpanId());
    }

    private RequestHold hold(String maxRequests, String timeout) {
        RequestHold hold = hold(maxRequests);
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", timeout);
        properties.put("switchyard.hold.max-requests", maxRequests);
        SwitchyardConfig config = ConfigTest.map(properties);
        hold.config = config;
        hold.controller = ControllerHoldTest.controllerHold(vertx, config, store);
        return hold;
    }

    private RequestHold remoteHold(String maxRequests, ControllerHoldTest.Wire wire, org.keycloak.switchyard.proxy.state.ControllerClient client) {
        return remoteHold(hold(maxRequests), wire, client);
    }

    private RequestHold remoteHold(RequestHold hold, ControllerHoldTest.Wire wire, org.keycloak.switchyard.proxy.state.ControllerClient client) {
        hold.remote = new ControllerHoldCaller(wire, client, java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(3));
        return hold;
    }

    @Test
    void aProxyHoldsThroughTheControllerAndCountsOnlyTheRequestsItHeld() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        wire.controller = hold.controller;

        wait(hold.await(ClusterName.GREEN, Set.of("u:other")));
        assertEquals(0, held("GREEN", "released"), "a request the controller does not hold is no held request");
        var unheld = spans.getFinishedSpanItems().getFirst();
        assertEquals(null, unheld.getAttributes().get(Tracing.OUTCOME), "its span ends without an outcome that says it was held");
        assertEquals(io.opentelemetry.api.trace.StatusCode.UNSET, unheld.getStatus().getStatusCode());

        Future<Void> held = hold.await(ClusterName.GREEN, Set.of("u:a"));
        assertEquals(1, hold.current(ClusterName.GREEN));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        wait(held);

        assertEquals(1, held("GREEN", "released"));
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(2, wire.calls.size());
        var span = spans.getFinishedSpanItems().getLast();
        assertEquals("released", span.getAttributes().get(Tracing.OUTCOME));
        assertEquals(2, spans.getFinishedSpanItems().size(), "one span for each request that asked");
    }

    @Test
    void theHoldCallCarriesTheRequestsTraceContextAndTheHoldSpanBeginsWithTheHold() throws Exception {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        wire.controller = hold.controller;
        Span server = tracing.startHold(ClusterName.GREEN, 0, java.util.List.of());
        long before = System.nanoTime();

        try (var scope = io.opentelemetry.context.Context.current().with(server).makeCurrent()) {
            wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
        }
        server.end();

        String traceparent = wire.calls.getFirst().headers.get("traceparent");
        assertTrue(traceparent.contains(server.getSpanContext().getTraceId()), traceparent);
        var span = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard hold") && s.getParentSpanId().equals(server.getSpanContext().getSpanId()))
                .findFirst().orElseThrow();
        assertEquals("timeout", span.getAttributes().get(Tracing.OUTCOME));
        assertTrue(traceparent.contains(span.getSpanId()), "the call carries the hold span, so that the controller's work is its child: " + traceparent);
        assertTrue(span.getEndEpochNanos() - span.getStartEpochNanos() >= 100_000_000L, "the span covers the wait");
        assertTrue(System.nanoTime() > before);
    }

    @Test
    void aProxyThatAskedInVainForTheControllerTimesOutWithoutAnOutage() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        var client = ControllerHoldTest.client(wire);
        RequestHold hold = remoteHold("10", wire, client);

        wait(hold.await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(1, held("GREEN", "timeout"));
        assertTrue(wire.calls.getFirst().cancelled, "the call is reset so that the controller frees its waiter");
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertTrue(!client.holdBypassed());
    }

    @Test
    void aProxyAtItsLimitForwardsAndCountsTheOverflowAtOnceWithoutACall() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold(hold("1", "30s"), wire, ControllerHoldTest.client(wire));
        io.vertx.core.Promise<Void> gone = io.vertx.core.Promise.promise();
        Future<Void> first = hold.await(ClusterName.GREEN, Set.of("u:a"), gone.future());

        Future<Void> second = hold.await(ClusterName.GREEN, Set.of("u:free"));

        assertTrue(second.isComplete(), "forwarded at once, whatever the controller does");
        assertFalse(first.isComplete());
        assertEquals(1, wire.calls.size(), "no probe");
        assertEquals(1, hold.overflows(ClusterName.GREEN));
        assertEquals(1, hold.current(ClusterName.GREEN));
        assertEquals(0, held("GREEN", "timeout") + held("GREEN", "released"));
        var overflow = spans.getFinishedSpanItems().getFirst();
        assertEquals("overflow", overflow.getAttributes().get(Tracing.OUTCOME));
        assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, overflow.getStatus().getStatusCode());
        gone.complete();
        wait(first);

        assertEquals(0, hold.current(ClusterName.GREEN));
        assertTrue(wire.calls.getFirst().cancelled);
        assertEquals(0, held("GREEN", "timeout") + held("GREEN", "released"), "a cancelled hold counts as neither");
    }

    @Test
    void anOverflowIsCountedAlsoWhileTheControllerIsUnreachableAndSetsNoBypass() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        var client = ControllerHoldTest.client(wire);
        RequestHold hold = remoteHold(hold("1", "30s"), wire, client);
        hold.await(ClusterName.GREEN, Set.of("u:a"));

        for (int i = 0; i < 3; i++) {
            assertTrue(hold.await(ClusterName.GREEN, Set.of("u:b")).isComplete());
        }

        assertEquals(3, hold.overflows(ClusterName.GREEN));
        assertFalse(client.holdBypassed());
    }

    @Test
    void oneProxysLimitDoesNotUseUpAnotherProxysHolds() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        ControllerHoldTest.Wire wireA = new ControllerHoldTest.Wire();
        ControllerHoldTest.Wire wireB = new ControllerHoldTest.Wire();
        RequestHold a = remoteHold(hold("1", "5s"), wireA, ControllerHoldTest.client(wireA));
        RequestHold b = remoteHold(hold("1", "5s"), wireB, ControllerHoldTest.client(wireB));
        wireA.controller = a.controller;
        wireB.controller = a.controller;

        Future<Void> heldA = a.await(ClusterName.GREEN, Set.of("u:a"));
        Future<Void> heldB = b.await(ClusterName.GREEN, Set.of("u:a"));
        wait(a.await(ClusterName.GREEN, Set.of("u:a")));

        assertEquals(2, a.controller.current(ClusterName.GREEN), "each proxy holds its own request");
        assertEquals(1, a.overflows(ClusterName.GREEN));
        assertEquals(0, b.overflows(ClusterName.GREEN));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        wait(heldA);
        wait(heldB);
        assertEquals(2, held("GREEN", "released"));
        assertEquals(0, a.controller.current(ClusterName.GREEN));
    }

    @Test
    void manyConcurrentRequestsFillOnlyTheProxysSlotsAndAllEndWhenTheBatchApplies() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        RequestHold hold = remoteHold(hold("5", "10s"), wire, ControllerHoldTest.client(wire));
        wire.controller = hold.controller;
        java.util.List<Future<Void>> all = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            java.util.List<java.util.concurrent.Future<?>> submitted = new java.util.ArrayList<>();
            for (int i = 0; i < 20; i++) {
                submitted.add(pool.submit(() -> all.add(hold.await(ClusterName.GREEN, Set.of("u:a")))));
            }
            for (var f : submitted) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
        }

        org.awaitility.Awaitility.await("fifteen overflowed and five are held").until(() -> hold.overflows(ClusterName.GREEN) == 15);
        assertEquals(5, hold.current(ClusterName.GREEN));
        assertEquals(5, hold.controller.current(ClusterName.GREEN));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        for (Future<Void> f : all) {
            wait(f);
        }

        assertEquals(5, held("GREEN", "released"));
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(0, hold.controller.current(ClusterName.GREEN));
    }

    @Test
    void aFailedCallForwardsTheRequestAndLaterRequestsAreNotHeldUntilThePollRecovers() throws Exception {
        for (Throwable failure : new Throwable[] {new java.io.IOException("connection refused"), new java.util.concurrent.TimeoutException("no reply")}) {
            ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
            wire.failure = failure;
            var client = ControllerHoldTest.client(wire);
            RequestHold hold = remoteHold("10", wire, client);

            wait(hold.await(ClusterName.GREEN, Set.of("u:a")));
            assertTrue(client.holdBypassed(), failure.toString());
            wait(hold.await(ClusterName.GREEN, Set.of("u:a")));

            assertEquals(1, wire.calls.size(), "no call is made during the bypass");
            assertEquals(0, hold.current(ClusterName.GREEN));
            assertEquals(0, held("GREEN", "timeout") + held("GREEN", "released"));
        }
    }

    @Test
    void aRefusedCallForwardsTheRequestWithoutBypassOrCountAndLogsNoKey() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.status = 413;
        var client = ControllerHoldTest.client(wire);
        RequestHold hold = remoteHold("10", wire, client);

        wait(hold.await(ClusterName.GREEN, Set.of("u:secret-user-key")));
        wait(hold.await(ClusterName.GREEN, Set.of("u:secret-user-key")));

        assertTrue(!client.holdBypassed());
        assertEquals(2, wire.calls.size(), "a refusal does not stop later holds");
        assertEquals(0, hold.overflows(ClusterName.GREEN) + held("GREEN", "timeout") + held("GREEN", "released"));
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertTrue(spans.getFinishedSpanItems().stream().allMatch(span -> span.getStatus().getStatusCode() == io.opentelemetry.api.trace.StatusCode.ERROR
                && span.getAttributes().get(Tracing.OUTCOME) == null), "a refused call ends its span as an error without an outcome");
    }

    @Test
    void everyHoldSpanEndsOnEveryOutcomeWithItsOwnContextOnTheCall() throws Exception {
        ControllerHoldTest.Wire failing = new ControllerHoldTest.Wire();
        failing.unreachable = true;
        wait(remoteHold("10", failing, ControllerHoldTest.client(failing)).await(ClusterName.GREEN, Set.of("u:a")));
        assertEquals(1, spans.getFinishedSpanItems().size());
        assertEquals(io.opentelemetry.api.trace.StatusCode.ERROR, spans.getFinishedSpanItems().getFirst().getStatus().getStatusCode());
        assertEquals(null, spans.getFinishedSpanItems().getFirst().getAttributes().get(Tracing.OUTCOME));

        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        RequestHold hold = remoteHold(hold("10", "30s"), wire, ControllerHoldTest.client(wire));
        wire.controller = hold.controller;
        io.vertx.core.Promise<Void> gone = io.vertx.core.Promise.promise();
        Future<Void> cancelled = hold.await(ClusterName.GREEN, Set.of("u:a"), gone.future());
        assertEquals(1, spans.getFinishedSpanItems().size(), "a span that is still held is not finished");
        gone.complete();
        wait(cancelled);

        assertEquals(2, spans.getFinishedSpanItems().size());
        var span = spans.getFinishedSpanItems().getLast();
        assertEquals("cancelled", span.getAttributes().get(Tracing.OUTCOME));
        assertTrue(wire.calls.getFirst().headers.get("traceparent").contains(span.getSpanId()));
    }

    private static String text(java.util.logging.LogRecord record) {
        try {
            if (record.getParameters() != null && record.getParameters().length > 0) {
                return String.format(record.getMessage(), record.getParameters());
            }
        } catch (RuntimeException e) {
            // an already formatted message
        }
        return record.getMessage();
    }

    private static java.util.List<String> logged(Runnable action) {
        java.util.List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                lines.add(text(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        root.addHandler(handler);
        try {
            action.run();
        } finally {
            root.removeHandler(handler);
        }
        return lines;
    }

    private static Map<String, String> keysOf(String source, String... keys) {
        Map<String, String> map = new java.util.LinkedHashMap<>();
        for (String key : keys) {
            map.put(key, source);
        }
        return map;
    }

    private static String bytes(int size, String prefix) {
        return prefix + "u".repeat(size - prefix.length());
    }

    @Test
    void aKeyOfExactly4096BytesIsSentAndOneByteMoreIsOmittedWithAWarningWhileTheOthersAreHeld() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        String atLimit = bytes(4096, "u:");
        String over = bytes(4097, "u:");

        java.util.List<String> lines = logged(() -> {
            hold.await(ClusterName.GREEN, keysOf("cookie", atLimit, over, "u:small"), Promise.<Void>promise().future(), HoldContext.UNKNOWN);
        });

        assertEquals(1, wire.calls.size());
        assertTrue(wire.calls.getFirst().body.contains(atLimit) && wire.calls.getFirst().body.contains("u:small") && !wire.calls.getFirst().body.contains(over));
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("4097 bytes, limit 4096"), lines.getFirst());
        assertEquals(1, hold.current(ClusterName.GREEN));
    }

    @Test
    void theLimitCountsUtf8BytesNotCharactersAndAKeyLeftWithoutKeysIsForwardedWithoutACall() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        String fits = "u:" + "\u00e9".repeat(2047);
        String tooBig = "u:" + "\u00e9".repeat(2048);
        assertTrue(fits.length() < 4096 && tooBig.length() < 4096 && fits.getBytes(StandardCharsets.UTF_8).length == 4096);

        java.util.List<String> lines = logged(() -> {
            assertTrue(hold.await(ClusterName.GREEN, keysOf("bearer token", tooBig), Promise.<Void>promise().future(), HoldContext.UNKNOWN).isComplete());
        });
        assertEquals(0, wire.calls.size(), "no key is left, so there is no call and no hold");
        assertEquals(0, hold.current(ClusterName.GREEN));
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("4098 bytes, limit 4096") && lines.getFirst().contains("source bearer token"), lines.getFirst());

        hold.await(ClusterName.GREEN, keysOf("cookie", fits), Promise.<Void>promise().future(), HoldContext.UNKNOWN);
        assertEquals(1, wire.calls.size());
        assertTrue(wire.calls.getFirst().body.contains("\u00e9"), "the call is UTF-8 JSON, not escaped");
    }

    /** Keys of 4096 bytes and one more whose length makes the serialized call exactly {@code size} bytes. */
    private static java.util.Set<String> keysForCallOf(int size) {
        java.util.Set<String> keys = new java.util.TreeSet<>();
        for (int i = 0; i < 255; i++) {
            keys.add(bytes(4096, String.format("u:%04d", i)));
        }
        keys.add("u:z");
        int base = ControllerHoldCaller.serialize(ClusterName.GREEN, keys).getBytes(StandardCharsets.UTF_8).length;
        keys.remove("u:z");
        keys.add(bytes(3 + size - base, "u:z"));
        return keys;
    }

    @Test
    void aCallOfExactlyOneMebibyteIsSentAndOneByteMoreIsForwardedWithoutAHold() throws Exception {
        java.util.Set<String> exact = keysForCallOf(ControllerHoldCaller.MAX_CALL_BYTES);
        java.util.Set<String> over = keysForCallOf(ControllerHoldCaller.MAX_CALL_BYTES + 1);
        assertEquals(ControllerHoldCaller.MAX_CALL_BYTES, ControllerHoldCaller.serialize(ClusterName.GREEN, exact).getBytes(StandardCharsets.UTF_8).length);
        assertEquals(ControllerHoldCaller.MAX_CALL_BYTES + 1, ControllerHoldCaller.serialize(ClusterName.GREEN, over).getBytes(StandardCharsets.UTF_8).length);
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));

        hold.await(ClusterName.GREEN, keysOf("token parameter", exact.toArray(String[]::new)), Promise.<Void>promise().future(), HoldContext.UNKNOWN);
        assertEquals(1, wire.calls.size());
        assertEquals(1, hold.current(ClusterName.GREEN));

        java.util.List<String> lines = logged(() -> {
            assertTrue(hold.await(ClusterName.GREEN, keysOf("token parameter", over.toArray(String[]::new)), Promise.<Void>promise().future(), HoldContext.UNKNOWN)
                    .isComplete());
        });
        assertEquals(1, wire.calls.size(), "no call for the oversized one");
        assertEquals(1, hold.current(ClusterName.GREEN), "and no slot");
        assertEquals(0, hold.overflows(ClusterName.GREEN));
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().contains("1048577 bytes, limit 1048576"), lines.getFirst());
    }

    @Test
    void aWarningNamesTheScenarioAndRequestWithoutAnyKeyTokenSegmentQueryOrInjectedLine() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        Span server = tracing.startHold(ClusterName.GREEN, 0, java.util.List.of());
        String secretKey = bytes(5000, "u:secret-user-key-");
        HoldContext request = HoldContext.of("POST", "/realms/secret-realm/protocol/openid-connect/token?refresh_token=SECRETTOKEN&x=1#frag");

        java.util.List<String> lines = logged(() -> {
            try (var scope = io.opentelemetry.context.Context.current().with(server).makeCurrent()) {
                hold.await(ClusterName.GREEN, keysOf("token parameter", secretKey), Promise.<Void>promise().future(), request);
            }
        });

        String line = lines.getFirst();
        assertTrue(line.contains("Target GREEN, POST request, endpoint token, path /realms/{realm}/protocol/openid-connect/token, source token parameter, trace "
                + server.getSpanContext().getTraceId()), line);
        assertTrue(line.contains("omitted") && line.contains("5000 bytes"), line);
        assertTrue(!line.contains("secret") && !line.contains("SECRETTOKEN") && !line.contains("frag") && !line.contains("uuuu"), line);
        assertTrue(line.indexOf('\n') < 0);
    }

    @Test
    void thePathTemplateReplacesEverySegmentTheRequestSuppliesAndUnknownPathsAndMethodsAreOmitted() {
        assertEquals("/realms/{realm}/protocol/openid-connect/token/introspect",
                HoldContext.of("POST", "/realms/a%0ab/protocol/openid-connect/token/introspect?x=y").template());
        assertEquals("/admin/realms/{realm}/users/{id}", HoldContext.of("DELETE", "/admin/realms/r/users/some-id").template());
        assertEquals("/admin/realms/{realm}/sessions/{id}", HoldContext.of("DELETE", "/admin/realms/r/sessions/s1").template());
        assertEquals("/realms/{realm}/scim/v2/Users/{id}", HoldContext.of("PATCH", "/realms/r/scim/v2/Users/u1").template());
        assertEquals("/realms/{realm}/protocol/saml", HoldContext.of("POST", "/realms/r/protocol/saml").template());
        HoldContext unknown = HoldContext.of("GET\nFAKE LOG LINE", "/some/other/secret-path/../x");
        assertEquals("OTHER", unknown.method());
        assertEquals("other", unknown.category());
        assertEquals(null, unknown.template());
        assertEquals(null, HoldContext.of("GET", "/realms/r/protocol/openid-connect/token/../../admin").template());
        assertEquals(null, HoldContext.of("GET", "/realms/r/protocol/openid-connect/tokenx").template());
    }

    @Test
    void everyOversizedKeyAndCallWarnsWithItsOwnContextEvenForTheSameSourceAndCategory() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        HoldContext token = HoldContext.of("POST", "/realms/r/protocol/openid-connect/token");

        java.util.List<String> lines = logged(() -> {
            hold.await(ClusterName.GREEN, keysOf("cookie", bytes(4097, "u:")), Promise.<Void>promise().future(), token);
            hold.await(ClusterName.BLUE, keysOf("cookie", bytes(4100, "u:")), Promise.<Void>promise().future(), token);
            hold.await(ClusterName.GREEN, keysOf("cookie", bytes(4097, "u:"), bytes(4200, "s:")), Promise.<Void>promise().future(), token);
        });

        assertEquals(4, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("4097 bytes") && lines.get(0).contains("Target GREEN"));
        assertTrue(lines.get(1).contains("4100 bytes") && lines.get(1).contains("Target BLUE"));
        assertTrue(lines.get(2).contains("4097 bytes") && lines.get(3).contains("4200 bytes"));
    }

    @Test
    void anOversizedRealmKeyOfACibaGrantIsReportedWithTheSourcePathAndOtherFormKeysWithTheFormAsSource() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));
        String realm = "r".repeat(4100);
        Map<String, String> keys = new java.util.LinkedHashMap<>();
        RequestHold.addFormKeys(keys, "grant_type=urn:openid:params:grant-type:ciba&auth_req_id=x", realm);
        assertEquals("path", keys.get("r:" + realm));

        java.util.List<String> lines = logged(() -> hold.await(ClusterName.GREEN, keys, Promise.<Void>promise().future(), HoldContext.UNKNOWN));

        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.getFirst().contains("4102 bytes") && lines.getFirst().contains("source path") && !lines.getFirst().contains("rrrr"), lines.getFirst());

        Map<String, String> others = new java.util.LinkedHashMap<>();
        RequestHold.addFormKeys(others, "device_code=abc", "realm");
        assertEquals(java.util.Set.of("token parameter"), new java.util.HashSet<>(others.values()));
    }

    @Test
    void aWarningWithoutATraceOmitsIt() throws Exception {
        ControllerHoldTest.Wire wire = new ControllerHoldTest.Wire();
        wire.silent = true;
        RequestHold hold = remoteHold("10", wire, ControllerHoldTest.client(wire));

        java.util.List<String> lines = logged(() -> hold.await(ClusterName.GREEN, keysOf("cookie", bytes(4097, "u:")), Promise.<Void>promise().future(), HoldContext.UNKNOWN));

        assertTrue(!lines.getFirst().contains("trace"), lines.getFirst());
        assertTrue(lines.getFirst().contains("cookie"), lines.getFirst());
    }

    private static String jwt(String payload) {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void adminPathsNameTheUserBelowUsers() {
        for (String path : new String[] {
                "/admin/realms/r/users/U1",
                "/admin/realms/r/users/U1/credentials/c",
                "/admin/realms/r/ui-ext/effective-roles/users/U1",
                "/admin/realms/r/ui-ext/available-roles/users/U1",
                "/admin/realms/r/ui-ext/role-mapping-delete/users/U1",
                "/admin/realms/r/attack-detection/brute-force/users/U1",
                "/admin/realms/r/ext/users/U1/",
                "//admin/./realms/r/x/../users/U1;m=1",
                "/admin/realms/r/users/%55%31",
                "/admin/realms/r%2Fusers%2FU1"}) {
            assertEquals(Set.of("u:U1"), RequestHold.adminKeys(path), path);
        }
    }

    @Test
    void adminApiV2PathsNameTheirUserAndSession() {
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys("/admin/api/r/users/U1"));
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys("/admin/api/r/sessions/S1"));
        assertEquals(Set.of(), RequestHold.adminKeys("/admin/api/r/clients/C1"));
    }

    @Test
    void adminPathsNameEachUserOfSeveralPairs() {
        assertEquals(Set.of("u:A", "u:B"), RequestHold.adminKeys("/admin/realms/r/users/A/x/users/B"));
    }

    @Test
    void sessionsPathNamesTheSession() {
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys("/admin/realms/r/sessions/S1"));
        assertEquals(Set.of("s:S1"), RequestHold.adminKeys("/admin/realms/r/sessions%2FS1"));
    }

    @Test
    void scimPathNamesTheUser() {
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys("/realms/r/scim/v2/Users/U1"));
        assertEquals(Set.of("u:U1"), RequestHold.adminKeys("/realms/r/scim/v2/Users%2FU1"));
        assertEquals(Set.of(), RequestHold.adminKeys("/realms/r/scim/v2/Users"));
    }

    @Test
    void otherPathsNameNothing() {
        for (String path : new String[] {
                "/admin/realms/r/clients/x", "/admin/realms/r/users", "/admin/realms/r/users/", "/admin/realms/r",
                "/realms/r/users/U1", "/realms/r/protocol/openid-connect/token", "/admin/realms/r/users/%zz"}) {
            assertEquals(Set.of(), RequestHold.adminKeys(path), path);
        }
    }

    @Test
    void aSegmentAfterUsersThatIsNoIdMakesAHarmlessKey() {
        assertEquals(Set.of("u:count"), RequestHold.adminKeys("/admin/realms/r/users/count"));
    }

    @Test
    void bearerJwtNamesItsSubjectAndSession() {
        String token = jwt("{\"sub\":\"U1\",\"sid\":\"S1\"}");
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("Bearer " + token));
        assertEquals(Set.of("u:U1", "s:S1"), RequestHold.bearerKeys("bEaReR " + token));
    }

    @Test
    void otherBearerTokensNameNothing() {
        String payload = jwt("{\"sub\":\"U1\"}").split("\\.")[1];
        String oversized = "Bearer " + jwt("{\"sub\":\"U1\",\"pad\":\"" + "x".repeat(BearerCaller.MAX_HEADER_CHARS) + "\"}");
        for (String header : new String[] {
                null, "Basic " + jwt("{\"sub\":\"U1\"}"), "Bearer a." + payload + ".b.c.d", "Bearer opaque-token",
                "Bearer a.!!!.c", "Bearer a." + Base64.getUrlEncoder().encodeToString("[]".getBytes(StandardCharsets.UTF_8)) + ".c",
                oversized}) {
            assertEquals(Set.of(), RequestHold.bearerKeys(header), String.valueOf(header));
        }
    }

    @Test
    void deviceCodeNamesItsSingleUseKey() {
        assertEquals(Set.of("k:" + SingleUseKeys.hash("dc.abc")),
                RequestHold.formKeys("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code&device_code=abc", "r"));
    }

    @Test
    void cibaNamesItsRealm() {
        assertEquals(Set.of("r:my realm"),
                RequestHold.formKeys("grant_type=urn%3Aopenid%3Aparams%3Agrant-type%3Aciba&auth_req_id=x", RequestHold.realmOf("/realms/my%20realm/protocol/openid-connect/token")));
    }

    @Test
    void otherGrantsNameNoDeviceOrRealmKey() {
        for (String form : new String[] {"grant_type=authorization_code&code=c", "grant_type=refresh_token", "grant_type=client_credentials"}) {
            assertEquals(Set.of(), RequestHold.formKeys(form, "r"), form);
        }
    }
}
