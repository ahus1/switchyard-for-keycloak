// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The {@code X-Forwarded-*} headers that the proxy sends to a cluster (R-PRX-61, R-PRX-62); {@link RoutingTest} covers {@code Forwarded}. */
@QuarkusTest
@TestProfile(ForwardedHeadersTest.Xforwarded.class)
class ForwardedHeadersTest {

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

    private static HttpClient untrusted() throws Exception {
        return HttpClient.newBuilder().localAddress(InetAddress.getByName("127.0.0.2")).build();
    }

    @Test
    void replacesTheHeadersOfAnUntrustedPeerWithItsOwn() throws Exception {
        var headers = send(untrusted(), "Forwarded", "for=6.6.6.6;proto=https;host=evil.example", "X-Forwarded-For", "6.6.6.6",
                "X-Forwarded-Proto", "https", "X-Forwarded-Host", "evil.example", "X-Forwarded-Prefix", "/evil", "X-Forwarded-Port", "1",
                "X-Forwarded-Ssl", "on");
        assertEquals("127.0.0.2", headers.get("X-Forwarded-For"));
        assertEquals("http", headers.get("X-Forwarded-Proto"));
        assertEquals("localhost:" + publicUrl.getPort(), headers.get("X-Forwarded-Host"));
        assertNull(headers.get("X-Forwarded-Prefix"));
        assertNull(headers.get("X-Forwarded-Port"));
        assertNull(headers.get("X-Forwarded-Ssl"));
        assertNull(headers.get("Forwarded"));
    }

    @Test
    void sendsAnIpv6ClientBareAndTheTrustedProxysProtocolHostAndPrefix() throws Exception {
        var headers = send(HttpClient.newHttpClient(), "X-Forwarded-For", "[2001:db8::1]:4711", "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "idp.example.org:8443", "X-Forwarded-Prefix", "/auth");
        assertEquals("2001:db8::1", headers.get("X-Forwarded-For"));
        assertEquals("https", headers.get("X-Forwarded-Proto"));
        assertEquals("idp.example.org:8443", headers.get("X-Forwarded-Host"));
        assertEquals("/auth", headers.get("X-Forwarded-Prefix"));
    }

    @Test
    void fallsBackToTheConnectionsProtocolAndHostWithoutAPrefix() throws Exception {
        var headers = send(HttpClient.newHttpClient(), "X-Forwarded-For", "192.0.2.1");
        assertEquals("192.0.2.1", headers.get("X-Forwarded-For"));
        assertEquals("http", headers.get("X-Forwarded-Proto"));
        assertEquals("localhost:" + publicUrl.getPort(), headers.get("X-Forwarded-Host"));
        assertNull(headers.get("X-Forwarded-Prefix"));
    }

    public static class Xforwarded implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.proxy-headers", "xforwarded");
        }
    }
}
