// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.concurrent.CopyOnWriteArrayList;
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
import org.keycloak.switchyard.common.BatchSummary;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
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
class DispatcherTest {

    private static final PatternFormatter MESSAGE = new PatternFormatter("%s");

    private static final String SECRET = "the-switchyard-secret";
    private static final String BODY = "{\"secretData\":\"the-password-hash\"}";
    private static final List<SwitchyardPayload> PAYLOADS = List.of(new UserLogout("u1"), new SessionLogout("s1", "u1", true),
            new SessionLogout("s1", "u1"), new SessionLogout("s2", null), new TokenRevoke("t1", 7L));
    private static final List<SwitchyardItem> ITEMS = PAYLOADS.stream().map(payload -> SwitchyardItem.of(payload, null, null)).toList();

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
    private HttpServer ingestion;
    private volatile long delayMillis;

    @BeforeEach
    void start() throws IOException {
        ingestion = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ingestion.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            traceparents.add(String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        ingestion.start();
        logger.addHandler(handler);
    }

    @AfterEach
    void stop() {
        logger.removeHandler(handler);
        ingestion.stop(0);
    }

    private Dispatcher dispatcher() {
        return dispatcher(ingestion.getAddress().getPort(), Duration.ofSeconds(2));
    }

    private Dispatcher dispatcher(int port, Duration timeout) {
        Dispatcher dispatcher = new Dispatcher(new SwitchyardConfig(ClusterName.BLUE,
                URI.create("http://127.0.0.1:" + port), SECRET, timeout, SwitchyardConfig.DEFAULT_RESYNC_MAX_ENTRIES,
                SwitchyardConfig.DEFAULT_CAPTURE_REFRESH_INTERVAL, new SecretKeySpec(new byte[32], "AES"),
                SwitchyardConfig.DEFAULT_OUTBOX_SEND_TIMEOUT, SwitchyardConfig.DEFAULT_OUTBOX_MAX_RETRY_TIME));
        dispatcher.capture().update(new CaptureRecord(CaptureState.RECORDING, 0L));
        return dispatcher;
    }

    @Test
    void rejectedBatchIsCountedAndLoggedWithoutItsContents() {
        Dispatcher dispatcher = dispatcher();
        BatchSummary summary = BatchSummary.of(UUID.randomUUID(), "realm", ITEMS);

        assertEquals("rejected", dispatcher.send(summary, BODY.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, dispatcher.dispatchFailures());
        List<String> logged;
        synchronized (messages) {
            logged = List.copyOf(messages);
        }
        assertTrue(logged.stream().anyMatch(m -> m.contains("Dispatch failed for " + summary) && m.contains("503")), logged.toString());
        // R-SPI-25
        assertTrue(logged.stream().anyMatch(m -> m.endsWith("to resync, send {\"users\":[\"u1\"],\"sessions\":[{\"id\":\"s1\",\"userId\":\"u1\"},{\"id\":\"s2\"}],\"revokedTokens\":[{\"id\":\"t1\",\"expiresAt\":7}]}")),
                logged.toString());
        assertFalse(logged.stream().anyMatch(m -> m.contains(SECRET) || m.contains("the-password-hash")), logged.toString());
    }

    // R-MET-4 … R-MET-6
    @Test
    void sendIsMeasuredAndARejectionCounted() {
        Dispatcher dispatcher = dispatcher();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        dispatcher.metrics(SwitchyardMetrics.of(registry));
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);

        dispatcher.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), body);

        assertEquals(1, registry.get("switchyard.capture.send").timer().count());
        assertEquals(body.length, registry.get("switchyard.capture.batch.bytes").summary().totalAmount());
        assertEquals(1, failures(registry, "rejected"));
        assertEquals(0, failures(registry, "timeout") + failures(registry, "failed"));
    }

    // R-MET-6, R-TRC-4: the span keeps "failed" for a timeout, the counter tells it apart
    @Test
    void timeoutIsCountedApartFromAFailure() throws IOException {
        delayMillis = 1_000;
        Dispatcher slow = dispatcher(ingestion.getAddress().getPort(), Duration.ofMillis(100));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        slow.metrics(SwitchyardMetrics.of(registry));
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        Dispatcher refused = dispatcher(closed, Duration.ofSeconds(2));
        refused.metrics(SwitchyardMetrics.of(registry));

        assertEquals("failed", slow.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));
        assertEquals("failed", refused.send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8)));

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
            dispatcher().send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));
        }

        assertEquals(List.of("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"), traceparents);
    }

    // R-TRC-6: without tracing, the current span context is invalid
    @Test
    void dispatchWithoutSpanSendsNoTraceparent() {
        dispatcher().send(BatchSummary.of(UUID.randomUUID(), "realm", ITEMS), BODY.getBytes(StandardCharsets.UTF_8));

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
