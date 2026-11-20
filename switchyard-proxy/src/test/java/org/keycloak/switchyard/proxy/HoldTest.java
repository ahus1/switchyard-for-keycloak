// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import jakarta.inject.Inject;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;

/** The per-request hold while a queued batch names the request's user or session (R-PRX-19 … R-PRX-22). */
@QuarkusTest
@TestProfile(HoldTest.Profile.class)
class HoldTest {

    private static final int BLUE_PORT = 19191;
    private static final int GREEN_PORT = 19192;
    private static final AttributeKey<String> HOLD_OUTCOME = AttributeKey.stringKey("switchyard.hold.outcome");
    private static final Duration HOLD_TIMEOUT = Duration.ofSeconds(1);

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.clusters.blue.management-url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.management-url", "http://localhost:" + GREEN_PORT,
                    "switchyard.hold.timeout", HOLD_TIMEOUT.toMillis() + "ms",
                    "switchyard.hold.max-requests", "2",
                    "quarkus.otel.sdk.disabled", "false",
                    "quarkus.otel.simple", "true");
        }
    }

    private static Vertx vertx;
    private static final AtomicInteger FORWARDED = new AtomicInteger();
    private static final List<HttpServer> STUBS = new java.util.ArrayList<>();

    @TestHTTPResource
    URL publicUrl;

    @Inject
    StateStore modes;

    @Inject
    SwitchyardEventStore store;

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
                if (request.path().equals("/health/ready") || request.path().equals("/realms/master/switchyard/capture")) {
                    request.response().setStatusCode(503).end();
                    return;
                }
                FORWARDED.incrementAndGet();
                request.resume();
                request.end().onComplete(v -> request.response().setStatusCode(204).end());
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
        assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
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
        return store.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "hold-realm", 1L,
                List.of(batchUser), List.of(batchSession), null, List.of(SwitchyardItem.of(new SessionLogout(batchSession, batchUser), NONCE, BODY)), null, null));
    }

    private void deliver(long seqId) {
        store.claim(ClusterName.GREEN, seqId).orElseThrow();
        store.complete(seqId, DeliveryOutcome.APPLIED, null);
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

    private static void awaitHeld(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "condition not met in time");
            Thread.sleep(10);
        }
    }

    private void assertHeldUntilDelivered(CompletableFuture<HttpResponse<String>> response, long seqId) throws Exception {
        awaitHeld(() -> hold.held(ClusterName.GREEN) == heldBefore + 1);
        Thread.sleep(150);
        assertFalse(response.isDone());
        assertEquals(0, FORWARDED.get());
        deliver(seqId);
        assertEquals(204, response.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(1, FORWARDED.get());
        assertEquals(timeoutsBefore, hold.timeouts(ClusterName.GREEN));
    }

    @Test
    void recordsTheHoldOnThePublicRequestsServerSpan() throws Exception {
        spans.reset();
        long seqId = queue(user, "other-" + UUID.randomUUID());
        var response = get("KEYCLOAK_IDENTITY=" + jwt("{\"sub\":\"" + user + "\"}"));
        awaitHeld(() -> hold.held(ClusterName.GREEN) == heldBefore + 1);
        Thread.sleep(100);
        deliver(seqId);
        assertEquals(204, response.get(5, TimeUnit.SECONDS).statusCode());

        awaitHeld(() -> spans.getFinishedSpanItems().stream().anyMatch(s -> s.getAttributes().get(HOLD_OUTCOME) != null));
        var held = spans.getFinishedSpanItems().stream().filter(s -> s.getAttributes().get(HOLD_OUTCOME) != null).toList();
        assertEquals(1, held.size());
        assertEquals("released", held.getFirst().getAttributes().get(HOLD_OUTCOME));
        assertTrue(held.getFirst().getAttributes().get(AttributeKey.longKey("switchyard.hold.millis")) >= 100);
        assertTrue(held.getFirst().getKind() == io.opentelemetry.api.trace.SpanKind.SERVER, "the hold is on the request's server span");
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
        for (String malformed : List.of("not-a-jwt", "a.b.c", "a." + Base64.getUrlEncoder().encodeToString("[1".getBytes()) + ".c", jwt("[]"),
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
        deliver(seqId);
    }

    @Test
    void forwardsRequestsBeyondTheLimitWithoutAHoldAndCountsThem() throws Exception {
        long seqId = queue(user, session);
        var first = get("KEYCLOAK_IDENTITY=" + token());
        var second = get("KEYCLOAK_IDENTITY=" + token());
        awaitHeld(() -> hold.held(ClusterName.GREEN) == heldBefore + 2);
        assertEquals(204, get("KEYCLOAK_IDENTITY=" + token()).get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(overflowsBefore + 1, hold.overflows(ClusterName.GREEN));
        assertFalse(first.isDone());
        deliver(seqId);
        assertEquals(204, first.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(204, second.get(5, TimeUnit.SECONDS).statusCode());
        assertEquals(heldBefore + 2, hold.held(ClusterName.GREEN));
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
