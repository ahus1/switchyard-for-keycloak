// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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
import org.junit.jupiter.api.Test;

/** R-PRX-48 for public traffic: the proxy replaces a connection to a cluster once its maximum lifetime ended. */
@QuarkusTest
@TestProfile(ConnectionLifetimeTest.ShortLifetime.class)
class ConnectionLifetimeTest {

    public static class ShortLifetime implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.connection.max-lifetime", "300ms");
        }
    }

    private static final List<Integer> clientPorts = new CopyOnWriteArrayList<>();
    private static Vertx vertx;
    private static HttpServer blueStub;

    @TestHTTPResource
    URL publicUrl;

    @BeforeAll
    static void startStub() throws Exception {
        vertx = Vertx.vertx();
        blueStub = vertx.createHttpServer().requestHandler(req -> {
            if (req.path().equals("/ping")) {
                clientPorts.add(req.connection().remoteAddress().port());
            }
            req.response().end("ok");
        }).listen(18081).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStub() throws Exception {
        blueStub.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        vertx.close().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private void ping() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + publicUrl.getPort() + "/ping")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
    }

    @Test
    void replacesAConnectionOnceItsMaximumLifetimeEnded() throws Exception {
        ping();
        ping();
        assertEquals(2, clientPorts.size());
        assertEquals(clientPorts.get(0), clientPorts.get(1), "quick requests reuse a connection");

        Thread.sleep(700);
        ping();
        assertEquals(3, clientPorts.size());
        assertNotEquals(clientPorts.get(1), clientPorts.get(2), "a connection past its lifetime is replaced");
    }
}
