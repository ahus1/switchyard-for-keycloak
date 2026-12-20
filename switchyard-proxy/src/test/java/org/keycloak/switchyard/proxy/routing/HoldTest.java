// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.ProxyRoleProfile;
import org.keycloak.switchyard.proxy.StubController;
import org.keycloak.switchyard.proxy.common.Mode;

/** The per-request hold while a queued batch names the request's user or session (R-PRX-19 … R-PRX-22). */
@QuarkusTest
@TestProfile(HoldTest.Profile.class)
public class HoldTest {

    private static final int BLUE_PORT = 19191;
    private static final int GREEN_PORT = 19192;
    private static final AttributeKey<String> HOLD_OUTCOME = AttributeKey.stringKey("switchyard.outcome");
    private static final Duration HOLD_TIMEOUT = Duration.ofSeconds(1);

    public static class Profile extends ProxyRoleProfile {
        @Override
        protected Map<String, String> options() {
            return Map.of(
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.hold.timeout", HOLD_TIMEOUT.toMillis() + "ms",
                    "switchyard.hold.max-requests", "2",
                    "quarkus.otel.sdk.disabled", "false",
                    "quarkus.otel.simple", "true",
                    // without a metric reader, the stop skips the 5 s wait of https://github.com/quarkusio/quarkus/pull/56352; remove with Quarkus 3.40.2
                    "quarkus.otel.metrics.exporter", "none");
        }
    }

    private static Vertx vertx;
    private static final AtomicInteger FORWARDED = new AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicReference<String> LAST_BODY = new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<List<String>> TRACEPARENTS = new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<List<String>> TRACESTATES = new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<List<String>> BAGGAGE = new java.util.concurrent.atomic.AtomicReference<>();
    private static final List<HttpServer> STUBS = new java.util.ArrayList<>();

    @TestHTTPResource
    URL publicUrl;

