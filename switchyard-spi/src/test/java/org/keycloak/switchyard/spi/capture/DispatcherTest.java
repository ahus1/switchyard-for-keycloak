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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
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
import org.keycloak.switchyard.common.Admission;
import org.keycloak.switchyard.common.ApplyAnswer;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CrossingChange;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.Release;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.WireCodes;
import org.keycloak.switchyard.common.WireHeaders;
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
    private volatile String proxyResponseBody = "{\"code\":\"QUEUE_FULL\"}";
    private volatile boolean versioned = true;
    private final List<String> checks = new CopyOnWriteArrayList<>();
    private volatile String admissionBody = "{\"accepting\":false,\"peerReady\":true}";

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
        server.createContext(ControllerProbe.ADMISSION_PATH, exchange -> {
            checks.add(exchange.getRequestURI().getQuery() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = admissionBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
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
            if (versioned) {
                exchange.getResponseHeaders().add(WireHeaders.SWITCHYARD_VERSION, "test");
            }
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
        CaptureRecord self = new CaptureRecord(CaptureState.RECORDING, 0L, route, null, null, "epoch-1", "marker-1");
        dispatcher.capture().update(self);
        // R-SPI-126: a check found the other cluster ready
        dispatcher.peer().probed(true, self);
        // R-SPI-128: a check found the controller's queue accepting and the other cluster ready
        dispatcher.controller().checked(new Admission(true, true));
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
    void contactLossAndRecoveryLogOncePerTransition() {
        Dispatcher dispatcher = dispatcher();
        messages.clear();
        dispatcher.reached(false);
        dispatcher.reached(false);
        dispatcher.reached(true);
        dispatcher.reached(true);

        assertEquals(1, messages.stream().filter(m -> m.startsWith("WARN The controller does not answer")).count());
        assertEquals(1, messages.stream().filter(m -> m.startsWith("INFO The controller answers")).count());
        assertEquals(2, dispatcher.outages());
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
                peerResponseBody = status / 100 == 2 ? "" : "{\"error\":\"" + (status == 409 ? WireCodes.APPLY_RETRY : WireCodes.NOT_APPLICABLE) + "\"}";
                proxyResponseBody = status / 100 == 2 ? "{\"seqId\":1,\"outcome\":\"queued\",\"queueId\":\"queue-1\"}" : "{\"code\":\"QUEUE_FULL\"}";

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

    /**
     * D-387: only an answer with Switchyard's header and a 2xx or a known code is the destination's; a load balancer's 502, an HTML page or an
     * unknown code leaves the outcome unknown, and on the direct route such an answer counts as no answer from the other cluster.
     */
    @Test
    void anAnswerThatIsNotSwitchyardsLeavesTheOutcomeUnknownOnBothRoutes() {
        record Case(String name, int status, boolean versioned, String body) {
        }
        List<Case> unknown = List.of(new Case("a load balancer's 502", 502, false, ""),
                new Case("an HTML page", 503, false, "<html><body>Service Unavailable</body></html>"),
                new Case("a 2xx of another server", 200, false, "{\"seqId\":1,\"outcome\":\"queued\",\"queueId\":\"queue-1\"}"),
                new Case("an unknown code", 503, true, "{\"error\":\"other\",\"code\":\"OTHER\"}"),
                new Case("an HTML page with the header", 500, true, "<html></html>"));
        for (CaptureRoute route : CaptureRoute.values()) {
            for (Case c : unknown) {
                proxyStatus.set(c.status());
                peerStatus.set(c.status());
                versioned = c.versioned();
                proxyResponseBody = c.body();
                peerResponseBody = c.body();
                Dispatcher dispatcher = dispatcher(route, Duration.ofSeconds(2));

                GroupDispatch.Answer answer = send(dispatcher);

                assertEquals(-1, answer.status(), route + " " + c.name());
                assertTrue(answer.sent(), route + " " + c.name() + ": the destination may still apply it");
                if (route == CaptureRoute.DIRECT) {
                    assertEquals(c.versioned(), dispatcher.peer().ready(), route + " " + c.name() + ": only Switchyard's answer reaches the other cluster");
                } else {
                    assertEquals(c.versioned(), dispatcher.proxyReachable(), route + " " + c.name());
                }
            }
            versioned = true;
            proxyStatus.set(409);
            peerStatus.set(409);
            proxyResponseBody = "{\"code\":\"QUEUE_CHANGED\",\"queueId\":\"queue-1\"}";
            peerResponseBody = "{\"error\":\"apply_retry\"}";
            assertEquals(409, send(dispatcher(route, Duration.ofSeconds(2))).status(), route + ": a known code is a certain refusal");
        }
    }

    // R-SPI-122, R-APL-43: the other cluster's refusals of crossing updates and the lists of its confirmation reach the outcome
    @Test
    void theDirectRouteReadsTheRefusalsOfCrossingUpdatesAndTheListsOfAConfirmation() {
        peerStatus.set(409);
        peerResponseBody = "{\"error\":\"CROSSING_CHANGE\",\"changes\":[{\"refusedObligationId\":\"o1\",\"refusingObligationIds\":[\"p1\"],"
                + "\"reason\":\"serving\"}]}";
        GroupDispatch.Answer returned = send(dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2)));
        assertTrue(returned.returned());
        assertEquals(List.of(new CrossingChange("o1", List.of("p1"), null, CrossingChange.Reason.SERVING)), returned.crossing());

        peerResponseBody = "{\"error\":\"CROSSING_CHANGE\",\"changes\":\"broken\"}";
        assertEquals(-1, send(dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2))).status(), "an unreadable refusal leaves the outcome unknown");

        UUID attempt = UUID.randomUUID();
        peerStatus.set(200);
        peerResponseBody = "{\"items\":[{\"obligationId\":\"o2\",\"attempts\":[{\"attemptId\":\"" + attempt + "\",\"obligationIds\":[\"p2\"]}]}]}";
        GroupDispatch.Answer applied = send(dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2)));
        assertEquals(List.of(new ApplyAnswer.Listing("o2", List.of(new ApplyAnswer.ListedAttempt(attempt, List.of("p2"))))), applied.listed());
    }

    // R-SPI-127: a missing reference names the object, and one that names none is a certain failure all the same
    @Test
    void theDirectRouteReadsTheMissingReference() {
        peerStatus.set(409);
        peerResponseBody = "{\"error\":\"missing_reference\",\"item\":0,\"kind\":\"realm_role\",\"name\":\"admin\"}";
        GroupDispatch.Answer missing = send(dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2)));
        assertTrue(missing.missingReference());
        assertEquals(new MissingReference(MissingReference.Kind.REALM_ROLE, "admin"), missing.missing());

        peerResponseBody = "{\"error\":\"missing_reference\"}";
        GroupDispatch.Answer unnamed = send(dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2)));
        assertEquals(409, unnamed.status());
        assertFalse(unnamed.missingReference());
    }

    @Test
    void directApplyCanReturnItsFenceRefusalAfterApplyBy() {
        peerStatus.set(503);
        peerResponseBody = "{\"error\":\"apply_too_late\"}";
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
        proxyResponseBody = "{\"code\":\"QUEUE_CHANGED\",\"queueId\":\"queue-2\"}";
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "key",
                "realm", 1L, List.of(), null, null, List.of(), null, null, null);

        GroupDispatch.Answer answer = dispatcher.attempt(GroupDispatch.Origin.LIVE, CaptureRoute.PROXY, batch, System.currentTimeMillis() + 5_000, 2_000, "queue-1");

        assertEquals(409, answer.status());
        assertEquals("queue-2", answer.queueId());
        assertEquals(List.of("queue-1"), proxyRequests.stream().map(Seen::queueId).toList());
    }

    /** R-SPI-128: nothing goes through the controller while its queue refuses, releases only wait for the other cluster. */
    @Test
    void aClosedGateSendsNoBatchThroughTheControllerAndReleasesWaitOnlyForTheOtherCluster() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.PROXY, Duration.ofSeconds(2));
        proxyStatus.set(204);
        dispatcher.controller().checked(new Admission(false, true));

        GroupDispatch.Answer answer = send(dispatcher);

        assertFalse(answer.sent());
        assertTrue(proxyRequests.isEmpty());
        assertNull(dispatcher.release(CaptureRoute.PROXY, release(), 2_000), "a release goes while the queue refuses");
        assertEquals(1, proxyRequests.size());

        dispatcher.controller().checked(new Admission(true, false));
        assertEquals("the other cluster is not ready", dispatcher.release(CaptureRoute.PROXY, release(), 2_000));
        assertEquals(1, proxyRequests.size());
    }

    /** R-SPI-128, R-SPI-81: a full queue and a send without an answer close the gate and restart the retry time; a node report opens nothing. */
    @Test
    void aFullQueueOrNoAnswerClosesTheGateAndRestartsTheRetryTimeAndOnlyACheckOpensIt() throws Exception {
        for (boolean answered : List.of(true, false)) {
            Dispatcher dispatcher = dispatcher(CaptureRoute.PROXY, Duration.ofMillis(answered ? 2_000 : 100));
            dispatcher.reached(true);
            long readySince = dispatcher.readySince(CaptureRoute.PROXY);
            Thread.sleep(20);
            proxyStatus.set(503);
            proxyResponseBody = "{\"code\":\"QUEUE_FULL\"}";
            proxyDelayMillis = answered ? 0 : 500;

            send(dispatcher);

            assertFalse(dispatcher.controller().accepting(), "answered " + answered);
            assertTrue(dispatcher.readySince(CaptureRoute.PROXY) > readySince, "the retry time restarts");
            dispatcher.reached(true);
            assertFalse(dispatcher.controller().accepting(), "a node report's answer does not open the gate");
            assertFalse(dispatcher.sending(CaptureRoute.PROXY));
            proxyRequests.clear();
            assertFalse(send(dispatcher).sent());
            assertTrue(proxyRequests.isEmpty());
            waitFor(() -> !checks.isEmpty());
            assertEquals("source=BLUE Bearer " + SECRET, checks.getFirst());
            admissionBody = "{\"accepting\":true,\"peerReady\":true}";
            dispatcher.controller().checkNow();
            waitFor(() -> dispatcher.controller().accepting());
            dispatcher.close();
            checks.clear();
            admissionBody = "{\"accepting\":false,\"peerReady\":true}";
        }
    }

    /** R-SPI-128: a batch too large for the queue fails on its own and leaves the gate open. */
    @Test
    void aBatchTooLargeLeavesTheGateOpen() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.PROXY, Duration.ofSeconds(2));
        proxyStatus.set(413);
        proxyResponseBody = "{\"code\":\"BATCH_TOO_LARGE\"}";

        GroupDispatch.Answer answer = send(dispatcher);

        assertEquals(413, answer.status());
        assertTrue(dispatcher.controller().accepting());
        assertTrue(dispatcher.sending(CaptureRoute.PROXY));
    }

    private static Release release() {
        return new Release(ClusterName.BLUE, "realm", "epoch-1", List.of("o1"));
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!condition.getAsBoolean()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out");
            Thread.sleep(10);
        }
    }

    // R-CAP-15
    @Test
    void reportsKeepTheProcessIdentityAndIncreaseTheirSequence() {
        Dispatcher dispatcher = dispatcher(CaptureRoute.DIRECT, Duration.ofSeconds(2));
        long first = dispatcher.nextReportSequence();
        assertTrue(dispatcher.nextReportSequence() > first);
        assertEquals(dispatcher.incarnation(), dispatcher.incarnation());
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
