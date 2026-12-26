// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;

/** The controller passes a source's release to the other cluster's extension and stores nothing, and answers only after that cluster acknowledged it (R-PRX-165). */
@QuarkusTest
@TestProfile(ReleaseRouteTest.Profile.class)
class ReleaseRouteTest {

    private static final int BLUE_PORT = 19101;
    private static final int GREEN_PORT = 19102;
    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";
    private static final String RELEASE = "{\"source\":\"BLUE\",\"realm\":\"my realm\",\"recordingEpoch\":\"e1\",\"obligationIds\":[\"o1\",\"o2\"]}";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT);
        }
    }

    private static final List<String> RECEIVED = new CopyOnWriteArrayList<>();
    private static volatile int answer;
    private static Vertx vertx;

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        for (int port : new int[] {BLUE_PORT, GREEN_PORT}) {
            vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
                if (request.path().endsWith("/releases")) {
                    RECEIVED.add(port + " " + request.method() + " " + request.uri() + " " + request.getHeader("Authorization") + " " + body);
                    request.response().setStatusCode(answer).end();
                } else {
                    request.response().setStatusCode(503).end();
                }
            })).listen(port).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    SwitchyardEventStore store;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void reset() {
        RECEIVED.clear();
        answer = 204;
    }

    private HttpResponse<String> release(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/releases")).POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void passesTheReleaseToTheOtherClusterWithTheSecretAndAnswersAfterItsAcknowledgement() throws Exception {
        var response = release(RELEASE, SECRET);

        assertEquals(204, response.statusCode());
        assertEquals(proxyVersion, response.headers().firstValue("Switchyard-Version").orElse(null));
        assertEquals(1, RECEIVED.size(), "only the other cluster");
        String received = RECEIVED.getFirst();
        assertTrue(received.startsWith(GREEN_PORT + " POST /realms/my%20realm/switchyard/releases " + SECRET + " "), received);
        assertTrue(received.contains("\"obligationIds\":[\"o1\",\"o2\"]"), received);
        assertEquals(0, store.stats(ClusterName.GREEN).pending() + store.stats(ClusterName.BLUE).pending(), "nothing is stored");
    }

    @Test
    void answersAnErrorWhileTheOtherClusterDoesNotAcknowledge() throws Exception {
        answer = 503;

        assertEquals(502, release(RELEASE, SECRET).statusCode());

        answer = 400;
        assertEquals(502, release(RELEASE, SECRET).statusCode(), "the source's retry is its own decision, whatever the extension answered");
    }

    @Test
    void refusesWithoutTheSecretAndRejectsWhatIsNoRelease() throws Exception {
        assertEquals(401, release(RELEASE, null).statusCode());
        assertEquals(400, release("not json", SECRET).statusCode());
        assertEquals(400, release("{\"realm\":\"r\",\"recordingEpoch\":\"e1\",\"obligationIds\":[\"o1\"]}", SECRET).statusCode(), "no source");
        assertEquals(400, release("{\"source\":\"BLUE\",\"realm\":\"r\",\"recordingEpoch\":\"e1\",\"obligationIds\":[]}", SECRET).statusCode(), "nothing released");
        assertEquals(400, release("{\"source\":\"BLUE\",\"realm\":\"r\",\"recordingEpoch\":\"e1\",\"obligationIds\":[\"\"]}", SECRET).statusCode());

        assertTrue(RECEIVED.isEmpty(), "a bad release reaches no cluster");
    }
}