    private final StubController.States modes = StubController.states();

    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "switchyard.instance-id")
    String instanceId;

    @Inject
    RequestHold hold;

    @Inject
    InMemorySpanExporter spans;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String user = "user-" + UUID.randomUUID();
    private final String session = "session-" + UUID.randomUUID();
    private long heldBefore;
    private long timeoutsBefore;
    private long overflowsBefore;

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        for (int port : new int[] {BLUE_PORT, GREEN_PORT}) {
            STUBS.add(vertx.createHttpServer().requestHandler(request -> {
                if (request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(503).end();
                    return;
                }
                FORWARDED.incrementAndGet();
                TRACEPARENTS.set(request.headers().getAll("traceparent"));
                TRACESTATES.set(request.headers().getAll("tracestate"));
                BAGGAGE.set(request.headers().getAll("baggage"));
                request.body().onComplete(body -> {
                    LAST_BODY.set(body.succeeded() ? body.result().toString() : null);
                    request.response().setStatusCode(204).end();
                });
            }).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
        }
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void draining() {
        heldBefore = hold.held(ClusterName.GREEN);
        timeoutsBefore = hold.timeouts(ClusterName.GREEN);
        overflowsBefore = hold.overflows(ClusterName.GREEN);
        FORWARDED.set(0);
        setMode(Mode.DRAINING_TO_GREEN);
    }

    @AfterEach
    void reset() {
        setMode(Mode.BLUE);
    }

    private void setMode(Mode mode) {
        assertTrue(modes.compareAndSet(modes.mode(), mode, "test"));
    }

    @Test
    void publicRequestCarriesOneChildTraceContext() throws Exception {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String parentId = "00f067aa0ba902b7";
        String traceparent = "00-" + traceId + "-" + parentId + "-01";
        spans.reset();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/tracing-test"))
                .header("traceparent", traceparent).header("tracestate", "vendor=value").header("baggage", "key=value").GET().build();
        assertEquals(204, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(1, TRACEPARENTS.get().size(), "the upstream receives one traceparent");
        assertEquals(List.of("vendor=value"), TRACESTATES.get());
        assertEquals(List.of("key=value"), BAGGAGE.get());
        String forwarded = TRACEPARENTS.get().getFirst();
        assertTrue(forwarded.startsWith("00-" + traceId + "-"), forwarded);
        assertFalse(forwarded.equals(traceparent), forwarded);
        Awaitility.await("the proxy server and client spans").untilAsserted(() -> {
            var server = spans.getFinishedSpanItems().stream()
                    .filter(s -> s.getKind() == SpanKind.SERVER && s.getTraceId().equals(traceId) && s.getParentSpanId().equals(parentId))
                    .findFirst().orElseThrow();
            var client = spans.getFinishedSpanItems().stream()
                    .filter(s -> s.getKind() == SpanKind.CLIENT && s.getTraceId().equals(traceId) && s.getParentSpanId().equals(server.getSpanId()))
                    .findFirst().orElseThrow();
            assertEquals("00-" + traceId + "-" + client.getSpanId() + "-01", forwarded);
        });
    }

    @Test
    void publicRequestWithoutTraceHeadersGetsANewTrace() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/tracing-test")).GET().build();
        assertEquals(204, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(1, TRACEPARENTS.get().size());
        assertTrue(TRACEPARENTS.get().getFirst().matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}"), TRACEPARENTS.toString());
        assertTrue(TRACESTATES.get().isEmpty());
        assertTrue(BAGGAGE.get().isEmpty());
    }

    private static String jwt(String payload) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }

    private String token() {
        return jwt("{\"sub\":\"" + user + "\",\"sid\":\"" + session + "\"}");
    }

    private long queue(String batchUser, String batchSession) {
        return StubController.queue(batchUser, batchSession);
    }

    private void deliver(long seqId) {
        StubController.deliver(seqId);
    }

    private CompletableFuture<HttpResponse<String>> get(String cookie) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/realms/r/account"));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> post(String path, String parameter, String value) {
        var body = parameter + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8);
        return http.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitHeld(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(10)).until(condition);
    }

    private void assertHeldUntilDelivered(CompletableFuture<HttpResponse<String>> response, long seqId) throws Exception {
        awaitHeld(() -> hold.current(ClusterName.GREEN) == 1);
        Thread.sleep(150);
        assertFalse(response.isDone());
        assertEquals(0, FORWARDED.get());
        deliver(seqId);
        assertEquals(204, response.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(1, FORWARDED.get());
        assertEquals(timeoutsBefore, hold.timeouts(ClusterName.GREEN));
    }

    @Test
    void recordsTheHoldAsAChildOfThePublicRequestsServerSpan() throws Exception {
        spans.reset();
        long seqId = queue(user, "other-" + UUID.randomUUID());
        var response = get("KEYCLOAK_IDENTITY=" + jwt("{\"sub\":\"" + user + "\"}"));
        awaitHeld(() -> hold.current(ClusterName.GREEN) == 1);
        Thread.sleep(100);
        deliver(seqId);
        assertEquals(204, response.get(5, TimeUnit.SECONDS).statusCode());

        awaitHeld(() -> spans.getFinishedSpanItems().stream().anyMatch(s -> s.getName().equals("switchyard hold")));
        var held = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard hold")).toList();
        assertEquals(1, held.size());
        var span = held.getFirst();
        assertEquals("released", span.getAttributes().get(HOLD_OUTCOME));
        assertEquals("GREEN", span.getAttributes().get(AttributeKey.stringKey("switchyard.target")));
        assertEquals(1L, span.getAttributes().get(AttributeKey.longKey("switchyard.hold.keys")));
        assertTrue(span.getEndEpochNanos() - span.getStartEpochNanos() >= 100_000_000L);
        assertTrue(spans.getFinishedSpanItems().stream().anyMatch(s -> s.getSpanContext().getSpanId().equals(span.getParentSpanId())
                && s.getKind() == io.opentelemetry.api.trace.SpanKind.SERVER), "the hold is a child of the request's server span");
    }

    @Test
    void holdsAnIdentityCookieOfAUserUntilTheBatchIsDelivered() throws Exception {
        long seqId = queue(user, "other-" + UUID.randomUUID());
        assertHeldUntilDelivered(get("a=b; KEYCLOAK_IDENTITY=" + jwt("{\"sub\":\"" + user + "\"}")), seqId);
    }

    @Test
    void holdsAnIdentityCookieOfASessionUntilTheBatchIsDelivered() throws Exception {
        long seqId = queue("other-" + UUID.randomUUID(), session);
        assertHeldUntilDelivered(get("KEYCLOAK_IDENTITY=" + jwt("{\"sid\":\"" + session + "\"}")), seqId);
    }

    @ParameterizedTest
    @CsvSource({
            "/realms/r/protocol/openid-connect/token, refresh_token",
            "/realms/r/protocol/openid-connect/revoke, token",
            "/realms/r/protocol/openid-connect/token/introspect, token",
            "/realms/r/protocol/openid-connect/logout, id_token_hint"})
    void holdsATokenParameterUntilTheBatchIsDelivered(String path, String parameter) throws Exception {
        long seqId = queue("other-" + UUID.randomUUID(), session);
        assertHeldUntilDelivered(post(path, parameter, token()), seqId);
    }

    /** Sends a form without {@code Content-Length}: in DATA frames over HTTP/2, or chunked over HTTP/1.1. */
    private CompletableFuture<Integer> postWithoutLength(boolean http2, String body) {
        var status = new CompletableFuture<Integer>();
        if (!http2) {
            http.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/realms/r/protocol/openid-connect/token"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofString(body))).build(), HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, e) -> {
                        if (e != null) {
                            status.completeExceptionally(e);
                        } else {
                            status.complete(response.statusCode());
                        }
                    });
            return status;
        }
        var client = vertx.createHttpClient(new io.vertx.core.http.HttpClientOptions()
                .setProtocolVersion(io.vertx.core.http.HttpVersion.HTTP_2).setHttp2ClearTextUpgrade(false));
        client.request(new io.vertx.core.http.RequestOptions().setHost("localhost").setPort(publicUrl.getPort())
                .setMethod(io.vertx.core.http.HttpMethod.POST).setURI("/realms/r/protocol/openid-connect/token"))
                .compose(request -> {
                    request.putHeader("Content-Type", "application/x-www-form-urlencoded").setChunked(true);
                    return request.send(io.vertx.core.buffer.Buffer.buffer(body));
                }).onSuccess(response -> status.complete(response.statusCode())).onFailure(status::completeExceptionally);
        return status.whenComplete((v, e) -> client.close());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void holdsAFormWithoutALengthAndStripsItsMarker(boolean http2) throws Exception {
        long seqId = queue("other-" + UUID.randomUUID(), session);
        var response = postWithoutLength(http2, "grant_type=authorization_code&code=abc~sy-green&refresh_token="
                + URLEncoder.encode(token(), StandardCharsets.UTF_8));
        awaitHeld(() -> hold.current(ClusterName.GREEN) == 1);
        Thread.sleep(150);
        assertFalse(response.isDone());
        assertEquals(0, FORWARDED.get());
        deliver(seqId);
        assertEquals(204, response.get(5, TimeUnit.SECONDS));
        assertEquals(timeoutsBefore, hold.timeouts(ClusterName.GREEN));
        assertTrue(LAST_BODY.get().startsWith("grant_type=authorization_code&code=abc&refresh_token="), LAST_BODY.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void forwardsAFormWithoutALengthPastTheLimitWhole(boolean http2) throws Exception {
        long seqId = queue(user, session);
        String body = "grant_type=authorization_code&code=abc~sy-green&padding=" + "x".repeat(70 * 1024);
        assertEquals(204, postWithoutLength(http2, body).get(5, TimeUnit.SECONDS));
        assertEquals(body, LAST_BODY.get());
        assertEquals(heldBefore, hold.held(ClusterName.GREEN));
        deliver(seqId);
    }

    @Test
    void freesTheSlotOfAHeldRequestWhoseClientDisconnects() throws Exception {
        long seqId = queue(user, session);
        var response = get("KEYCLOAK_IDENTITY=" + token());
        awaitHeld(() -> hold.current(ClusterName.GREEN) == 1);
        response.cancel(true);
        Awaitility.await().atMost(Duration.ofMillis(500)).pollInterval(Duration.ofMillis(10)).until(() -> hold.current(ClusterName.GREEN) == 0);
        assertEquals(timeoutsBefore, hold.timeouts(ClusterName.GREEN));
        deliver(seqId);
    }

    @Test
    void holdsALogoutQueryParameter() throws Exception {
        long seqId = queue(user, "other-" + UUID.randomUUID());
        var response = http.sendAsync(HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort()
                + "/realms/r/protocol/openid-connect/logout?id_token_hint=" + URLEncoder.encode(token(), StandardCharsets.UTF_8))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertHeldUntilDelivered(response, seqId);
    }

    @Test
    void doesNotHoldARequestWhoseNamesNoBatchShares() throws Exception {
        long seqId = queue("other-" + UUID.randomUUID(), "other-" + UUID.randomUUID());
        assertEquals(204, post("/realms/r/protocol/openid-connect/token", "refresh_token", token()).get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(heldBefore, hold.held(ClusterName.GREEN));
        deliver(seqId);
    }

    @Test
    void doesNotHoldOnAMalformedToken() throws Exception {
        long seqId = queue(user, session);
        for (String malformed : List.of("not-a-jwt", "a.b.c", "a." + Base64.getUrlEncoder().encodeToString("[1".getBytes(StandardCharsets.UTF_8)) + ".c", jwt("[]"),
                jwt("{\"sub\":1,\"sid\":null}"))) {
            assertEquals(204, post("/realms/r/protocol/openid-connect/token", "refresh_token", malformed).get(5, TimeUnit.SECONDS).statusCode());
            assertEquals(204, get("KEYCLOAK_IDENTITY=" + malformed).get(5, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(heldBefore, hold.held(ClusterName.GREEN));
        deliver(seqId);
    }

    @Test
    void forwardsAfterTheTimeoutAndCountsIt() throws Exception {
        long seqId = queue(user, session);
        long start = System.nanoTime();
        var response = post("/realms/r/protocol/openid-connect/token", "refresh_token", token()).get(10, TimeUnit.SECONDS);
        assertEquals(204, response.statusCode());
        assertTrue(System.nanoTime() - start >= HOLD_TIMEOUT.toNanos());
        assertEquals(heldBefore + 1, hold.held(ClusterName.GREEN));
        assertEquals(timeoutsBefore + 1, hold.timeouts(ClusterName.GREEN));
        assertReported();
        deliver(seqId);
    }

    @Test
    void forwardsRequestsBeyondTheLimitWithoutAHoldAndCountsThem() throws Exception {
        long seqId = queue(user, session);
        var first = get("KEYCLOAK_IDENTITY=" + token());
        var second = get("KEYCLOAK_IDENTITY=" + token());
        awaitHeld(() -> hold.current(ClusterName.GREEN) == 2);
        assertEquals(204, get("KEYCLOAK_IDENTITY=" + token()).get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(overflowsBefore + 1, hold.overflows(ClusterName.GREEN));
        assertFalse(first.isDone());
        deliver(seqId);
        assertEquals(204, first.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(204, second.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(heldBefore + 2, hold.held(ClusterName.GREEN));
        assertReported();
    }

    /** The proxy's hold counts reach the controller in its next poll, which a poll in flight delays by at most the long poll unless the stub ends it. */
    private void assertReported() {
        Awaitility.await("the controller has the proxy's hold counts").atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            StubController.nudge();
            var green = StubController.counters(instanceId).path("targets").path("GREEN");
            assertEquals(hold.held(ClusterName.GREEN), green.path("held").asLong());
            assertEquals(hold.timeouts(ClusterName.GREEN), green.path("holdTimeouts").asLong());
            assertEquals(hold.overflows(ClusterName.GREEN), green.path("holdOverflows").asLong());
        });
    }

    @Test
    void doesNotHoldInSteadyModes() throws Exception {
        long seqId = queue(user, session);
        for (Mode mode : List.of(Mode.BLUE, Mode.GREEN)) {
            setMode(mode);
            assertEquals(204, post("/realms/r/protocol/openid-connect/token", "refresh_token", token()).get(5, TimeUnit.SECONDS).statusCode());
            assertEquals(204, get("KEYCLOAK_IDENTITY=" + token()).get(5, TimeUnit.SECONDS).statusCode());
        }
        assertEquals(heldBefore, hold.held(ClusterName.GREEN));
        deliver(seqId);
    }
}
