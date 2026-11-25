// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** {@link RoutingTest}'s trusted proxy cases for {@code switchyard.proxy-headers=xforwarded} (R-PRX-17, R-PRX-18). */
@QuarkusTest
@TestProfile(XForwardedRoutingTest.Profile.class)
class XForwardedRoutingTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.proxy-headers", "xforwarded");
        }
    }

    private static final List<Map<String, String>> seen = new CopyOnWriteArrayList<>();
    private static Vertx vertx;
    private static HttpServer blueStub;

    @TestHTTPResource
    URL publicUrl;

    @BeforeAll
    static void startStub() throws Exception {
        vertx = Vertx.vertx();
        blueStub = vertx.createHttpServer().requestHandler(req -> {
            if (req.path().equals(RoutingTest.CAPTURE_POLL)) {
                req.response().setStatusCode(404).end();
                return;
            }
            var headers = new java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            req.headers().forEach(e -> headers.merge(e.getKey(), e.getValue(), (a, b) -> a + "," + b));
            seen.add(headers);
            req.response().end();
        }).listen(18081).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStub() throws Exception {
        blueStub.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @BeforeEach
    void clear() {
        seen.clear();
    }

    private Map<String, String> send(HttpClient http, String... headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/"));
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        assertEquals(200, http.send(builder.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        return seen.get(seen.size() - 1);
    }

    @Test
    void takesTheClientFromTheXForwardedHeadersOfATrustedPeer() throws Exception {
        var headers = send(HttpClient.newHttpClient(), "X-Forwarded-For", "192.0.2.1, 127.0.0.1", "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "idp.example.org", "Forwarded", "for=6.6.6.6");
        assertEquals("for=192.0.2.1;proto=https;host=idp.example.org", headers.get("Forwarded"));
        assertTrue(headers.keySet().stream().noneMatch(name -> name.toLowerCase().startsWith("x-forwarded-")));
    }

    @Test
    void appliesPortSslAndPrefixOfATrustedPeer() throws Exception {
        var headers = send(HttpClient.newHttpClient(), "X-Forwarded-For", "192.0.2.1", "X-Forwarded-Proto", "http", "X-Forwarded-Ssl", "on",
                "X-Forwarded-Host", "idp.example.org:8080", "X-Forwarded-Port", "8443", "X-Forwarded-Prefix", "/auth/");
        assertEquals("for=192.0.2.1;proto=https;host=\"idp.example.org:8443\"", headers.get("Forwarded"));
        assertTrue(headers.keySet().stream().noneMatch(name -> name.toLowerCase().startsWith("x-forwarded-")));
    }

    @Test
    void usesTheTrustedPeerItselfWhenItsXForwardedHeadersAreMissingOrMalformed() throws Exception {
        String own = "for=127.0.0.1;proto=http;host=\"localhost:" + publicUrl.getPort() + "\"";
        assertEquals(own, send(HttpClient.newHttpClient(), "Forwarded", "for=192.0.2.1").get("Forwarded"));
        assertEquals(own, send(HttpClient.newHttpClient(), "X-Forwarded-For", "unknown").get("Forwarded"));
    }

    @Test
    void ignoresTheXForwardedHeadersOfAnUntrustedPeer() throws Exception {
        var untrusted = HttpClient.newBuilder().localAddress(InetAddress.getByName("127.0.0.2")).build();
        var headers = send(untrusted, "X-Forwarded-For", "192.0.2.1", "X-Forwarded-Proto", "https", "X-Forwarded-Host", "evil.example");
        assertEquals("for=127.0.0.2;proto=http;host=\"localhost:" + publicUrl.getPort() + "\"", headers.get("Forwarded"));
        assertTrue(headers.keySet().stream().noneMatch(name -> name.toLowerCase().startsWith("x-forwarded-")));
    }
}
