// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.ProxyRoleProfile;
import org.keycloak.switchyard.proxy.StubController;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;

/** Runs the public listener against in-process Vert.x stubs on the ports of the test configuration. */
@QuarkusTest
@TestProfile(RoutingTest.Own.class)
class RoutingTest {

    public static class Own extends ProxyRoleProfile {
    }

    private static final int BLUE_PORT = 18081;
    private static final int GREEN_PORT = 18082;
    private static final int CHUNK = 64 * 1024;
    private static final long LARGE = 96L * 1024 * 1024;

    record Seen(String cluster, String method, String uri, Map<String, List<String>> headers, String body) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> String.join(",", e.getValue())).findFirst().orElse(null);
        }
    }

    static final String CAPTURE_POLL = "/realms/master/switchyard/capture";
    private static final List<Seen> seen = new CopyOnWriteArrayList<>();
    private static final Map<String, Promise<Void>> gates = new ConcurrentHashMap<>();
    private static Vertx vertx;
    private static HttpServer blueStub;
    private static HttpServer greenStub;
    private static HttpClient client;

    private final StubController.States modes = StubController.states();

    @Inject
    LocalAdmission localAdmission;

    @TestHTTPResource
    URL publicUrl;

    private final java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        blueStub = listen(BLUE_PORT, "blue");
        greenStub = listen(GREEN_PORT, "green");
        client = vertx.createHttpClient();
    }

    @AfterAll
    static void stopStubs() throws Exception {
        client.close();
        await(CompletableFuture.allOf(blueStub.close().toCompletionStage().toCompletableFuture(),
                greenStub.close().toCompletionStage().toCompletableFuture()));
        await(vertx.close().toCompletionStage().toCompletableFuture());
    }

    @BeforeEach
    @AfterEach
    void resetMode() {
        for (Mode mode : Mode.values()) {
            modes.compareAndSet(mode, Mode.BLUE, "test");
        }
        seen.clear();
        gates.clear();
    }

    private static HttpServer listen(int port, String cluster) throws Exception {
        return await(vertx.createHttpServer().requestHandler(req -> handle(cluster, req)).listen(port)
                .toCompletionStage().toCompletableFuture());
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(20, TimeUnit.SECONDS);
    }

    private static Promise<Void> gate(String name) {
        return gates.computeIfAbsent(name, n -> Promise.promise());
    }

    private static void handle(String cluster, HttpServerRequest req) {
        String path = req.path();
        if (path.equals(CAPTURE_POLL)) {
            // CaptureMonitor polls the cluster URL directly; only proxied requests belong in seen
            req.response().setStatusCode(404).end();
        } else if (path.equals("/upload")) {
            var received = new AtomicLong();
            req.handler(chunk -> {
                if (received.getAndAdd(chunk.length()) == 0) {
                    gate("upload-first").tryComplete();
                }
            });
            req.endHandler(v -> req.response().end(Long.toString(received.get())));
        } else if (path.equals("/download")) {
            var sent = new AtomicLong();
            req.response().setChunked(true);
            pump(req, sent, CHUNK, LARGE);
        } else if (path.equals("/download-open")) {
            req.response().setChunked(true).write(Buffer.buffer("first"));
            gate("download-first-sent").tryComplete();
            gate("download-release").future().onSuccess(v -> req.response().end("second"));
        } else if (path.equals("/slow")) {
            req.response().setChunked(true).write(Buffer.buffer(cluster + "-"));
            gate("slow-started").tryComplete();
            gate("slow-release").future().onSuccess(v -> req.response().end("done"));
        } else {
            req.body().onSuccess(body -> {
                seen.add(new Seen(cluster, req.method().name(), req.uri(),
                        req.headers().entries().stream().collect(java.util.stream.Collectors.groupingBy(
                                Map.Entry::getKey, java.util.stream.Collectors.mapping(Map.Entry::getValue,
                                        java.util.stream.Collectors.toList()))),
                        body.toString()));
                req.response().putHeader("X-Cluster", cluster).end(cluster);
            });
        }
    }

    private static void pump(HttpServerRequest req, AtomicLong sent, int chunk, long total) {
        var response = req.response();
        while (sent.get() < total) {
            if (response.writeQueueFull()) {
                response.drainHandler(v -> pump(req, sent, chunk, total));
                return;
            }
            response.write(Buffer.buffer(new byte[chunk]));
            sent.addAndGet(chunk);
        }
        response.end();
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        return send(http, method, path, body, headers);
    }

    private HttpResponse<String> send(java.net.http.HttpClient http, String method, String path, String body, String... headers)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void switchTo(Mode target) {
        assertTrue(modes.compareAndSet(Mode.BLUE, target, "test"));
    }

    /** One row of the routing table of the multi-node spec (R-PRX-23): the step, a request path of it, and which markers it carries. */
    static Stream<Arguments> routingTableRows() {
        String token = "/realms/r/protocol/openid-connect/token";
        return Stream.of(
                Arguments.of("Browser authentication flow", "/realms/r/login-actions/authenticate", true, false, true),
                Arguments.of("Broker callback", "/realms/r/broker/oidc/endpoint", true, false, true),
                Arguments.of("Authorization code redemption", token, false, true, true),
                Arguments.of("Refresh", token, true, false, false),
                Arguments.of("Revocation", "/realms/r/protocol/openid-connect/revoke", true, false, false),
                Arguments.of("Introspection", token + "/introspect", true, false, false),
                Arguments.of("User info", "/realms/r/protocol/openid-connect/userinfo", true, false, false),
                Arguments.of("Logout", "/realms/r/protocol/openid-connect/logout", true, false, false),
                Arguments.of("Logout confirmation", "/realms/r/protocol/openid-connect/logout/logout-confirm", true, false, true),
                Arguments.of("Device authorization: verification", "/realms/r/device", true, false, false),
                Arguments.of("Device authorization: polling", token, true, false, false),
                Arguments.of("CIBA: callback", "/realms/r/protocol/openid-connect/ext/ciba/auth/callback", true, false, false),
                Arguments.of("CIBA: polling", token, true, false, false),
                Arguments.of("Pushed authorization request", "/realms/r/protocol/openid-connect/ext/par/request", true, false,
                        false),
                Arguments.of("Authorization after a pushed authorization request", "/realms/r/protocol/openid-connect/auth",
                        true, false, false),
                Arguments.of("SAML artifact resolution", "/realms/r/protocol/saml/resolve", true, false, false),
                Arguments.of("Action token link with a marker", "/realms/r/login-actions/action-token", true, false, true),
                Arguments.of("Action token link without a marker", "/realms/r/login-actions/action-token", false, false, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routingTableRows")
    void routesTheStepOfTheRoutingTableWhileDraining(String step, String path, boolean cookieNamesDrainedFrom,
            boolean codeNamesDrainedFrom, boolean attributed) {
        for (Mode mode : List.of(Mode.DRAINING_TO_GREEN, Mode.DRAINING_TO_BLUE)) {
            ClusterName drainedTo = Routing.defaultCluster(mode);
            ClusterName drainedFrom = drainedTo == ClusterName.BLUE ? ClusterName.GREEN : ClusterName.BLUE;
            ClusterName cookie = cookieNamesDrainedFrom ? drainedFrom : null;
            ClusterName code = codeNamesDrainedFrom ? drainedFrom : null;
            assertEquals(attributed ? drainedFrom : drainedTo, Routing.route(mode, path, cookie, code), step + " in " + mode);
        }
    }

    @Test
    void pinsASamlLogoutResponseByItsCookieMarkerWhileDraining() throws Exception {
        switchTo(Mode.DRAINING_TO_GREEN);
        String saml = "/realms/r/protocol/saml";
        String form = "application/x-www-form-urlencoded";
        String marker = "AUTH_SESSION_ID=abc.def~sy-blue";
        String response = "SAMLResponse=PHNhbWxwOkxvZ291dFJlc3BvbnNlLz4%3D&RelayState=x";
        assertEquals("blue", send("POST", saml, response, "Content-Type", form, "Cookie", marker).body());
        assertEquals(response, seen.getLast().body());
        assertEquals("blue", send("GET", saml + "?SAMLResponse=abc&SigAlg=x", null, "Cookie", marker).body());
        assertEquals("green", send("POST", saml, "SAMLRequest=PHNhbWxwOkxvZ291dFJlcXVlc3QvPg%3D%3D", "Content-Type", form, "Cookie", marker).body());
        assertEquals("green", send("POST", saml, response, "Content-Type", form).body());
        assertEquals("green", send("POST", saml + "/resolve", response, "Content-Type", form, "Cookie", marker).body());
    }

    @Test
    void routesByModeAndDrainingDefaultsToTheDrainedToCluster() throws Exception {
        assertEquals("blue", send("GET", "/realms/master/account", null).body());
        switchTo(Mode.DRAINING_TO_GREEN);
        assertEquals("green", send("GET", "/", null).body());
        assertTrue(modes.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "test"));
        assertEquals("green", send("GET", "/", null).body());
        assertTrue(modes.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "test"));
        assertEquals("blue", send("GET", "/", null).body());
        assertTrue(modes.compareAndSet(Mode.DRAINING_TO_BLUE, Mode.BLUE, "test"));
        assertEquals("blue", send("GET", "/", null).body());
    }

    @Test
    void preservesMethodPathQueryBodyHostAndCookies() throws Exception {
        var status = new CompletableFuture<Integer>();
        client.request(new RequestOptions().setMethod(HttpMethod.PUT)
                        .setServer(SocketAddress.inetSocketAddress(publicUrl.getPort(), "localhost"))
                        .setHost("idp.example.org").setPort(8443).setURI("/realms/master/a%20b/c?x=1&y=%2F&x=2"))
                .compose(request -> {
                    request.putHeader("Cookie", "AUTH_SESSION_ID=abc; KEYCLOAK_SESSION=def");
                    return request.send("payload");
                })
                .onSuccess(response -> status.complete(response.statusCode())).onFailure(status::completeExceptionally);
        assertEquals(200, await(status));
        Seen request = seen.get(0);
        assertEquals("PUT", request.method());
        assertEquals("/realms/master/a%20b/c?x=1&y=%2F&x=2", request.uri());
        assertEquals("payload", request.body());
        assertEquals("AUTH_SESSION_ID=abc; KEYCLOAK_SESSION=def", request.header("Cookie"));
        assertEquals("idp.example.org:8443", request.header("Host"));
        assertNull(request.header("X-Forwarded-Host"));
    }

    @Test
    void passesTraceHeadersUnchangedWhenTracingIsDisabled() throws Exception {
        String parent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        send("GET", "/tracing-test", null, "traceparent", parent, "tracestate", "vendor=value", "baggage", "key=value");
        assertEquals(parent, seen.getLast().header("traceparent"));
        assertEquals("vendor=value", seen.getLast().header("tracestate"));
        assertEquals("key=value", seen.getLast().header("baggage"));
        send("GET", "/tracing-test", null);
        assertNull(seen.getLast().header("traceparent"));
        assertNull(seen.getLast().header("tracestate"));
        assertNull(seen.getLast().header("baggage"));
    }

    @Test
    void replacesForwardedAndRemovesXForwardedHeadersOfAnUntrustedPeer() throws Exception {
        // the test configuration trusts 127.0.0.1 only
        var untrusted = java.net.http.HttpClient.newBuilder().localAddress(java.net.InetAddress.getByName("127.0.0.2")).build();
        send(untrusted, "GET", "/", null, "Forwarded", "for=6.6.6.6;proto=https;host=evil.example", "X-Forwarded-For", "6.6.6.6",
                "X-Forwarded-Proto", "https", "X-Forwarded-Host", "evil.example", "X-Forwarded-Port", "1");
        Seen request = seen.get(0);
        assertEquals("for=127.0.0.2;proto=http;host=\"localhost:" + publicUrl.getPort() + "\"", request.header("Forwarded"));
        assertEquals(1, request.headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Forwarded")).count());
        assertTrue(request.headers.keySet().stream().noneMatch(name -> name.toLowerCase(Locale.ROOT).startsWith("x-forwarded-")));
    }

    @Test
    void takesTheClientFromTheForwardedHeaderOfATrustedPeer() throws Exception {
        send("GET", "/", null, "Forwarded", "for=192.0.2.1;proto=https;host=idp.example.org, for=127.0.0.1",
                "X-Forwarded-For", "6.6.6.6", "X-Forwarded-Host", "evil.example");
        Seen request = seen.get(0);
        assertEquals("for=192.0.2.1;proto=https;host=idp.example.org", request.header("Forwarded"));
        assertTrue(request.headers.keySet().stream().noneMatch(name -> name.toLowerCase(Locale.ROOT).startsWith("x-forwarded-")));
    }

    @Test
    void usesATrustedPeerItselfWhenItsForwardedHeaderIsMissingOrMalformed() throws Exception {
        String own = "for=127.0.0.1;proto=http;host=\"localhost:" + publicUrl.getPort() + "\"";
        send("GET", "/", null, "X-Forwarded-For", "192.0.2.1");
        send("GET", "/", null, "Forwarded", "for=192.0.2.1;proto=gopher");
        assertEquals(List.of(own, own), seen.stream().map(request -> request.header("Forwarded")).toList());
    }

    @Test
    void answers404ForTheExtensionsPathsInEveryFormWithoutContactingAnUpstream() throws Exception {
        for (String path : List.of("/realms/master/switchyard/apply", "/realms/master/switchyard/", "/realms/master/switchyard",
                "/admin/realms/r/switchyard/resync", "/admin/realms/r/switchyard", "/realms/r/%73witchyard/apply",
                "/realms/a%2Db/switchyard/apply?x=1", "/realms/master/./switchyard/apply", "/realms/r/x/../switchyard/apply",
                "/realms/r/x/%2e%2e/switchyard/apply", "/realms/r/x%2F..%2Fswitchyard/apply", "/realms/r%2Fswitchyard/apply",
                "//realms//r//switchyard/apply", "/realms/r/switchyard;a=b/apply", "/realms;x=y/r/switchyard/apply",
                "/admin;x=y/realms/r;y=z/switchyard/resync", "/admin/./realms/r/switchyard/resync", "/admin//realms/r//switchyard",
                "/admin/realms/r/%73witchyard/resync", "/realms/r/switchyard%3Ba=b/apply")) {
            for (String method : List.of("POST", "GET")) {
                assertEquals(404, send(method, path, method.equals("POST") ? "{}" : null).statusCode(), method + " " + path);
            }
        }
        switchTo(Mode.DRAINING_TO_GREEN);
        assertEquals(404, send("POST", "/realms/master/switchyard/apply", "{}").statusCode());
        assertEquals(404, send("POST", "/admin/realms/master/switchyard/resync", "{}").statusCode());
        assertTrue(seen.isEmpty(), "no upstream was contacted");
    }

    @Test
    void answers400ForAPathThatDoesNotDecodeWithoutContactingAnUpstream() throws Exception {
        for (String path : List.of("/realms/r/%zz/apply", "/realms/r/switchyard/%", "/realms/r/%c3/x", "/realms/r/%2")) {
            var request = client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setURI(path))
                    .compose(r -> r.send()).toCompletionStage().toCompletableFuture();
            assertEquals(400, await(request).statusCode(), path);
        }
        assertTrue(seen.isEmpty(), "no upstream was contacted");
    }

    @Test
    void forwardsTheOtherPathsUnchanged() throws Exception {
        List<String> paths = List.of("/realms/master/switchyardx", "/realms/r/protocol/openid-connect/token", "/admin/realms/r/users",
                "/realms/switchyard/account", "/admin/realms/switchyard/users", "/admin/realms/r/users/switchyard",
                "/realms/r/x/switchyard", "/realms/r/%2573witchyard/apply", "/realms/r/a%2Fb");
        for (String path : paths) {
            assertEquals(200, send("GET", path, null).statusCode(), path);
        }
        assertEquals(paths, seen.stream().map(Seen::uri).toList());
    }

    @Test
    void answers502WhenTheUpstreamIsDown() throws Exception {
        await(blueStub.close().toCompletionStage().toCompletableFuture());
        try {
            assertEquals(502, send("GET", "/", null).statusCode());
        } finally {
            blueStub = listen(BLUE_PORT, "blue");
        }
    }

    @Test
    void aClientThatDisconnectsReleasesItsAdmissionOnceAndALaterCompletionChangesNothing() throws Exception {
        assertEquals(0, localAdmission.inFlight(ClusterName.BLUE));
        var connection = new CompletableFuture<io.vertx.core.http.HttpConnection>();
        client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setURI("/slow"))
                .compose(request -> {
                    connection.complete(request.connection());
                    return request.send();
                });
        await(gate("slow-started").future().toCompletionStage().toCompletableFuture());
        assertEquals(1, localAdmission.inFlight(ClusterName.BLUE));

        await(connection).close();
        org.awaitility.Awaitility.await("the disconnect released the admission").atMost(java.time.Duration.ofSeconds(10))
                .until(() -> localAdmission.inFlight(ClusterName.BLUE) == 0);

        gate("slow-release").complete();
        assertEquals("blue", send("GET", "/", null).body());
        org.awaitility.Awaitility.await("nothing is counted").atMost(java.time.Duration.ofSeconds(10))
                .until(() -> localAdmission.inFlight(ClusterName.BLUE) == 0);
        assertEquals(0, localAdmission.inFlight(ClusterName.BLUE));
        assertEquals(0, localAdmission.inFlight(ClusterName.GREEN));
    }

    @Test
    void requestInProgressFinishesOnItsOriginalUpstream() throws Exception {
        CompletableFuture<HttpResponse<String>> inFlight = CompletableFuture.supplyAsync(() -> {
            try {
                return send("GET", "/slow", null);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        await(gate("slow-started").future().toCompletionStage().toCompletableFuture());
        switchTo(Mode.DRAINING_TO_GREEN);
        assertEquals("green", send("GET", "/", null).body());
        assertFalse(inFlight.isDone());
        gate("slow-release").complete();
        assertEquals("blue-done", await(inFlight).body());
    }

    @Test
    void streamsLargeBodiesInBothDirections() throws Exception {
        var uploaded = new CompletableFuture<String>();
        var uploadFirstChunkSent = new CompletableFuture<Void>();
        client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost("localhost").setPort(publicUrl.getPort())
                .setURI("/upload")).onSuccess(request -> {
                    request.setChunked(true);
                    request.response().compose(r -> r.body()).onSuccess(b -> uploaded.complete(b.toString()))
                            .onFailure(uploaded::completeExceptionally);
                    request.write(Buffer.buffer(new byte[CHUNK]));
                    // The upstream sees the first chunk while the request is still open, so nothing is buffered until its end.
                    gate("upload-first").future().onSuccess(v -> {
                        uploadFirstChunkSent.complete(null);
                        uploadRest(request, new AtomicLong(CHUNK));
                    });
                }).onFailure(uploaded::completeExceptionally);
        await(uploadFirstChunkSent);
        assertEquals(Long.toString(LARGE), await(uploaded));

        var downloaded = new AtomicLong();
        var done = new CompletableFuture<Integer>();
        client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setURI("/download"))
                .compose(request -> request.send())
                .onSuccess(response -> {
                    response.handler(chunk -> downloaded.addAndGet(chunk.length()));
                    response.endHandler(v -> done.complete(response.statusCode()));
                }).onFailure(done::completeExceptionally);
        assertEquals(200, await(done));
        assertEquals(LARGE, downloaded.get());
    }

    @Test
    void forwardsTheBodiesOfHttp2RequestsWithoutContentLength() throws Exception {
        var http2 = vertx.createHttpClient(new io.vertx.core.http.HttpClientOptions()
                .setProtocolVersion(io.vertx.core.http.HttpVersion.HTTP_2).setHttp2ClearTextUpgrade(false));
        try {
            var options = new RequestOptions().setHost("localhost").setPort(publicUrl.getPort());
            var posted = new CompletableFuture<String>();
            http2.request(new RequestOptions(options).setMethod(HttpMethod.POST).setURI("/h2-post")).compose(request -> {
                // an HTTP/2 client may stream a body in DATA frames without announcing its length
                request.setChunked(true).write("first-");
                return request.send(Buffer.buffer("second"));
            }).compose(response -> response.body()).onSuccess(b -> posted.complete(b.toString()))
                    .onFailure(posted::completeExceptionally);
            assertEquals("blue", await(posted));
            assertEquals("first-second", seen.get(0).body());

            var got = new CompletableFuture<String>();
            http2.request(new RequestOptions(options).setURI("/h2-get")).compose(request -> request.send())
                    .compose(response -> response.body()).onSuccess(b -> got.complete(b.toString()))
                    .onFailure(got::completeExceptionally);
            assertEquals("blue", await(got));
            assertEquals("", seen.get(1).body());
        } finally {
            http2.close();
        }
    }

    private static void uploadRest(io.vertx.core.http.HttpClientRequest request, AtomicLong sent) {
        while (sent.get() < LARGE) {
            if (request.writeQueueFull()) {
                request.drainHandler(v -> uploadRest(request, sent));
                return;
            }
            request.write(Buffer.buffer(new byte[CHUNK]));
            sent.addAndGet(CHUNK);
        }
        request.end();
    }

    @Test
    void relaysResponseChunksBeforeTheUpstreamResponseEnds() throws Exception {
        var firstChunk = new CompletableFuture<String>();
        var body = new CompletableFuture<String>();
        client.request(new RequestOptions().setHost("localhost").setPort(publicUrl.getPort()).setURI("/download-open"))
                .compose(request -> request.send())
                .onSuccess(response -> {
                    var received = new StringBuilder();
                    response.handler(chunk -> {
                        received.append(chunk);
                        firstChunk.complete(received.toString());
                    });
                    response.endHandler(v -> body.complete(received.toString()));
                }).onFailure(body::completeExceptionally);
        assertEquals("first", await(firstChunk));
        assertFalse(body.isDone());
        gate("download-release").complete();
        assertEquals("firstsecond", await(body));
    }

    private static final long SECOND = 1_000_000_000L;

    private static ProxySnapshot applied(long version, Mode mode, boolean closing, Long deadline) {
        return new ProxySnapshot(version, "test", mode, closing, CaptureState.RECORDING, false, null, null, false, deadline);
    }

    private static LocalAdmission.Router flowRouter() {
        return (snapshot, closing) -> Routing.route(snapshot.mode(), closing, "/realms/r/login-actions/authenticate", ClusterName.BLUE, null);
    }

    @Test
    void theLocalCountdownEndsTheDrainWithoutTheControllerAndAnExtensionRestoresIt() {
        AtomicLong nanos = new AtomicLong(5 * SECOND);
        var admission = new LocalAdmission(nanos::get);
        admission.publish(applied(1, Mode.DRAINING_TO_GREEN, false, nanos.get() + 10 * SECOND), (old, next) -> {
        });

        var draining = admission.admit(flowRouter());
        assertEquals(ClusterName.BLUE, draining.cluster());

        nanos.addAndGet(10 * SECOND);
        var expired = admission.admit(flowRouter());
        assertEquals(ClusterName.GREEN, expired.cluster());
        assertEquals(1, admission.inFlight(ClusterName.BLUE));
        assertEquals(1, admission.inFlight(ClusterName.GREEN));

        admission.publish(applied(2, Mode.DRAINING_TO_GREEN, false, nanos.get() + 5 * SECOND), (old, next) -> {
        });
        var extended = admission.admit(flowRouter());
        assertEquals(ClusterName.BLUE, extended.cluster());
        assertEquals(2, extended.state().version());

        nanos.addAndGet(5 * SECOND);
        assertEquals(ClusterName.GREEN, admission.admit(flowRouter()).cluster());
    }

    @Test
    void aLateClosingUpdateEndsTheDrainBeforeItsCountdownDoesAndAReturnLeavesIt() {
        AtomicLong nanos = new AtomicLong(0);
        var admission = new LocalAdmission(nanos::get);
        admission.publish(applied(1, Mode.DRAINING_TO_GREEN, false, 60 * SECOND), (old, next) -> {
        });
        assertEquals(ClusterName.BLUE, admission.admit(flowRouter()).cluster());

        admission.publish(applied(2, Mode.DRAINING_TO_GREEN, true, 60 * SECOND), (old, next) -> {
        });
        assertEquals(ClusterName.GREEN, admission.admit(flowRouter()).cluster());

        admission.publish(applied(3, Mode.BLUE, false, null), (old, next) -> {
        });
        assertEquals(ClusterName.BLUE, admission.admit(flowRouter()).cluster());
        assertFalse(admission.snapshot().closingAt(Long.MAX_VALUE));
    }

    @Test
    void aProxyWithoutAnAppliedSnapshotAdmitsNothing() {
        var admission = new LocalAdmission(() -> 0);
        assertThrows(IllegalStateException.class, () -> admission.admit(flowRouter()));
        assertEquals(0, admission.inFlight(ClusterName.BLUE) + admission.inFlight(ClusterName.GREEN));
    }
}
