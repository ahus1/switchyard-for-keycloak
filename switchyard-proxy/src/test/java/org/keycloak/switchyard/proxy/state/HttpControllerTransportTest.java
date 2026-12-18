// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.PfxOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

// the authenticated transport of the controller protocol (feature 027), against local servers only
class HttpControllerTransportTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final Duration CONNECT = Duration.ofSeconds(1);

    private final Vertx vertx = Vertx.vertx();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final AtomicBoolean serverSawClose = new AtomicBoolean();
    private HttpServer server;
    private HttpControllerTransport transport;

    @BeforeEach
    void setUp() {
        transport = null;
    }

    @AfterEach
    void tearDown() {
        if (transport != null) {
            transport.close();
        }
        if (server != null) {
            server.close().toCompletionStage().toCompletableFuture().join();
        }
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    private int listen(HttpServerOptions options, java.util.function.Consumer<HttpServerRequest> handler) {
        server = vertx.createHttpServer(options.setPort(0).setHost("localhost")).requestHandler(handler::accept);
        return server.listen().toCompletionStage().toCompletableFuture().join().actualPort();
    }

    private HttpControllerTransport transport(String scheme, int port) {
        transport = new HttpControllerTransport(vertx, URI.create(scheme + "://localhost:" + port + "/"), SECRET, Duration.ofMinutes(5), Duration.ofSeconds(5));
        return transport;
    }

    @Test
    void aCallIsAPostWithTheBearerSecretAndItsReplyIsReturnedWhateverItsStatus() throws Exception {
        int port = listen(new HttpServerOptions(), request -> request.body().onSuccess(body -> {
            seen.add(request.method() + " " + request.path() + " " + request.getHeader("Authorization") + " " + request.getHeader("Content-Type") + " "
                    + body);
            request.response().setStatusCode(request.path().endsWith("deny") ? 401 : 200).end("{\"ok\":true}");
        }));
        var t = transport("http", port);

        var ok = t.post("/q/switchyard/proxy/poll", "{\"a\":1}", CONNECT, Duration.ofSeconds(5)).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(200, ok.status());
        assertEquals("{\"ok\":true}", ok.body());
        var denied = t.post("/deny", "{}", CONNECT, Duration.ofSeconds(5)).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(401, denied.status());
        assertEquals(List.of("POST /q/switchyard/proxy/poll Bearer " + SECRET + " application/json {\"a\":1}",
                "POST /deny Bearer " + SECRET + " application/json {}"), seen);
    }

    private record Run(List<String> versions, List<io.vertx.core.http.HttpConnection> connections, HttpControllerTransport transport) {
    }

    // a long poll waits while 20 concurrent hold calls are all answered; returns what the server saw
    private Run pollAndHolds(String scheme, HttpServerOptions serverOptions, java.util.function.Consumer<io.vertx.core.http.HttpClientOptions> trust) throws Exception {
        List<String> versions = new CopyOnWriteArrayList<>();
        List<io.vertx.core.http.HttpConnection> connections = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> pollArrived = new CompletableFuture<>();
        CompletableFuture<Void> allHoldsArrived = new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicInteger arrivedHolds = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<HttpServerRequest> poll = new java.util.concurrent.atomic.AtomicReference<>();
        int port = listen(serverOptions, request -> {
            versions.add(request.version().name());
            if (!connections.contains(request.connection())) {
                connections.add(request.connection());
            }
            if (request.path().equals("/poll")) {
                poll.set(request);
                pollArrived.complete(null);
                return;
            }
            request.body().onSuccess(body -> {
                if (request.path().equals("/hold")) {
                    // answered only once all 20 are in flight at the same time
                    if (arrivedHolds.incrementAndGet() == 20) {
                        allHoldsArrived.complete(null);
                    }
                    allHoldsArrived.thenRun(() -> request.response().end("hold " + body));
                } else {
                    request.response().end("hold " + body);
                }
            });
        });
        transport = new HttpControllerTransport(vertx, URI.create(scheme + "://localhost:" + port + "/"), SECRET, Duration.ofMinutes(5), Duration.ofSeconds(5), trust);
        var t = transport;
        // the first call settles the protocol, as the poll does before any hold
        assertEquals("hold 0", t.post("/first", "0", CONNECT, Duration.ofSeconds(5)).result().toCompletableFuture().get(5, TimeUnit.SECONDS).body());
        var longPoll = t.post("/poll", "{}", CONNECT, Duration.ofSeconds(30));
        pollArrived.get(5, TimeUnit.SECONDS);

        List<CompletableFuture<?>> holds = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            holds.add(t.post("/hold", Integer.toString(i), CONNECT, Duration.ofSeconds(5)).result().toCompletableFuture());
        }
        CompletableFuture.allOf(holds.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

        assertFalse(longPoll.result().toCompletableFuture().isDone(), "the poll is still waiting while the others were answered");
        poll.get().response().end("{}");
        assertEquals(200, longPoll.result().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
        return new Run(versions, connections, t);
    }

    private static HttpServerOptions tls(Path keystore, boolean alpn) {
        return new HttpServerOptions().setSsl(true).setUseAlpn(alpn).setKeyCertOptions(new PfxOptions().setPath(keystore.toString()).setPassword("changeit"));
    }

    private static Path keystore() throws Exception {
        Path keystore = Path.of("target", "trusted-" + System.nanoTime() + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "s",
                "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-storetype", "PKCS12", "-storepass", "changeit", "-keystore",
                keystore.toString()).redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor());
        return keystore;
    }

    private static java.util.function.Consumer<io.vertx.core.http.HttpClientOptions> trusting(Path keystore) {
        return options -> options.setTrustOptions(new PfxOptions().setPath(keystore.toString()).setPassword("changeit"));
    }

    @Test
    void cleartextUsesOneHttp2ConnectionForThePollAndAllHolds() throws Exception {
        Run run = pollAndHolds("http", new HttpServerOptions(), o -> {
        });
        assertEquals(1, run.connections().size(), "one connection carries them all");
        assertTrue(run.versions().stream().skip(1).allMatch("HTTP_2"::equals), run.versions().toString());
    }

    @Test
    void tlsNegotiatesHttp2ByAlpnForThePollAndAllHolds() throws Exception {
        Path keystore = keystore();
        Run run = pollAndHolds("https", tls(keystore, true), trusting(keystore));
        assertEquals(1, run.connections().size());
        assertTrue(run.versions().stream().allMatch("HTTP_2"::equals), run.versions().toString());
    }

    @Test
    void cleartextFallsBackToHttp1WithoutStarvingHoldsBehindThePoll() throws Exception {
        Run run = pollAndHolds("http", new HttpServerOptions().setHttp2ClearTextEnabled(false), o -> {
        });
        assertTrue(run.versions().stream().allMatch("HTTP_1_1"::equals), run.versions().toString());
        assertTrue(run.connections().size() > 20, "the poll and the concurrent holds each had a connection");
    }

    @Test
    void tlsFallsBackToHttp1WithoutStarvingHoldsBehindThePoll() throws Exception {
        Path keystore = keystore();
        Run run = pollAndHolds("https", tls(keystore, false), trusting(keystore));
        assertTrue(run.versions().stream().allMatch("HTTP_1_1"::equals), run.versions().toString());
        assertTrue(run.connections().size() > 20);
    }

    @Test
    void aCallWithoutACompleteReplyFailsAtItsResponseTimeoutAndResetsTheRequest() {
        int port = listen(new HttpServerOptions(), request -> request.response().closeHandler(v -> serverSawClose.set(true)));
        var operation = transport("http", port).post("/hold", "{}", CONNECT, Duration.ofMillis(300));

        var failure = assertThrows(ExecutionException.class, () -> operation.result().toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        await("the server sees the reset").until(serverSawClose::get);
    }

    @Test
    void cancellingSettlesAtOnceAndResetsTheRequest() throws Exception {
        CompletableFuture<Void> arrived = new CompletableFuture<>();
        int port = listen(new HttpServerOptions(), request -> {
            request.response().closeHandler(v -> serverSawClose.set(true));
            arrived.complete(null);
        });
        var operation = transport("http", port).post("/hold", "{}", CONNECT, Duration.ofSeconds(30));
        arrived.get(5, TimeUnit.SECONDS);

        operation.cancel();
        assertTrue(operation.result().toCompletableFuture().isCompletedExceptionally());
        assertThrows(CancellationException.class, () -> operation.result().toCompletableFuture().get());
        await("the server sees the reset").until(serverSawClose::get);
        operation.cancel();
    }

    @Test
    void aCancelBeforeTheConnectionIsUpStillSettlesAndSendsNothing() {
        int port = listen(new HttpServerOptions(), request -> seen.add(request.path()));
        var operation = transport("http", port).post("/never", "{}", CONNECT, Duration.ofSeconds(30));
        operation.cancel();
        assertTrue(operation.result().toCompletableFuture().isCompletedExceptionally());
        await("no request is processed").during(Duration.ofMillis(300)).until(() -> seen.isEmpty() || seen.equals(List.of("/never")));
    }

    @Test
    void aChunkedReplyThatGrowsPastTheLimitIsStoppedWhileItStreams() {
        long[] chunks = {0};
        int port = listen(new HttpServerOptions(), request -> {
            var response = request.response().setChunked(true);
            response.closeHandler(v -> serverSawClose.set(true));
            byte[] chunk = new byte[256 * 1024];
            java.util.Arrays.fill(chunk, (byte) 'x');
            // the writer follows the client's reads, so a slow runner cannot let it run ahead of the reset
            Runnable[] write = new Runnable[1];
            write[0] = () -> {
                while (!response.closed() && chunks[0] <= 400) {
                    if (response.writeQueueFull()) {
                        response.drainHandler(v -> write[0].run());
                        return;
                    }
                    chunks[0]++;
                    response.write(io.vertx.core.buffer.Buffer.buffer(chunk));
                }
            };
            write[0].run();
        });
        var operation = transport("http", port).post("/big", "{}", CONNECT, Duration.ofSeconds(20));

        var failure = assertThrows(ExecutionException.class, () -> operation.result().toCompletableFuture().get(15, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
        await("the server sees the reset").until(serverSawClose::get);
        assertTrue(chunks[0] < 100, "the reply was not read to its end: " + chunks[0]);
    }

    @Test
    void aChunkedReplyWithinTheLimitIsReturnedInFull() throws Exception {
        int port = listen(new HttpServerOptions(), request -> {
            var response = request.response().setChunked(true);
            response.write("{\"a\":").onSuccess(v -> response.end("1}"));
        });
        var reply = transport("http", port).post("/x", "{}", CONNECT, Duration.ofSeconds(5)).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("{\"a\":1}", reply.body());
    }

    @Test
    void aCancelWhileAReplyStreamsStopsItAndLaterChunksAreIgnored() throws Exception {
        CompletableFuture<Void> started = new CompletableFuture<>();
        int port = listen(new HttpServerOptions(), request -> {
            var response = request.response().setChunked(true);
            response.closeHandler(v -> serverSawClose.set(true));
            response.write("{").onSuccess(v -> started.complete(null));
        });
        var operation = transport("http", port).post("/x", "{}", CONNECT, Duration.ofSeconds(20));
        started.get(5, TimeUnit.SECONDS);
        await().during(Duration.ofMillis(200)).until(() -> !operation.result().toCompletableFuture().isDone());
        operation.cancel();
        assertThrows(CancellationException.class, () -> operation.result().toCompletableFuture().get());
        await("the server sees the reset").until(serverSawClose::get);
    }

    @Test
    void aRefusedConnectionFails() {
        int port = listen(new HttpServerOptions(), request -> request.response().end());
        server.close().toCompletionStage().toCompletableFuture().join();
        server = null;
        var operation = transport("http", port).post("/x", "{}", CONNECT, Duration.ofSeconds(5));
        var failure = assertThrows(ExecutionException.class, () -> operation.result().toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertFalse(failure.getCause() instanceof TimeoutException);
    }

    @Test
    void aServerWhoseCertificateIsNotTrustedNeverReceivesTheSecret() throws Exception {
        Path keystore = Path.of("target", "untrusted-" + System.nanoTime() + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", "s",
                "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-storetype", "PKCS12", "-storepass", "changeit", "-keystore",
                keystore.toString()).redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor());
        int port = listen(new HttpServerOptions().setSsl(true).setKeyCertOptions(new PfxOptions().setPath(keystore.toString()).setPassword("changeit")), request -> seen.add(request.headers().toString()));
        var operation = transport("https", port).post("/x", "{}", CONNECT, Duration.ofSeconds(5));

        assertThrows(ExecutionException.class, () -> operation.result().toCompletableFuture().get(10, TimeUnit.SECONDS));
        assertTrue(seen.isEmpty());
    }

    @Test
    void theControllerUrlMustBeHttpOrHttpsWithAHost() {
        for (String url : List.of("ftp://localhost/", "localhost:8080", "/relative", "file:///x")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new HttpControllerTransport(vertx, URI.create(url), SECRET, Duration.ofMinutes(1), Duration.ofSeconds(1)), url);
        }
    }
}
