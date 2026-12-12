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
import java.util.concurrent.TimeUnit;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The proxy's identification page on its management listener (R-STA-39). */
@QuarkusTest
@TestProfile(ProxyIdentificationPageTest.Profile.class)
class ProxyIdentificationPageTest {

    private static final int BLUE_PORT = 19293;
    private static final int GREEN_PORT = 19294;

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

    @TestHTTPResource
    URL publicUrl;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startStub() throws Exception {
        vertx = Vertx.vertx();
        blue = vertx.createHttpServer().requestHandler(request -> request.response().setStatusCode(200).end("from the cluster"))
                .listen(BLUE_PORT).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStub() throws Exception {
        blue.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theManagementRootIdentifiesTheProxyWithoutAVersionStateOrControl() throws Exception {
        var response = get(managementPort, "/");

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(response.body().contains("Switchyard proxy"), response.body());
        assertFalse(response.body().matches("(?s).*\\d+\\.\\d+.*"), "no version: " + response.body());
        assertFalse(response.body().contains("<script") || response.body().contains("<form") || response.body().contains("<a ") || response.body().contains("Keycloak"), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null));
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElse(null));
        String csp = response.headers().firstValue("Content-Security-Policy").orElse("");
        assertTrue(csp.contains("script-src 'none'") && csp.contains("frame-ancestors 'none'"), csp);
    }

    @Test
    void theRootNeedsNoSecretAndIgnoresCredentials() throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/")).header("Authorization", "Bearer wrong").build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "the page needs no secret and ignores credentials");
    }

    @Test
    void theOtherManagementEndpointsRemainAndThePublicListenerStillRoutesItsRoot() throws Exception {
        assertEquals(200, get(managementPort, "/q/health/ready").statusCode());
        assertEquals(200, get(managementPort, "/q/metrics").statusCode());
        assertEquals(404, get(managementPort, "/q/switchyard/status").statusCode());

        var publicRoot = get(publicUrl.getPort(), "/");
        assertEquals("from the cluster", publicRoot.body());
    }
}
