// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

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
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.RoutingDecision;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.FakeDecisions;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * The routing decisions against stub clusters: recovery without a state file waits for a cluster that answers late, adopts the highest generation and
 * sends a conditional sleep to a cluster that still records an ended epoch; a wake commits on the serving cluster only; an unknown outcome publishes
 * nothing; and a pass leaves out a cluster that does not answer (R-PRX-29, R-PRX-157, R-PRX-158, R-CAP-8, R-CAP-25, R-CAP-32).
 */
@QuarkusTest
@TestProfile(RoutingDecisionsTest.Profile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RoutingDecisionsTest {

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
    RoutingDecisions decisions;

    @Inject
    CutoverRun cutoverRun;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void createStubs() {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.RECORDING, true);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.SLEEPING, true);
        // BLUE still records the epoch of generation 1, which GREEN's generation 2 ended while BLUE could not be reached
        green.decisions.store(new RoutingDecision(2, ClusterName.BLUE, CaptureState.SLEEPING, CaptureRoute.PROXY, null, null, null, null, null));
    }

    @AfterAll
    static void stopStubs() throws Exception {
        blue.stop();
        green.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void await(Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(5)).until(condition);
    }

    @Test
    @Order(1)
    void waitsForTheOriginalSourceThenAdoptsTheHighestGenerationAndEndsTheOlderEpoch() throws Exception {
        green.start();
        Awaitility.await("the peer alone does not establish a sleeping route toward BLUE").during(Duration.ofMillis(300))
                .until(() -> !decisions.established() && green.decisions.posts.isEmpty());

        blue.start();
        await(decisions::established);
        assertEquals(2, decisions.committed().generation());
        assertEquals(CaptureState.SLEEPING, states.current().capture());
        await(() -> blue.decisions.stored().generation() == 2);
        RoutingDecision sleep = blue.decisions.posts.get(0);
        assertEquals(FakeDecisions.EPOCH, sleep.endedEpoch(), "a conditional sleep for the epoch that BLUE still records");
        assertEquals(CaptureState.SLEEPING, blue.decisions.stored().captureState());
        assertTrue(green.decisions.posts.isEmpty(), "the cluster that holds the decision is sent nothing");
    }

    @Test
    @Order(2)
    void aWakeCommitsRecordingOnTheServingClusterAndLeavesTheStandbySleeping() throws Exception {
        capture("RECORDING");
        await(() -> blue.decisions.stored().captureState() == CaptureState.RECORDING);
        RoutingDecision recording = blue.decisions.stored();
        assertEquals(3, recording.generation());
        assertTrue(recording.recordingEpoch() != null, "a fresh epoch");
        await(() -> states.current().capture() == CaptureState.RECORDING);
        assertTrue(green.decisions.posts.isEmpty(), "the standby inherits the epoch through the clone, not from the controller (R-CAP-25, R-CAP-27)");
        assertEquals(CaptureState.SLEEPING, green.decisions.stored().captureState());
        assertEquals(recording.recordingEpoch(), decisions.establishedEpoch());
    }

    @Test
    @Order(3)
    void anUnknownOutcomePublishesNothingUntilTheSiteAnswers() throws Exception {
        blue.acceptsCapture = false;
        var stop = CompletableFuture.supplyAsync(() -> {
            try {
                return capture("SLEEPING");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        int posts = blue.decisions.posts.size();
        await(() -> blue.decisions.posts.size() > posts);
        Awaitility.await("nothing published while the outcome is unknown").during(Duration.ofMillis(300))
                .until(() -> states.current().capture() == CaptureState.RECORDING && blue.decisions.stored().captureState() == CaptureState.RECORDING);

        blue.acceptsCapture = true;
        await(() -> blue.decisions.stored().captureState() == CaptureState.SLEEPING);
        await(() -> states.current().capture() == CaptureState.SLEEPING);
        stop.get(10, TimeUnit.SECONDS);
    }

    @Test
    @Order(4)
    void aPassCarriesEachClustersOwnStateAndLeavesOutAClusterThatDoesNotAnswer() throws Exception {
        Map<ClusterName, CaptureState> answers = decisions.pass().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.BLUE));
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.GREEN));

        green.stop();
        answers = decisions.pass().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.BLUE));
        assertFalse(answers.containsKey(ClusterName.GREEN), "a cluster that does not answer is no evidence");
        green.start();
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

    private HttpResponse<String> capture(String state) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/capture"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .POST(HttpRequest.BodyPublishers.ofString("{\"state\":\"" + state + "\"}"));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // the clone barrier waits for the active source's database only in the periodic pass, never in a pass that runs under the state lock (R-CAP-26)
    @Test
    @Order(6)
    void onlyThePeriodicPassMayWaitForTheObserver() {
        Thread caller = Thread.currentThread();
        var periodic = new ConcurrentLinkedQueue<Boolean>();
        var inline = new ConcurrentLinkedQueue<Boolean>();
        decisions.observeReads((reads, regular) -> (Thread.currentThread() == caller ? inline : periodic).add(regular));
        await(() -> !periodic.isEmpty());
        assertTrue(periodic.stream().allMatch(Boolean.TRUE::equals), periodic.toString());

        synchronized (cutoverRun.stateChange()) {
            decisions.passNow();
        }
        assertEquals(List.of(Boolean.FALSE), List.copyOf(inline), "the pass that a change runs inline");
    }
    // the capture barrier pushes under the membership lock, which the status takes too: its pass never waits for the clusters in the calling thread
    @Test
    @Order(7)
    void aQueuedPassDoesNotRunInTheCallingThreadUnderTheStateLock() throws Exception {
        CompletableFuture<Map<ClusterName, CaptureState>> queued;
        synchronized (cutoverRun.stateChange()) {
            queued = decisions.passQueued().toCompletableFuture();
            assertFalse(queued.isDone(), "the pass waits for the state lock in the routing executor");
        }
        assertEquals(CaptureState.SLEEPING, queued.get(10, TimeUnit.SECONDS).get(ClusterName.BLUE));
    }

    // a cluster that does not answer holds a pass's read for the readiness timeout of 2 s, so the pass reads outside the state lock, which requests take too
    @Test
    @Order(8)
    void aClusterThatDoesNotAnswerDoesNotHoldTheStateLock() throws Exception {
        green.hold = new CompletableFuture<>();
        try {
            CompletableFuture<Map<ClusterName, CaptureState>> held = decisions.passQueued().toCompletableFuture();
            long longest = 0;
            for (long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500); System.nanoTime() < end;) {
                long start = System.nanoTime();
                synchronized (cutoverRun.stateChange()) {
                    longest = Math.max(longest, System.nanoTime() - start);
                }
                Thread.sleep(20);
            }
            assertTrue(longest < TimeUnit.MILLISECONDS.toNanos(500), "the state lock was held for " + TimeUnit.NANOSECONDS.toMillis(longest) + " ms");
            Map<ClusterName, CaptureState> answers = held.get(10, TimeUnit.SECONDS);
            assertEquals(CaptureState.SLEEPING, answers.get(ClusterName.BLUE));
            assertFalse(answers.containsKey(ClusterName.GREEN), "a cluster that does not answer is no evidence");
        } finally {
            green.hold.complete(null);
            green.hold = CompletableFuture.completedFuture(null);
        }
    }
}
