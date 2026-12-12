// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The capture monitor against stub clusters: the adoption without a state file, the push, a late cluster and a cluster that reports another state (R-PRX-29, R-CAP-7 … R-CAP-9). */
@QuarkusTest
@TestProfile(CaptureMonitorTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CaptureMonitorTest {

    private static final int BLUE_PORT = 19093;
    private static final int GREEN_PORT = 19094;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms",
                    "switchyard.delivery.initial-backoff", "20ms",
                    "switchyard.delivery.max-backoff", "100ms");
        }
    }

    private static Vertx vertx;
    private static FakeCluster blue;
    private static FakeCluster green;

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    StateStore states;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void createStubs() {
        LOGGER.addHandler(HANDLER);
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.SLEEPING, false);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.RECORDING, true);
    }

    @AfterAll
    static void stopStubs() throws Exception {
        LOGGER.removeHandler(HANDLER);
        blue.stop();
        green.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(5)).until(condition);
    }

    @Inject
    CaptureMonitor monitor;

    private static final java.util.List<String> LINES = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(CaptureMonitor.class.getName());
    private static final java.util.logging.Handler HANDLER = new java.util.logging.Handler() {
        @Override
        public void publish(java.util.logging.LogRecord record) {
            LINES.add(record.getLevel() + " " + new java.util.logging.SimpleFormatter().formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @Test
    @Order(1)
    void pushesNothingWhileUnknownAndAdoptsRecordingFromAClusterThatAnswersLate() throws Exception {
        blue.start();
        await(() -> monitor.observed(ClusterName.BLUE).reachable());
        assertEquals(CaptureState.SLEEPING, monitor.observed(ClusterName.BLUE).report().record().state());
        // a sleeping cluster alone does not decide while the other one is silent
        Awaitility.await("no decision").during(Duration.ofMillis(300)).until(() -> states.current().capture() == null && blue.posts.isEmpty());

        green.start();
        await(() -> states.current().capture() != null);
        assertEquals(CaptureState.RECORDING, states.current().capture());
        assertEquals("adoption", states.current().changedBy());
        await(() -> blue.state == CaptureState.RECORDING);
        assertEquals(java.util.List.of(CaptureState.RECORDING), blue.posts, "the adopted state reaches the sleeping cluster");
        assertTrue(green.posts.isEmpty(), "the recording cluster is not sent anything");
        // R-PRX-52
        assertEquals(1, LINES.stream().filter(l -> l.contains("report the capture state")).count(), LINES.toString());
        assertTrue(LINES.contains("WARN The nodes of cluster BLUE report the capture state SLEEPING, but the state file of the controller says RECORDING; "
                + "the controller pushes its own state, and another controller that shares the clusters may have changed it"), LINES.toString());
    }

    @Test
    @Order(2)
    void pushesTheDesiredStateToAClusterThatReportsAnother() {
        green.state = CaptureState.SLEEPING;
        await(() -> green.state == CaptureState.RECORDING);
        assertEquals(java.util.List.of(CaptureState.RECORDING), green.posts);
    }

    @Test
    @Order(3)
    void retriesWithBackoffUntilTheClusterStoresTheState() {
        green.acceptsCapture = false;
        green.state = CaptureState.SLEEPING;
        green.posts.clear();
        await(() -> green.posts.size() >= 3);
        green.acceptsCapture = true;
        await(() -> green.state == CaptureState.RECORDING);
        int total = green.posts.size();
        Awaitility.await("no more pushes once the cluster reports the desired state").during(Duration.ofMillis(300)).until(() -> green.posts.size() == total);
    }

    @Test
    @Order(4)
    void aClusterThatStartsAfterTheChangeReceivesIt() throws Exception {
        green.stop();
        await(() -> !monitor.observed(ClusterName.GREEN).reachable());
        var response = capture("SLEEPING");
        assertEquals(202, response.statusCode(), "the stop waits for the cluster that does not answer");
        JsonNode body = mapper.readTree(response.body());
        assertEquals("SLEEPING", body.get("pending").get("target").asText());
        assertEquals("GREEN", body.get("pending").get("blockers").get(0).asText());
        assertEquals("SLEEPING", body.get("targets").get("BLUE").get("state").asText());
        assertTrue(body.get("targets").get("BLUE").get("reachable").asBoolean());
        assertFalse(body.get("targets").get("GREEN").get("reachable").asBoolean());
        assertFalse(body.get("targets").get("GREEN").has("state"), "no stale state of a cluster that stopped answering");
        assertEquals("UNAVAILABLE", body.get("targets").get("GREEN").get("outboxState").asText());
        assertEquals(CaptureState.SLEEPING, states.current().capture());
        assertEquals(CaptureState.SLEEPING, blue.state);

        green.state = CaptureState.RECORDING;
        green.posts.clear();
        green.start();
        await(() -> green.state == CaptureState.SLEEPING);
        assertEquals(java.util.List.of(CaptureState.SLEEPING), green.posts);
    }

    @Test
    @Order(5)
    void rejectsABadRequest() throws Exception {
        assertEquals(400, capture("AWAKE").statusCode());
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/capture"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"RECORDING\"}"));
        assertEquals(401, http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(CaptureState.SLEEPING, states.current().capture());
    }

    private Map<ClusterName, CaptureState> confirmed() throws Exception {
        return monitor.pushAllConfirmed().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    @Order(6)
    void aConfirmedPushAnswersOnlyAfterTheOlderQueuedRecordingPushWasApplied() throws Exception {
        await(() -> monitor.observed(ClusterName.GREEN).reachable());
        blue.posts.clear();
        int arrived = blue.postsArrived.get();
        blue.postHold = new java.util.concurrent.CompletableFuture<>();
        states.setCapture(CaptureState.RECORDING, "test");
        monitor.pushAll();
        await(() -> blue.postsArrived.get() > arrived);
        states.setCapture(CaptureState.SLEEPING, "test");

        var confirmed = monitor.pushAllConfirmed().toCompletionStage().toCompletableFuture();
        Awaitility.await("the stop push queues behind the held recording push").during(Duration.ofMillis(300)).until(() -> !confirmed.isDone());
        assertEquals(CaptureState.SLEEPING, monitor.observed(ClusterName.BLUE).report().record().state(), "the older report says SLEEPING, which is no evidence");

        blue.postHold.complete(null);
        blue.postHold = java.util.concurrent.CompletableFuture.completedFuture(null);
        Map<ClusterName, CaptureState> answers = confirmed.get(10, TimeUnit.SECONDS);

        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.BLUE));
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.GREEN));
        assertTrue(blue.posts.indexOf(CaptureState.RECORDING) < blue.posts.lastIndexOf(CaptureState.SLEEPING), blue.posts.toString());
        assertEquals(CaptureState.SLEEPING, blue.state);
    }

    @Test
    @Order(7)
    void aConfirmedPushCarriesEachClustersOwnAnswerAndLeavesOutAClusterThatDoesNotAnswer() throws Exception {
        blue.acceptsCapture = false;
        blue.state = CaptureState.RECORDING;
        states.setCapture(CaptureState.SLEEPING, "test");
        Map<ClusterName, CaptureState> answers = confirmed();
        assertEquals(CaptureState.RECORDING, answers.get(ClusterName.BLUE), "a cluster that did not store the state answers with its own");
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.GREEN));
        blue.acceptsCapture = true;

        green.stop();
        await(() -> !monitor.observed(ClusterName.GREEN).reachable());
        answers = confirmed();
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.BLUE));
        assertFalse(answers.containsKey(ClusterName.GREEN), "an unreachable cluster, whose old report says SLEEPING, is no evidence");
        green.start();
    }

    private HttpResponse<String> capture(String state) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/capture"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}"));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
