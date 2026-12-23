// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.common.ClusterName.GREEN;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.common.CutTaken;
import org.keycloak.switchyard.proxy.common.ConfigTest;

class CutClientTest {

    private static final String SECRET = "s3cret-s3cret-s3cret-s3cret-s3cret";
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private static Vertx vertx;

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile Object body;
    private HttpServer server;
    private CutClient client;

    @BeforeAll
    static void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterAll
    static void stopVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void setUp() throws Exception {
        server = vertx.createHttpServer().requestHandler(request -> {
            calls.add(request.method() + " " + request.uri() + " " + request.getHeader("Authorization"));
            try {
                request.response().setStatusCode(status).end(body == null ? "" : MAPPER.writeValueAsString(body));
            } catch (Exception e) {
                request.response().setStatusCode(500).end();
            }
        }).listen(0).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        Map<String, String> properties = new HashMap<>(ConfigTest.REQUIRED);
        properties.put("switchyard.secret", SECRET);
        properties.put("switchyard.clusters.green.url", "http://localhost:" + server.actualPort() + "/");
        client = new CutClient(vertx, ConfigTest.map(properties), MAPPER, Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() throws Exception {
        client.close();
        server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static <T> T join(java.util.concurrent.CompletionStage<T> stage) {
        return stage.toCompletableFuture().join();
    }

    @Test
    void takesPagesAndClosesACutThroughTheSourcesRoutes() {
        body = new CutTaken("c-1", 3L, null, null);
        assertEquals("c-1", join(client.take(GREEN, "e 1", 100L)).cutId());

        body = new CutTaken(null, 101L, null, CutTaken.Refusal.BACKLOG);
        status = 409;
        CutTaken refused = join(client.take(GREEN, "e1", null));
        assertFalse(refused.taken());
        assertEquals(101L, refused.members());

        status = 200;
        body = new CutPage(true, List.of(), "g-1");
        assertEquals("g-1", join(client.page(GREEN, "c-1", "q-1", null)).next());
        join(client.page(GREEN, "c-1", "q-1", "g-1"));

        status = 204;
        body = null;
        join(client.close(GREEN, "c-1", true));
        join(client.close(GREEN, "c-1", false));

        String bearer = " Bearer " + SECRET;
        assertEquals(List.of("POST /realms/master/switchyard/cut?epoch=e%201&maxBacklog=100" + bearer, "POST /realms/master/switchyard/cut?epoch=e1" + bearer,
                "GET /realms/master/switchyard/cut/c-1?incarnation=q-1" + bearer, "GET /realms/master/switchyard/cut/c-1?incarnation=q-1&after=g-1" + bearer,
                "POST /realms/master/switchyard/cut/c-1?outcome=complete" + bearer, "POST /realms/master/switchyard/cut/c-1?outcome=invalidate" + bearer),
                calls);
    }

    @Test
    void anUnreadableOutboxOrAClosedCutFailsTheCall() {
        status = 503;
        CompletionException take = assertThrows(CompletionException.class, () -> join(client.take(GREEN, "e1", 100L)));
        assertTrue(take.getCause().getMessage().contains("503"));
        assertThrows(CompletionException.class, () -> join(client.page(GREEN, "c-1", "q-1", null)));
        status = 409;
        assertThrows(CompletionException.class, () -> join(client.close(GREEN, "c-1", true)));
    }
}
