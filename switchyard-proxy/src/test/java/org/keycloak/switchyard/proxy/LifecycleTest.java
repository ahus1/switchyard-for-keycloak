// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.quarkus.smallrye.health.runtime.ShutdownReadinessListener;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The health endpoints and the start of a shutdown (R-PRX-49, R-PRX-50).
 * The test triggers the pre-shutdown phase that Quarkus runs first during the shutdown delay; it has its own application, because readiness stays down afterwards.
 */
@QuarkusTest
@TestProfile(LifecycleTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LifecycleTest {

    private static final int BLUE_PORT = 19291;
    private static final int GREEN_PORT = 19292;

    public static class Profile extends ProxyRoleProfile {
        @Override
        protected Map<String, String> options() {
            return Map.of(
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT);
        }
    }

    private static Vertx vertx;
    private static HttpServer blue;
    private static final CountDownLatch REQUEST_ARRIVED = new CountDownLatch(1);
    private static final CountDownLatch RELEASE = new CountDownLatch(1);

    @TestHTTPResource
    URL publicUrl;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        blue = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals("/realms/master/switchyard/capture")) {
                request.response().setStatusCode(503).end();
                return;
            }
            REQUEST_ARRIVED.countDown();
            vertx.executeBlocking(() -> RELEASE.await(10, TimeUnit.SECONDS))
                    .onComplete(v -> request.response().setStatusCode(200).end("slow"));
        }).listen(BLUE_PORT).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStubs() throws Exception {
        RELEASE.countDown();
        blue.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> management(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @Order(1)
    void healthEndpointsAnswerWithoutTheSecretAndEvenWhileTheClustersAreDown() throws Exception {
        for (String path : new String[] {"/q/health/live", "/q/health/ready", "/q/health/started"}) {
            var response = management(path);
            assertEquals(200, response.statusCode(), path);
            assertTrue(response.body().contains("\"UP\""), response.body());
            assertFalse(response.body().contains("localhost:" + BLUE_PORT), response.body());
            assertFalse(response.body().contains("test-secret"), response.body());
        }
        assertEquals(404, management("/q/switchyard/status").statusCode(), "the proxy role serves no control function");
        var fence = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/proxies/fence"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, fence.statusCode(), "the proxy role does not serve the operator's fence");
    }

    @Test
    @Order(2)
    void readinessIsDownDuringTheDelayWhileARequestInFlightFinishes() throws Exception {
        CompletableFuture<HttpResponse<String>> inFlight = http.sendAsync(
                HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/realms/master/slow")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(REQUEST_ARRIVED.await(5, TimeUnit.SECONDS));

        new ShutdownReadinessListener().preShutdown(() -> { });

        var ready = management("/q/health/ready");
        assertEquals(503, ready.statusCode());
        assertEquals(200, management("/q/health/live").statusCode());
        assertFalse(inFlight.isDone());

        RELEASE.countDown();
        var response = inFlight.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("slow", response.body());
    }
}
