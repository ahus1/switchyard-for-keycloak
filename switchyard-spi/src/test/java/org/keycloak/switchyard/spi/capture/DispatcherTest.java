// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.DirectSendCounts;
import org.keycloak.switchyard.common.DirectSendCounts.Origin;
import org.keycloak.switchyard.common.DirectSendCounts.Outcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.spi.SwitchyardConfig;
import org.keycloak.switchyard.spi.SwitchyardMetrics;

/**
 * A proxy that rejects a batch neither fails the request nor logs the batch contents (R-SPI-10, R-SPI-12).
 * A stalled proxy is covered on the containers by {@code CaptureIT}.
 * The dispatch carries the trace context, and the span attributes name no user, session or token (R-TRC-1, R-TRC-4, R-TRC-6).
 */
@Isolated("Captures the process-wide Dispatcher logger")
class DispatcherTest {

    private static final PatternFormatter MESSAGE = new PatternFormatter("%p %s");

    private static final String SECRET = "the-switchyard-secret";
    private static final List<SwitchyardPayload> PAYLOADS = List.of(new UserLogout("u1"), new SessionLogout("s1", "u1", true),
            new SessionLogout("s1", "u1"), new SessionLogout("s2", null), new TokenRevoke("t1", 7L));
    private static final List<SwitchyardItem> ITEMS = PAYLOADS.stream().map(payload -> SwitchyardItem.of(payload, null, null, null, null)).toList();

    private final List<String> messages = new ArrayList<>();
    private final Logger logger = Logger.getLogger(Dispatcher.class.getName());
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            synchronized (messages) {
                messages.add(MESSAGE.format(record));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final List<String> traceparents = new CopyOnWriteArrayList<>();
    private final List<Seen> proxyRequests = new CopyOnWriteArrayList<>();
    private final List<Seen> peerRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger proxyStatus = new AtomicInteger(503);
    private final AtomicInteger peerStatus = new AtomicInteger(503);
    private final AtomicBoolean waitPastApplyBy = new AtomicBoolean();
    private HttpServer ingestion;
    private HttpServer peer;
    private volatile long proxyDelayMillis;
    private volatile long peerDelayMillis;
    private volatile String peerResponseBody = "";
    private volatile String proxyResponseBody = "";

    private record Seen(String path, String applyBy, String acceptBy, String authorization, String queueId) {
    }

    @BeforeEach
    void start() throws IOException {
        ingestion = endpoint(proxyRequests, proxyStatus, false);
        peer = endpoint(peerRequests, peerStatus, true);
        logger.addHandler(handler);
    }

    private HttpServer endpoint(List<Seen> requests, AtomicInteger status, boolean direct) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String applyBy = exchange.getRequestHeaders().getFirst("Switchyard-Apply-By");
            requests.add(new Seen(exchange.getRequestURI().getPath(), applyBy, exchange.getRequestHeaders().getFirst("Switchyard-Accept-By"),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Switchyard-Queue-Id")));
            traceparents.add(String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
            try {
                if (direct && waitPastApplyBy.get()) {
                    long deadline = Long.parseLong(applyBy);
                    while (System.currentTimeMillis() <= deadline) {
                        Thread.sleep(5);
                    }
                } else {
                    Thread.sleep(direct ? peerDelayMillis : proxyDelayMillis);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] response = (direct ? peerResponseBody : proxyResponseBody).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), response.length == 0 ? -1 : response.length);
            if (response.length > 0) {
                exchange.getResponseBody().write(response);
            }
            exchange.close();
        });
        server.start();
        return server;
    }

    @AfterEach
    void stop() {
        logger.removeHandler(handler);
        ingestion.stop(0);
        peer.stop(0);
    }

    private Dispatcher dispatcher() {
        return dispatcher(ingestion.getAddress().getPort(), Duration.ofSeconds(2));
    }

