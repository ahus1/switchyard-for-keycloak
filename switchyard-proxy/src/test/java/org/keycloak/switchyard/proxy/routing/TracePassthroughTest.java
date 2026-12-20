// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.ProxyRoleProfile;

@QuarkusTest
@TestProfile(TracePassthroughTest.Profile.class)
class TracePassthroughTest {

    public static class Profile extends ProxyRoleProfile {
        @Override
        protected Map<String, String> options() {
            return Map.of("quarkus.otel.sdk.disabled", "false", "quarkus.otel.instrument.vertx-http", "false",
                    "quarkus.otel.metrics.exporter", "none");
        }
    }

    private static Vertx vertx;
    private static HttpServer blue;
    private static final AtomicReference<List<String>> parents = new AtomicReference<>();
    private static final AtomicReference<List<String>> states = new AtomicReference<>();
    private static final AtomicReference<List<String>> baggage = new AtomicReference<>();

    @TestHTTPResource
    URL publicUrl;

    @BeforeAll
    static void start() throws Exception {
        vertx = Vertx.vertx();
        blue = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals(RoutingTest.CAPTURE_POLL)) {
                request.response().setStatusCode(404).end();
                return;
            }
            parents.set(request.headers().getAll("traceparent"));
            states.set(request.headers().getAll("tracestate"));
            baggage.set(request.headers().getAll("baggage"));
            request.response().end();
        }).listen(18081).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stop() throws Exception {
        blue.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @Test
    void preservesHeadersWhenHttpInstrumentationIsDisabled() throws Exception {
        String parent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/tracing-test"))
                .header("traceparent", parent).header("tracestate", "vendor=value").header("baggage", "key=value").GET().build();
        assertEquals(200, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(List.of(parent), parents.get());
        assertEquals(List.of("vendor=value"), states.get());
        assertEquals(List.of("key=value"), baggage.get());
    }
}
