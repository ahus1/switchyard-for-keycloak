// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.proxy.common.BearerAuth;
import org.keycloak.switchyard.proxy.common.ConfigTest;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.SwitchyardConfig;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.ControllerHold.Outcome;
import org.keycloak.switchyard.proxy.state.ControllerClient;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.LocalAdmission;

// R-PRX-132 to R-PRX-135, R-PRX-19, plan "Cutover, hold and rollback"
class ControllerHoldTest {

    static final String SECRET = ConfigTest.REQUIRED.get("switchyard.secret");
    private static final String SECRET_KEY = "u:secret-user-key";

    private static Vertx vertx;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    static ControllerHold controllerHold(Vertx vertx, SwitchyardConfig config, SwitchyardEventStore store) {
        ControllerHold hold = new ControllerHold();
        hold.vertx = vertx;
        hold.config = config;
        hold.store = store;
        hold.auth = new BearerAuth(config.secret());
        hold.modes = new InMemoryStateStore(Mode.DRAINING_TO_GREEN, Clock.systemUTC());
        return hold;
    }

    private final InMemoryEventStore store = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());

    private final SwitchyardConfig config = ConfigTest.map(withTimeout("150ms"));

    private static Map<String, String> withTimeout(String timeout) {
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", timeout);
        return properties;
    }

    private ControllerHold controller() {
        return controllerHold(vertx, config, store);
    }

    private static String body(String target, String... keys) {
        StringBuilder names = new StringBuilder();
        for (String key : keys) {
            names.append(names.length() == 0 ? "" : ",").append('"').append(key).append('"');
        }
        return "{\"target\":\"" + target + "\",\"keys\":[" + names + "]}";
    }

    private static ControllerClient.Reply reply(Future<ControllerClient.Reply> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Future<Void> never() {
        return Promise.<Void>promise().future();
    }

    private Future<ControllerClient.Reply> ask(ControllerHold hold, String target, String... keys) {
        return hold.handle("Bearer " + SECRET, body(target, keys), never());
    }

    private void queueFor(String user) {
        store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, user));
    }

    @Test
    void answersOnlyTheProxyThatPresentsTheSecretAndAcceptsOnlyWellFormedCalls() throws Exception {
        ControllerHold hold = controller();

        assertEquals(401, reply(hold.handle(null, body("GREEN", "u:a"), never())).status());
        assertEquals(401, reply(hold.handle("Bearer wrong", body("GREEN", "u:a"), never())).status());
        assertEquals(400, reply(hold.handle("Bearer " + SECRET, "{", never())).status());
        assertEquals(400, reply(hold.handle("Bearer " + SECRET, body("RED", "u:a"), never())).status());
        assertEquals(400, reply(hold.handle("Bearer " + SECRET, "{\"target\":\"GREEN\",\"keys\":[1]}", never())).status());
        assertEquals(400, reply(hold.handle("Bearer " + SECRET, "{\"target\":\"GREEN\"}", never())).status());
        assertEquals("{\"outcome\":\"NONE\"}", reply(ask(hold, "GREEN", "u:a")).body());
        assertEquals("{\"outcome\":\"NONE\"}", reply(ask(hold, "GREEN")).body());
    }

    @Test
    void releasesAsSoonAsNoQueuedBatchNamesAKeyForTheTarget() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        ControllerHold hold = controller();

        Future<ControllerClient.Reply> held = ask(hold, "GREEN", "u:a", "u:other");
        assertEquals(1, hold.current(ClusterName.GREEN));
        assertEquals("{\"outcome\":\"NONE\"}", reply(ask(hold, "GREEN", "u:other")).body(), "another user is not held");
        assertEquals("{\"outcome\":\"NONE\"}", reply(ask(hold, "BLUE", "u:a")).body(), "the source cluster is not the target");
        vertx.setTimer(20, id -> store.complete(seqId, DeliveryOutcome.APPLIED, null));

        assertEquals("{\"outcome\":\"RELEASED\"}", reply(held).body());
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    @Test
    void answersTimeoutWhenABatchIsStillQueuedAtTheHoldTimeout() throws Exception {
        queueFor("a");
        ControllerHold hold = controller();

        assertEquals("{\"outcome\":\"TIMEOUT\"}", reply(ask(hold, "GREEN", "u:a")).body());
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    @Test
    void theControllerHasNoCapOfItsOwn() throws Exception {
        queueFor("a");
        ControllerHold hold = controller();
        Promise<Void> gone = Promise.promise();
        List<Future<ControllerClient.Reply>> held = new ArrayList<>();

        for (int i = 0; i < 50; i++) {
            held.add(hold.handle("Bearer " + SECRET, body("GREEN", "u:a"), gone.future()));
        }
        assertEquals(50, hold.current(ClusterName.GREEN), "the controller does not refuse a hold that the proxy's slots admitted");
        gone.complete();
        for (Future<ControllerClient.Reply> f : held) {
            reply(f);
        }

        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    private static String callOf(int bytes) {
        String prefix = "{\"target\":\"GREEN\",\"keys\":[\"";
        String suffix = "\"]}";
        return prefix + "u".repeat(bytes - prefix.length() - suffix.length()) + suffix;
    }

    @Test
    void aBodyOfExactlyOneMebibyteIsReadAndOneByteMoreIsRefusedCountingUtf8Bytes() throws Exception {
        ControllerHold hold = controller();

        assertEquals(200, reply(hold.handle("Bearer " + SECRET, callOf(ControllerHold.MAX_BODY_BYTES), never())).status());
        assertEquals(413, reply(hold.handle("Bearer " + SECRET, callOf(ControllerHold.MAX_BODY_BYTES + 1), never())).status());
        String multibyte = "{\"target\":\"GREEN\",\"keys\":[\"" + "\u00e9".repeat(524_289) + "\"]}";
        assertTrue(multibyte.length() < ControllerHold.MAX_BODY_BYTES, "fewer characters than the limit, more bytes");
        assertEquals(413, reply(hold.handle("Bearer " + SECRET, multibyte, never())).status());
    }

    /** A stream that delivers its chunks on resume, while it is not paused, and counts what it delivered. */
    private static final class Chunks implements io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> {
        private final java.util.ArrayDeque<io.vertx.core.buffer.Buffer> pending = new java.util.ArrayDeque<>();
        private io.vertx.core.Handler<io.vertx.core.buffer.Buffer> handler;
        private io.vertx.core.Handler<Void> end;
        boolean paused;
        int delivered;
        private boolean endDelivered;

        Chunks(io.vertx.core.buffer.Buffer... chunks) {
            pending.addAll(List.of(chunks));
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> exceptionHandler(io.vertx.core.Handler<Throwable> h) {
            return this;
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> handler(io.vertx.core.Handler<io.vertx.core.buffer.Buffer> h) {
            handler = h;
            return this;
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> pause() {
            paused = true;
            return this;
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> resume() {
            paused = false;
            while (!paused && handler != null && !pending.isEmpty()) {
                delivered++;
                handler.handle(pending.poll());
            }
            if (!paused && pending.isEmpty() && end != null && !endDelivered) {
                endDelivered = true;
                end.handle(null);
            }
            return this;
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> fetch(long amount) {
            return resume();
        }

        @Override
        public io.vertx.core.streams.ReadStream<io.vertx.core.buffer.Buffer> endHandler(io.vertx.core.Handler<Void> h) {
            end = h;
            return this;
        }
    }

    @Test
    void aStreamedBodyIsReadUpToTheLimitAndNoFurtherOnceItIsPassed() throws Exception {
        ControllerHold hold = controller();
        io.vertx.core.buffer.Buffer whole = io.vertx.core.buffer.Buffer.buffer(callOf(ControllerHold.MAX_BODY_BYTES));
        Chunks exact = new Chunks(whole.getBuffer(0, 300_000), whole.getBuffer(300_000, whole.length()));

        assertEquals(200, reply(hold.handle("Bearer " + SECRET, exact, never())).status());
        assertEquals(2, exact.delivered);

        io.vertx.core.buffer.Buffer chunk = io.vertx.core.buffer.Buffer.buffer("x".repeat(400_000));
        Chunks endless = new Chunks(chunk, chunk, chunk, chunk, chunk, chunk, chunk, chunk);
        assertEquals(413, reply(hold.handle("Bearer " + SECRET, endless, never())).status());
        assertEquals(3, endless.delivered, "the stream stops at the chunk that passes the limit");
        assertTrue(endless.paused);

        Chunks unauthenticated = new Chunks(chunk);
        assertEquals(401, reply(hold.handle("Bearer wrong", unauthenticated, never())).status());
        assertEquals(0, unauthenticated.delivered, "nothing is read before the secret is checked");
    }

    @Test
    void neitherTheSecretNorAKeyIsLogged() throws Exception {
        queueFor("secret-user-key");
        List<String> logged = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage() + " " + java.util.Arrays.toString(record.getParameters()) + " " + record.getThrown());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger root = Logger.getLogger("");
        root.addHandler(handler);
        try {
            ControllerHold hold = controller();
            reply(hold.handle("Bearer wrong-" + SECRET, body("GREEN", SECRET_KEY), never()));
            reply(ask(hold, "GREEN", SECRET_KEY));
            reply(hold.handle("Bearer " + SECRET, "{" + SECRET_KEY, never()));
        } finally {
            root.removeHandler(handler);
        }

        assertTrue(logged.stream().noneMatch(m -> m.contains(SECRET) || m.contains(SECRET_KEY)), logged.toString());
    }

    /** A transport that serves each call from the controller's hold, or fails it, and records the calls. */
    static final class Wire implements ControllerClient.Transport {
        final List<Call> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        ControllerHold controller;
        int status = 200;
        boolean unreachable;
        Throwable failure;
        String garbage;
        boolean silent;

        final class Call implements ControllerClient.Operation {
            final String path;
            final String body;
            final CompletableFuture<ControllerClient.Reply> future = new CompletableFuture<>();
            final Promise<Void> gone = Promise.promise();
            boolean cancelled;
            Map<String, String> headers;

            Call(String path, String body) {
                this.path = path;
                this.body = body;
            }

            @Override
            public CompletionStage<ControllerClient.Reply> result() {
                return future;
            }

            @Override
            public void cancel() {
                cancelled = true;
                gone.tryComplete();
                future.completeExceptionally(new CancellationException());
            }
        }

        @Override
        public ControllerClient.Operation post(String path, String body, Duration connectTimeout, Duration responseTimeout) {
            return post(path, body, Map.of(), connectTimeout, responseTimeout);
        }

        @Override
        public ControllerClient.Operation post(String path, String body, Map<String, String> headers, Duration connectTimeout, Duration responseTimeout) {
            Call call = new Call(path, body);
            call.headers = headers;
            calls.add(call);
            if (silent) {
                return call;
            }
            if (failure != null) {
                call.future.completeExceptionally(failure);
            } else if (unreachable) {
                call.future.completeExceptionally(new java.io.IOException("connection refused"));
            } else if (garbage != null) {
                call.future.complete(new ControllerClient.Reply(200, garbage));
            } else if (status != 200) {
                call.future.complete(new ControllerClient.Reply(status, ""));
            } else if (controller != null) {
                controller.handle("Bearer " + SECRET, body, call.gone.future()).onSuccess(call.future::complete);
            }
            return call;
        }
    }

    static ControllerClient client(Wire wire) {
        return new ControllerClient("pod", "inc", "1", wire, (delay, task) -> () -> {
        }, () -> 0.5, ControllerClient.Timing.DEFAULT, new LocalAdmission(() -> 0L));
    }

    private static Outcome outcome(ControllerHoldCaller.Call call) throws Exception {
        return call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void theCallerSendsTheTargetAndSortedKeysToTheHoldPathAndReadsTheOutcome() throws Exception {
        long seqId = store.store(InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        store.claimNext(ClusterName.GREEN, 1);
        Wire wire = new Wire();
        wire.controller = controller();
        ControllerHoldCaller caller = new ControllerHoldCaller(wire, client(wire), Duration.ofSeconds(1), Duration.ofSeconds(3));

        ControllerHoldCaller.Call held = caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of("u:b", "u:a")), Map.of("traceparent", "00-aa-bb-01"));
        ControllerHoldCaller.Call free = caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of("u:other")), Map.of());

        assertEquals(ControllerProtocol.HOLD_PATH, wire.calls.get(0).path);
        assertEquals(body("GREEN", "u:a", "u:b"), wire.calls.get(0).body);
        assertEquals(Map.of("traceparent", "00-aa-bb-01"), wire.calls.get(0).headers);
        assertEquals(Outcome.NONE, outcome(free));
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
        assertEquals(Outcome.RELEASED, outcome(held));
        assertFalse(caller.bypassed());
    }

    @Test
    void aHoldThatTimesOutAtTheControllerIsNoOutage() throws Exception {
        queueFor("a");
        Wire wire = new Wire();
        wire.controller = controller();
        ControllerHoldCaller caller = new ControllerHoldCaller(wire, client(wire), Duration.ofSeconds(1), Duration.ofSeconds(3));

        assertEquals(Outcome.TIMEOUT, outcome(caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of("u:a")), Map.of())));
        assertFalse(caller.bypassed());
    }

    @Test
    void aFailedCallFailsWithoutDetailsAndEstablishesTheBypass() {
        for (int variant = 0; variant < 5; variant++) {
            Wire wire = new Wire();
            switch (variant) {
                case 0 -> wire.unreachable = true;
                case 1 -> wire.status = 401;
                case 2 -> wire.status = 503;
                case 3 -> wire.failure = new java.util.concurrent.TimeoutException("no reply from the controller");
                default -> wire.garbage = "{\"outcome\":\"CANCELLED\"}";
            }
            ControllerHoldCaller caller = new ControllerHoldCaller(wire, client(wire), Duration.ofSeconds(1), Duration.ofSeconds(3));

            ControllerHoldCaller.Call call = caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of(SECRET_KEY)), Map.of());
            ExecutionException e = org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class, () -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS));

            assertInstanceOf(IllegalStateException.class, e.getCause());
            assertFalse(e.getCause().getMessage().contains(SECRET_KEY));
            assertTrue(caller.bypassed(), "variant " + variant);
        }
    }

    @Test
    void cancellingACallIsNoFailureAndEndsTheControllersWait() throws Exception {
        queueFor("a");
        Wire wire = new Wire();
        ControllerHold controller = controller();
        wire.controller = controller;
        ControllerHoldCaller caller = new ControllerHoldCaller(wire, client(wire), Duration.ofSeconds(1), Duration.ofSeconds(3));

        ControllerHoldCaller.Call call = caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of("u:a")), Map.of());
        assertEquals(1, controller.current(ClusterName.GREEN));
        call.cancel();

        org.junit.jupiter.api.Assertions.assertThrows(CancellationException.class, () -> call.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        org.awaitility.Awaitility.await("the controller frees the slot").until(() -> controller.current(ClusterName.GREEN) == 0);
        assertFalse(caller.bypassed());
    }

    @Test
    void aCallTheControllerRefusesIsNoOutage() throws Exception {
        for (int status : new int[] {400, 413}) {
            Wire wire = new Wire();
            wire.status = status;
            ControllerClient client = client(wire);
            ControllerHoldCaller caller = new ControllerHoldCaller(wire, client, Duration.ofSeconds(1), Duration.ofSeconds(3));

            assertEquals(Outcome.REFUSED, outcome(caller.call(ControllerHoldCaller.serialize(ClusterName.GREEN, Set.of("u:a")), Map.of())));
            assertFalse(caller.bypassed(), "status " + status);
        }
    }
}