    private Dispatcher dispatcher(int port, Duration timeout) {
        return dispatcher(port, peer.getAddress().getPort(), timeout, CaptureRoute.PROXY, SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
    }

    private Dispatcher dispatcher(CaptureRoute route, Duration timeout) {
        return dispatcher(ingestion.getAddress().getPort(), peer.getAddress().getPort(), timeout, route,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
    }

    private Dispatcher dispatcher(int proxyPort, int peerPort, Duration timeout, CaptureRoute route, Duration applyWindow) {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + proxyPort), SECRET, timeout, SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                URI.create("http://127.0.0.1:" + peerPort), applyWindow));
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, route, null, null, null, null));
        return dispatcher;
    }

    @Test
    void leavingTheDirectRouteWaitsForASendThatStartedOnItAndANewSendStartsOnTheProxyRoute() throws Exception {
        CaptureSwitch capture = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(1)).capture();
        CompletableFuture<Void> leaving;
        try (GroupDispatch.Held held = capture.initiating()) {
            leaving = CompletableFuture.runAsync(() -> capture.update(new CaptureRecord(CaptureState.RECORDING, 1L, CaptureRoute.PROXY, null, null,
                    null, null)));
            Thread.sleep(200);
            assertFalse(leaving.isDone());
            assertEquals(CaptureRoute.DIRECT, capture.route());
        }
        leaving.get(5, TimeUnit.SECONDS);
        try (GroupDispatch.Held held = capture.initiating()) {
            assertEquals(CaptureRoute.PROXY, capture.route());
        }
    }

    private static final SwitchyardBatch BATCH = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4",
            "key", "realm", 1L, List.of("u1"), List.of("s1"), List.of(), ITEMS, null, "epoch-1", UUID.randomUUID());

    private static GroupDispatch.Answer send(Dispatcher dispatcher, GroupDispatch.Origin origin, long timeoutMillis) {
        return dispatcher.attempt(origin, dispatcher.capture().route(), BATCH, System.currentTimeMillis() + 5_000, timeoutMillis, null);
    }

    private static GroupDispatch.Answer send(Dispatcher dispatcher) {
        return send(dispatcher, GroupDispatch.Origin.LIVE, dispatcher.config().dispatchTimeout().toMillis());
    }

    // R-SPI-12, R-LOG-13: a refusal is counted, and the log names the batch without its contents
    @Test
    void rejectedBatchIsCountedAndLoggedWithoutItsContents() {
        Dispatcher dispatcher = dispatcher();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));
        logger.setLevel(java.util.logging.Level.FINE);
        try {
            assertEquals(503, send(dispatcher).status());
        } finally {
            logger.setLevel(null);
        }

        assertEquals(1, failures(registry, "rejected"));
        List<String> logged;
        synchronized (messages) {
            logged = List.copyOf(messages);
        }
        assertTrue(logged.stream().anyMatch(m -> m.contains("Dispatch of batch " + BATCH.batchId()) && m.contains("503")), logged.toString());
        assertFalse(logged.stream().anyMatch(m -> m.contains(SECRET) || m.contains("u1") || m.contains("t1")), logged.toString());
    }

    @Test
    void theOtherClusterIsReadyOnTheDirectRouteOnlyAsACloneOfTheSameEpochAndMarker() throws Exception {
        Dispatcher dispatcher = dispatcher();
        var self = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.BLUE, "epoch-1", "marker-1", true, ClusterName.BLUE, null, null, null);
        dispatcher.capture().update(self);
        var copyBeforeTheMarker = new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, 1L, ClusterName.BLUE, "epoch-1", null, null, ClusterName.BLUE, null, null,
                null);

        dispatcher.peerProbed(true, copyBeforeTheMarker);
        long reachedAt = System.currentTimeMillis();
        Thread.sleep(20);

        assertTrue(dispatcher.peerReachable(), "the probe still reports what it reached");
        assertTrue(dispatcher.readySince(CaptureRoute.DIRECT) >= reachedAt + 20, "an ineligible peer is not ready, so no retry time is charged");

        dispatcher.peerProbed(true, self);
        long eligibleSince = dispatcher.readySince(CaptureRoute.DIRECT);
        Thread.sleep(20);

        assertEquals(eligibleSince, dispatcher.readySince(CaptureRoute.DIRECT), "ready since the probe that found the clone");
        assertTrue(eligibleSince >= reachedAt + 20, "not since the earlier probe of the copy");
    }

    @Test
    void contactLossAndRecoveryLogOncePerTransition() {
        Dispatcher dispatcher = dispatcher();
        dispatcher.peerReached(true);
        messages.clear();
        dispatcher.reached(false);
        dispatcher.reached(false);
        dispatcher.reached(true);
        dispatcher.reached(true);
        dispatcher.peerReached(false);
        dispatcher.peerReached(false);
        dispatcher.peerReached(true);
        dispatcher.peerReached(true);

        assertEquals(1, messages.stream().filter(m -> m.startsWith("WARN The controller does not answer")).count());
        assertEquals(1, messages.stream().filter(m -> m.startsWith("INFO The controller answers")).count());
        assertEquals(1, messages.stream().filter(m -> m.startsWith("WARN Cluster GREEN does not answer")).count());
        assertEquals(1, messages.stream().filter(m -> m.startsWith("INFO Cluster GREEN answers")).count());
        assertEquals(2, dispatcher.outages());
        assertEquals(2, dispatcher.peerOutages());
    }

    // R-SPI-89, R-SPI-111: the deadline goes into Apply-By on the direct route and Accept-By on the proxy route
    @Test
    void bothRoutesHandleAcknowledgementsAndRefusalsWithoutCrossingDestinations() {
        for (CaptureRoute route : CaptureRoute.values()) {
            // the controller answers an accepted batch with 202 and a body, which a 204 cannot carry
            for (int status : route == CaptureRoute.DIRECT ? List.of(204, 202, 422, 409, 503) : List.of(202, 422, 409, 503)) {
                proxyRequests.clear();
                peerRequests.clear();
                proxyStatus.set(status);
                peerStatus.set(status);
                peerResponseBody = status == 409 ? "{\"code\":\"apply_retry\"}" : "";
                proxyResponseBody = status / 100 == 2 ? "{\"seqId\":1,\"outcome\":\"queued\",\"queueId\":\"queue-1\"}" : "";

                GroupDispatch.Answer answer = send(dispatcher(route, Duration.ofSeconds(2)));

                assertEquals(status, answer.status(), route + " status " + status);
                if (status / 100 == 2) {
                    assertEquals(route == CaptureRoute.DIRECT ? DeliveryOutcome.APPLIED : DeliveryOutcome.QUEUED, answer.outcome());
                }
                List<Seen> selected = route == CaptureRoute.DIRECT ? peerRequests : proxyRequests;
                List<Seen> unused = route == CaptureRoute.DIRECT ? proxyRequests : peerRequests;
                assertEquals(1, selected.size(), route + " status " + status);
                assertTrue(unused.isEmpty(), route + " status " + status + " did not fall back");
                assertEquals("Bearer " + SECRET, selected.getFirst().authorization());
                if (route == CaptureRoute.DIRECT) {
                    assertEquals("/realms/realm/switchyard/apply", selected.getFirst().path());
                    assertTrue(Long.parseLong(selected.getFirst().applyBy()) > System.currentTimeMillis());
                    assertNull(selected.getFirst().acceptBy());
                } else {
                    assertEquals("/q/switchyard/events", selected.getFirst().path());
                    assertNull(selected.getFirst().applyBy());
                    assertTrue(Long.parseLong(selected.getFirst().acceptBy()) > System.currentTimeMillis());
                }
            }
        }
    }

    @Test
    void directApplyCanReturnItsFenceRefusalAfterApplyBy() {
        peerStatus.set(503);
        peerResponseBody = "{\"code\":\"apply_too_late\"}";
        waitPastApplyBy.set(true);
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));

        GroupDispatch.Answer answer = dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.DIRECT, BATCH, System.currentTimeMillis() + 50, 2_000,
                null);

        assertEquals(503, answer.status());
        assertEquals(1, peerRequests.size());
        assertTrue(System.currentTimeMillis() > Long.parseLong(peerRequests.getFirst().applyBy()));
        assertTrue(proxyRequests.isEmpty());
    }

    /** R-SPI-115: a proxy send names its expected queue, and the controller's refusal names the current one. */
    @Test
    void proxySendsCarryTheExpectedQueueAndARefusalNamesTheCurrentOne() throws IOException, InterruptedException {
        Dispatcher dispatcher = dispatcher(CaptureRoute.PROXY, Duration.ofSeconds(2));
        proxyStatus.set(409);
        proxyResponseBody = "{\"queueId\":\"queue-2\"}";
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "key",
                "realm", 1L, List.of(), null, null, List.of(), null, null, null);

        GroupDispatch.Answer answer = dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.PROXY, batch, System.currentTimeMillis() + 5_000, 2_000, "queue-1");

        assertEquals(409, answer.status());
        assertEquals("queue-2", answer.queueId());
        assertEquals(List.of("queue-1"), proxyRequests.stream().map(Seen::queueId).toList());
    }

    /** R-SPI-120: while the controller refuses batches because the cluster is behind its spill, no retry time is charged. */
    @Test
    void aRefusalBehindTheSpillKeepsTheControllerNotReadyUntilABatchIsAnsweredOtherwise() throws Exception {
        Dispatcher dispatcher = dispatcher(CaptureRoute.PROXY, Duration.ofSeconds(2));
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "key",
                "realm", 1L, List.of(), null, null, List.of(), null, null, null);
        proxyStatus.set(503);
        proxyResponseBody = "{\"code\":\"QUEUE_FULL\"}";
        dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.PROXY, batch, System.currentTimeMillis() + 5_000, 2_000, null);
        long readySince = dispatcher.readySince(CaptureRoute.PROXY);
        Thread.sleep(20);
        assertEquals(readySince, dispatcher.readySince(CaptureRoute.PROXY), "a full queue charges the retry time");

        proxyResponseBody = "{\"code\":\"BEHIND_SPILL\"}";
        GroupDispatch.Answer refused = dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.PROXY, batch, System.currentTimeMillis() + 5_000, 2_000, null);
        Thread.sleep(20);
        long before = System.currentTimeMillis();
        assertEquals(503, refused.status());
        assertTrue(dispatcher.readySince(CaptureRoute.PROXY) >= before, "a cluster behind its spill is not charged");

        proxyStatus.set(202);
        proxyResponseBody = "{\"seqId\":1,\"outcome\":\"queued\",\"queueId\":\"q\"}";
        long answered = System.currentTimeMillis();
        dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.PROXY, batch, System.currentTimeMillis() + 5_000, 2_000, null);
        long accepted = dispatcher.readySince(CaptureRoute.PROXY);
        assertTrue(accepted >= answered, "the time behind the spill is not charged afterwards either");
        Thread.sleep(20);
        assertEquals(accepted, dispatcher.readySince(CaptureRoute.PROXY), "ready again once a batch is answered without the code");
    }

    @Test
    void directAttemptsCountAllOriginsAndOutcomesWithoutMetrics() throws Exception {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        DirectSendCounts first = dispatcher.directSends();

        for (int status : List.of(204, 422)) {
            peerStatus.set(status);
            send(dispatcher);
            send(dispatcher, GroupDispatch.Origin.RELAY, 2_000);
        }
        DirectSendCounts second = dispatcher.directSends();

        assertEquals(first.incarnation(), second.incarnation());
        assertTrue(second.sequence() > first.sequence());
        for (Origin origin : List.of(Origin.LIVE, Origin.OUTBOX_RELAY)) {
            assertEquals(0, attempts(first, origin, Outcome.ACKNOWLEDGED));
            assertEquals(1, attempts(second, origin, Outcome.ACKNOWLEDGED));
            assertEquals(1, attempts(second, origin, Outcome.REJECTED));
            assertEquals(0, attempts(second, origin, Outcome.TIMEOUT));
            assertEquals(0, attempts(second, origin, Outcome.FAILURE));
        }
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.PROXY, null, null, null, null));
        send(dispatcher);
        send(dispatcher, GroupDispatch.Origin.RELAY, 2_000);
        assertEquals(second.counts(), dispatcher.directSends().counts());
    }

    @Test
    void directAttemptsDistinguishTimeoutAndConnectionFailure() throws Exception {
        peerDelayMillis = 1_000;
        Dispatcher slow = dispatcher(CaptureRoute.DIRECT, Duration.ofMillis(100));
        send(slow);
        send(slow, GroupDispatch.Origin.RELAY, 100);
        DirectSendCounts timedOut = slow.directSends();
        for (Origin origin : List.of(Origin.LIVE, Origin.OUTBOX_RELAY)) {
            assertEquals(1, attempts(timedOut, origin, Outcome.TIMEOUT), origin.toString());
        }

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        Dispatcher refused = dispatcher(ingestion.getAddress().getPort(), closedPort, Duration.ofSeconds(1), CaptureRoute.DIRECT,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW);
        send(refused);
        send(refused, GroupDispatch.Origin.RELAY, 1_000);
        DirectSendCounts failed = refused.directSends();
        for (Origin origin : List.of(Origin.LIVE, Origin.OUTBOX_RELAY)) {
            assertEquals(1, attempts(failed, origin, Outcome.FAILURE), origin.toString());
        }
    }

    @Test
    void directAttemptsAreAlsoPublishedAsMetrics() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));
        peerStatus.set(204);

        send(dispatcher);

        assertEquals(1, attempts(dispatcher.directSends(), Origin.LIVE, Outcome.ACKNOWLEDGED));
        assertEquals(1, registry.get("switchyard.direct.send.attempts").tag("origin", "live").tag("outcome", "acknowledged").counter().count());
    }

    @Test
    void missingPeerCountsAsFailureForEachOrigin() {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + ingestion.getAddress().getPort()), SECRET, Duration.ofSeconds(2),
                SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES, SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME,
                null, SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW));
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L, CaptureRoute.DIRECT, null, null, null, null));
        send(dispatcher);
        send(dispatcher, GroupDispatch.Origin.RELAY, 2_000);
        DirectSendCounts counts = dispatcher.directSends();
        for (Origin origin : List.of(Origin.LIVE, Origin.OUTBOX_RELAY)) {
            assertEquals(1, attempts(counts, origin, Outcome.FAILURE), origin.toString());
        }
    }

    @Test
    void concurrentDirectAttemptsAreNotLost() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        peerStatus.set(204);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var requests = new ArrayList<CompletableFuture<Void>>();
            for (int i = 0; i < 24; i++) {
                requests.add(CompletableFuture.runAsync(() -> send(dispatcher), executor));
            }
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).join();
        }
        assertEquals(24, attempts(dispatcher.directSends(), Origin.LIVE, Outcome.ACKNOWLEDGED));
    }

    private static long attempts(DirectSendCounts counts, Origin origin, Outcome outcome) {
        return counts.counts().stream().filter(count -> count.origin() == origin && count.outcome() == outcome)
                .findFirst().orElseThrow().attempts();
    }

    @Test
    void timeoutsAndRefusedConnectionsNeverUseTheOtherRoute() throws IOException {
        proxyDelayMillis = 500;
        peerDelayMillis = 500;
        assertEquals(-1, send(dispatcher(CaptureRoute.PROXY, Duration.ofMillis(100))).status());
        assertEquals(1, proxyRequests.size());
        assertTrue(peerRequests.isEmpty());

        proxyRequests.clear();
        peerRequests.clear();
        assertEquals(-1, send(dispatcher(CaptureRoute.DIRECT, Duration.ofMillis(100))).status());
        assertEquals(1, peerRequests.size());
        assertTrue(proxyRequests.isEmpty());

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        proxyRequests.clear();
        peerRequests.clear();
        assertEquals(-1, send(dispatcher(closedPort, peer.getAddress().getPort(), Duration.ofSeconds(1), CaptureRoute.PROXY,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW)).status());
        assertTrue(peerRequests.isEmpty());

        assertEquals(-1, send(dispatcher(ingestion.getAddress().getPort(), closedPort, Duration.ofSeconds(1), CaptureRoute.DIRECT,
                SwitchyardConfig.DEFAULT_DIRECT_APPLY_WINDOW)).status());
        assertTrue(proxyRequests.isEmpty());
    }

    // R-MET-4 … R-MET-6
    @Test
    void sendIsMeasuredAndARejectionCounted() {
        Dispatcher dispatcher = dispatcher();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));

        send(dispatcher);

        assertEquals(1, registry.get("switchyard.capture.send").timer().count());
        assertTrue(registry.get("switchyard.capture.batch.bytes").summary().totalAmount() > 0);
        assertEquals(1, failures(registry, "rejected"));
        assertEquals(0, failures(registry, "timeout") + failures(registry, "failed"));
    }

    // R-MET-6, R-TRC-4: the span keeps "failed" for a timeout, the counter tells it apart
    @Test
    void timeoutIsCountedApartFromAFailure() throws IOException {
        proxyDelayMillis = 1_000;
        Dispatcher slow = dispatcher(ingestion.getAddress().getPort(), Duration.ofMillis(100));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        slow.metrics(SwitchyardMetrics.of(registry));
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        Dispatcher refused = dispatcher(closed, Duration.ofSeconds(2));
        refused.metrics(SwitchyardMetrics.of(registry));

        assertEquals(-1, send(slow).status());
        assertEquals(-1, send(refused).status());

        assertEquals(1, failures(registry, "timeout"));
        assertEquals(1, failures(registry, "failed"));
        assertEquals(2, registry.get("switchyard.capture.send").timer().count());
    }

    private static double failures(SimpleMeterRegistry registry, String outcome) {
        return registry.get("switchyard.capture.send.failures").tag("outcome", outcome).counter().count();
    }

    // R-TRC-1
    @Test
    void dispatchCarriesTheContextOfTheCurrentSpan() {
        SpanContext context = SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331", TraceFlags.getSampled(), TraceState.getDefault());
        try (Scope ignored = Span.wrap(context).makeCurrent()) {
            send(dispatcher());
        }

        assertEquals(List.of("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"), traceparents);
    }

    // R-TRC-6: without tracing, the current span context is invalid
    @Test
    void dispatchWithoutSpanSendsNoTraceparent() {
        send(dispatcher());

        assertEquals(List.of("null"), traceparents);
    }

    // R-TRC-4
    @Test
    void spanAttributesNameTheBatchButNoUserSessionOrToken() {
        Span span = SdkTracerProvider.builder().build().get("test").spanBuilder(Tracing.DISPATCH_SPAN).startSpan();
        UUID batchId = UUID.randomUUID();

        Tracing.describe(span, batchId, "realm", ClusterName.BLUE, ClusterName.GREEN, "26.8.2", ITEMS, true);
        Tracing.outcome(span, "sent");

        Map<String, String> attributes = new HashMap<>();
        ((ReadableSpan) span).toSpanData().getAttributes().forEach((key, value) -> attributes.put(key.getKey(), String.valueOf(value)));
        assertEquals(Map.of("switchyard.batch.id", batchId.toString(), "switchyard.realm", "realm", "switchyard.source", "BLUE",
                "switchyard.target", "GREEN", "switchyard.source_version", "26.8.2",
                "switchyard.items", "USER_LOGOUT=1,SESSION_LOGOUT=3,TOKEN_REVOKE=1", "switchyard.guarded", "true", "switchyard.outcome", "sent"),
                attributes);
    }
}
