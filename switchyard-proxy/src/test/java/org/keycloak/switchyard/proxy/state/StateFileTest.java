// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.FakeDecisions;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;

/**
 * Starts the Quarkus application with the state file enabled in a directory that an earlier start left behind (R-PRX-28, R-PRX-31, R-PRX-32).
 * The profile seeds the directory with a format 2 file, as an earlier release leaves it while Switchyard sleeps and no drain runs, so the new
 * application must migrate it, keep that mode and not take {@code switchyard.initial-mode}, and commit it as the first routing decision; the test
 * then shows that a wake is persisted and a failed write answers {@code 503} (R-PRX-157).
 */
@QuarkusTest
@TestProfile(StateFileTest.Profile.class)
class StateFileTest {

    private static final int PORT = 19093;
    private static final Path DIRECTORY = Path.of("target", "state-file-test").toAbsolutePath();
    private static Vertx vertx;
    private static final FakeDecisions DECISIONS = new FakeDecisions(decision -> {
    });

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                deleteDirectory();
                // A format 2 file, as the release before this one left it: the application must migrate it
                Files.createDirectories(DIRECTORY);
                Files.writeString(DIRECTORY.resolve("switchyard-state.json"),
                        "{\"formatVersion\":2,\"mode\":\"GREEN\",\"capture\":\"SLEEPING\",\"changedAt\":\"2026-01-02T03:04:05Z\",\"changedBy\":\"cutover\","
                                + "\"running\":false,\"route\":\"proxy\",\"timeline\":{\"entries\":[],\"dropped\":0}}");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
            return Map.of(
                    "switchyard.state.enabled", "true",
                    "switchyard.state.directory", DIRECTORY.toString(),
                    "switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.green.url", "http://localhost:" + PORT,
                    "switchyard.readiness.interval", "20ms");
        }

        private static void deleteDirectory() throws java.io.IOException {
            if (Files.exists(DIRECTORY)) {
                try (var files = Files.walk(DIRECTORY)) {
                    files.sorted(Comparator.reverseOrder()).forEach(p -> {
                        p.toFile().setWritable(true);
                        p.toFile().delete();
                    });
                }
            }
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    StateStore state;

    @Inject
    ProxyMembership membership;

    @Inject
    ReadinessMonitor readiness;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startStub() throws Exception {
        vertx = Vertx.vertx();
        vertx.createHttpServer().requestHandler(r -> r.body().onSuccess(body -> {
            if (DECISIONS.handle(r, body)) {
                return;
            }
            var stored = DECISIONS.stored();
            r.response().putHeader("Content-Type", "application/json").end("{\"cluster\":\"GREEN\",\"record\":{\"state\":\""
                    + (stored == null ? "SLEEPING" : stored.captureState()) + "\",\"storedAt\":1},\"stored\":true,\"ageMillis\":5,\"refreshIntervalMillis\":60000}");
        }))
                .listen(PORT).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopStub() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @BeforeEach
    void firstDecisionCommitted() {
        await("the file's route committed").pollInterval(Duration.ofMillis(5)).until(() -> state.decisions().committed() != null);
    }

    private HttpResponse<String> capture(CaptureState capture) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/capture"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + capture + "\"}")).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Mode modeInFile() throws Exception {
        return Mode.valueOf(new ObjectMapper().readTree(DIRECTORY.resolve("switchyard-state.json").toFile()).get("mode").asText());
    }

    // D-199, D-312
    @Test
    void keepsRunningTrueInTheStateFileWhileTheProxyRuns() throws Exception {
        var json = new ObjectMapper().readTree(DIRECTORY.resolve("switchyard-state.json").toFile());
        assertTrue(json.path("running").asBoolean());
        assertEquals(4, json.path("formatVersion").asInt(), "the format 2 file is migrated at the start and holds the first routing decision");
    }

    @Test
    void keepsTheModeOfTheEarlierStartCommitsItAndPersistsAWake() throws Exception {
        assertEquals(Mode.GREEN, state.current().mode());
        await("the file's route committed on GREEN").pollInterval(Duration.ofMillis(5)).until(() -> DECISIONS.stored() != null);
        assertEquals(ClusterName.GREEN, DECISIONS.stored().destination());
        assertEquals(CaptureState.SLEEPING, DECISIONS.stored().captureState());
        await("green to be ready").pollInterval(Duration.ofMillis(5)).until(() -> readiness.isReady(ClusterName.GREEN));

        assumeTrue(DIRECTORY.toFile().setWritable(false) && !Files.isWritable(DIRECTORY));
        try {
            HttpResponse<String> response = capture(CaptureState.RECORDING);
            Refusals.assertRefusal(response, 503, StatusCode.STATE_FILE_NOT_WRITABLE, "switchyard-state.json", "make the state directory writable");
        } finally {
            DIRECTORY.toFile().setWritable(true);
        }
        assertEquals(CaptureState.SLEEPING, state.current().capture());

        assertEquals(200, capture(CaptureState.RECORDING).statusCode());
        assertEquals(CaptureState.RECORDING, DECISIONS.stored().captureState());
        assertEquals("RECORDING", new ObjectMapper().readTree(DIRECTORY.resolve("switchyard-state.json").toFile()).get("capture").asText());
        assertEquals(Mode.GREEN, modeInFile());
    }

    // D-312
    @Test
    void startsWithEmptyControllerStateAndPersistsChangesToItBeforeItActs() {
        var mapper = new ObjectMapper();
        membership.serialized(() -> {
            var empty = state.current().controller();
            assertTrue(empty.members().isEmpty());
            assertNull(empty.pendingCapture());

            var member = new ControllerState.Member("pod-1", "incarnation-1", 1, ControllerState.MemberState.ACTIVE, java.util.List.of());
            var next = new ControllerState(empty.desiredVersion(), null, null, 1, 0, Map.of("pod-1", member));
            assertTrue(state.compareAndSetController(empty, next));
            try {
                assertEquals(next, state.current().controller());
                assertEquals(4, assertDoesNotThrow(() -> mapper.readTree(DIRECTORY.resolve("switchyard-state.json").toFile())).get("formatVersion").asInt());
                assertEquals(next, assertDoesNotThrow(() -> FileStateStore.open(DIRECTORY, Mode.BLUE, Clock.systemUTC())).current().controller());
            } finally {
                assertTrue(state.compareAndSetController(next, empty), "the test member must not delay other tests");
            }
            return null;
        });
    }

    // R-PRX-126
    @Test
    void aFenceThatCannotBePersistedAnswers503AndLeavesTheMemberActive() throws Exception {
        long counter = membership.issueCounter("fence-pod", "a", 0).value();
        assertTrue(membership.register("fence-pod", "a", counter).ok());
        String body = "{\"instanceId\":\"fence-pod\",\"incarnationId\":\"a\",\"registrationCounter\":" + counter + ",\"externallyFenced\":true}";
        java.util.function.Supplier<HttpResponse<String>> fence = () -> {
            try {
                return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/proxies/fence"))
                        .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        assumeTrue(DIRECTORY.toFile().setWritable(false) && !Files.isWritable(DIRECTORY));
        try {
            Refusals.assertRefusal(fence.get(), 503, StatusCode.STATE_FILE_NOT_WRITABLE, "switchyard-state.json", "make the state directory writable");
        } finally {
            DIRECTORY.toFile().setWritable(true);
        }
        assertEquals(ControllerState.MemberState.ACTIVE, state.current().controller().members().get("fence-pod").state());

        assertEquals(200, fence.get().statusCode());
        assertEquals(ControllerState.MemberState.FENCED, state.current().controller().members().get("fence-pod").state());
        assertEquals(ControllerState.MemberState.FENCED,
                FileStateStore.open(DIRECTORY, Mode.BLUE, Clock.systemUTC()).current().controller().members().get("fence-pod").state());
    }

    // R-STA-17
    @Test
    void clearingTheTimelineStartsANewOneWithTheCallerAndSurvivesARestart() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/timeline/clear"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = new ObjectMapper().readTree(response.body());
        assertEquals(1, body.get("entries").size());
        assertEquals("CLEARED", body.get("entries").get(0).get("kind").asText());
        assertTrue(body.get("entries").get(0).get("by").asText().contains("127.0.0.1") || body.get("entries").get(0).get("by").asText().contains(":1"));
        assertEquals(0, body.get("dropped").asInt());

        var unauthenticated = http.send(HttpRequest.newBuilder(request.uri()).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthenticated.statusCode());

        var reopened = FileStateStore.open(DIRECTORY, Mode.BLUE, Clock.systemUTC()).current().timeline();
        assertEquals(Timeline.Kind.CLEARED, reopened.entries().get(0).kind());

        var status = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").GET().build(), HttpResponse.BodyHandlers.ofString());
        var timeline = new ObjectMapper().readTree(status.body()).get("timeline");
        assertEquals("CLEARED", timeline.get("entries").get(0).get("kind").asText());
        assertTrue(timeline.get("entries").get(0).get("at").isTextual());
    }
}
