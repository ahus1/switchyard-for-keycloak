// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The hand-over to the proxy route in the entry step of a cutover and the return to the chosen route in the closing step (R-PRX-111, R-PRX-112). */
@QuarkusTest
@TestProfile(CutoverRunTest.Profile.class)
class CutoverRunTest {

    private static final int BLUE_PORT = 19131;
    private static final int GREEN_PORT = 19132;
    private static final String EMPTY = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
    private static final AtomicLong SENT_AT = new AtomicLong(System.currentTimeMillis());

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.initial-mode", "BLUE",
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static Vertx vertx;
    private static FakeCluster blue;
    private static FakeCluster green;

    @BeforeAll
    static void startClusters() throws Exception {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.RECORDING, true);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.RECORDING, true);
        blue.start();
        green.start();
    }

    @AfterAll
    static void stopClusters() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.application.version")
    String proxyVersion;

    @Inject
    StateStore modes;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    NodeReports nodeReports;

    @Inject
    CutoverRun cutoverRun;

    @Inject
    CaptureMonitor captures;

    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void reset() throws Exception {
        cutoverRun.entryLimit(CutoverRun.ENTRY_LIMIT);
        Mode mode = modes.current().mode();
        if (mode != Mode.BLUE) {
            modes.compareAndSet(mode, Mode.BLUE, "test", "test", cutoverRun.counters());
        }
        modes.setRoute(CaptureRoute.PROXY);
        for (FakeCluster cluster : List.of(blue, green)) {
            cluster.route = "proxy";
            cluster.outbox = EMPTY;
            cluster.routePosts.clear();
        }
        nodes(CaptureRoute.PROXY);
    }

    private HttpRequest.Builder request(String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/" + path))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private CompletableFuture<HttpResponse<String>> cutover(String drain) {
        return http.sendAsync(request("cutover", "{\"mode\":\"GREEN\",\"drain\":\"" + drain + "\"}").build(), HttpResponse.BodyHandlers.ofString());
    }

    private void nodes(CaptureRoute route) {
        for (ClusterName cluster : ClusterName.values()) {
            String node = cluster.name().toLowerCase(java.util.Locale.ROOT) + "-1";
            nodeReports.put(new NodeReport(cluster, node, CaptureState.RECORDING, route, true, true, 1L, 3_600_000L, "run-kc-" + cluster,
                    new NodeReport.View("v1", List.of(node)), List.of(),
                    new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of(), 5_000L), SENT_AT.incrementAndGet()));
        }
        await("both clusters ready").until(() -> readiness.isReady(ClusterName.BLUE) && readiness.isReady(ClusterName.GREEN));
    }

    private void chooseDirect() throws Exception {
        nodes(CaptureRoute.PROXY);
        var waiting = http.sendAsync(request("route", "{\"route\":\"direct\"}").build(), HttpResponse.BodyHandlers.ofString());
        await("both clusters told direct").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
        nodes(CaptureRoute.DIRECT);
        var response = waiting.get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void theEntryStepWritesProxyAndWaitsForTheNodesBeforeTheDrainStarts() throws Exception {
        blue.outbox = EMPTY;
        green.outbox = EMPTY;
        chooseDirect();

        var response = cutover("1h");
        await("proxy written to both capture records").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
        await("the nodes still report direct").during(Duration.ofMillis(300)).until(() -> !response.isDone() && modes.current().mode() == Mode.BLUE);
        assertEquals(CaptureRoute.DIRECT, modes.current().route());

        nodes(CaptureRoute.PROXY);
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode(), response.get().body());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        assertEquals("proxy", blue.route);
        assertEquals("proxy", green.route);
        assertEquals(CaptureRoute.DIRECT, modes.current().route());
    }

    @Test
    void anOlderDirectWriteInFlightCannotApplyAfterTheProxyWrite() throws Exception {
        chooseDirect();
        blue.routePosts.clear();
        var release = new CompletableFuture<Void>();
        blue.postHold = release;
        int arrived = blue.postsArrived.get();
        captures.pushAll();
        await("the older direct write reaches BLUE").until(() -> blue.postsArrived.get() > arrived);
        blue.postHold = CompletableFuture.completedFuture(null);

        var response = cutover("1h");
        await("the proxy write waits for the older one").during(Duration.ofMillis(500))
                .until(() -> blue.postsArrived.get() == arrived + 1 && !response.isDone());
        release.complete(null);
        await("proxy written after the older direct write").until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));

        nodes(CaptureRoute.PROXY);
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
        await("direct does not return during the drain").during(Duration.ofMillis(300)).until(() -> blue.route.equals("proxy") && green.route.equals("proxy"));
        assertEquals("proxy", blue.routePosts.get(blue.routePosts.size() - 1));
    }

    @Test
    void theEntryStepWaitsForTheOutboxesToEmpty() throws Exception {
        chooseDirect();
        blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":0,\"oldestCreatedAt\":1}";
        nodes(CaptureRoute.PROXY);

        var response = cutover("1h");
        await("the outbox of BLUE has entries").during(Duration.ofMillis(300)).until(() -> !response.isDone() && modes.current().mode() == Mode.BLUE);

        blue.outbox = EMPTY;
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
    }

    @Test
    void refusesWithTheNodesItWaitedForWhenTheBoundExpires() throws Exception {
        chooseDirect();
        cutoverRun.entryLimit(Duration.ofMillis(400));

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.ROUTE_NOT_PROXY, "node blue-1 of cluster BLUE still reports the route direct", "route proxy");
        assertTrue(response.body().contains("node green-1 of cluster GREEN"), response.body());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertEquals(CaptureRoute.DIRECT, modes.current().route());
        await("the chosen route restored").until(() -> blue.route.equals("direct") && green.route.equals("direct"));
    }

    @Test
    void refusesWithTheOutboxEntriesItWaitedForWhenTheBoundExpires() throws Exception {
        chooseDirect();
        nodes(CaptureRoute.PROXY);
        green.outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}";
        cutoverRun.entryLimit(Duration.ofMillis(400));

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.OUTBOX_NOT_EMPTY, "the outbox of cluster GREEN has 0 pending entries and 1 dead letter", "dead letters");
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    @Test
    void theClosingStepDoesNotWaitForTheOutboxAndRestoresTheChosenRoute() throws Exception {
        chooseDirect();
        var started = cutover("1s");
        nodes(CaptureRoute.PROXY);
        assertEquals(200, started.get(10, TimeUnit.SECONDS).statusCode());
        green.outbox = ",\"outbox\":{\"pending\":0,\"deadLetters\":1,\"oldestCreatedAt\":1}";
        blue.outbox = ",\"outbox\":{\"pending\":1,\"deadLetters\":0,\"oldestCreatedAt\":1}";

        await("the cutover finished").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
        await("the chosen route restored").atMost(Duration.ofSeconds(10)).until(() -> blue.route.equals("direct") && green.route.equals("direct"));
    }

    @Test
    void aCutoverWithTheProxyRouteNeverWritesTheRoute() throws Exception {
        nodes(CaptureRoute.PROXY);
        var response = cutover("0s").get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
        await("the cutover finished").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
        assertFalse(blue.routePosts.contains("direct") || green.routePosts.contains("direct"));
    }

    private static ProxySnapshot applied(long version, Mode mode) {
        return new ProxySnapshot(version, "test", mode, false, CaptureState.RECORDING, false, null, null, false, null);
    }

    private static LocalAdmission.Router byVersion() {
        return (snapshot, closing) -> snapshot.version() % 2 == 0 ? ClusterName.BLUE : ClusterName.GREEN;
    }

    @Test
    void aRequestIsCountedUnderTheStateItWasRoutedUnderAndReleasedOnce() throws Exception {
        var held = cutoverRun.admit((state, closing) -> ClusterName.BLUE);
        assertEquals(Mode.BLUE, held.state().mode());
        assertEquals(1, cutoverRun.inFlight(ClusterName.BLUE));
        assertEquals(1, cutoverRun.localAdmission().inFlight(ClusterName.BLUE));

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CountDownLatch(1);
            var releases = new ArrayList<CompletableFuture<Void>>();
            for (int i = 0; i < 8; i++) {
                releases.add(CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    held.release();
                }, pool));
            }
            start.countDown();
            CompletableFuture.allOf(releases.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, cutoverRun.inFlight(ClusterName.BLUE));
        held.release();
        assertEquals(0, cutoverRun.inFlight(ClusterName.BLUE));
    }

    @Test
    void aFailedRoutingCountsNothing() {
        assertThrows(IllegalStateException.class, () -> cutoverRun.admit((state, closing) -> {
            throw new IllegalStateException("no route");
        }));
        assertThrows(NullPointerException.class, () -> cutoverRun.admit((state, closing) -> null));
        assertEquals(0, cutoverRun.inFlight(ClusterName.BLUE) + cutoverRun.inFlight(ClusterName.GREEN));
    }

    @Test
    void aPollSamplesTheVersionAndEveryTargetsCountTogether() {
        var admission = new LocalAdmission(() -> 0);
        assertNull(admission.sample(false).appliedVersion());
        admission.publish(applied(4, Mode.BLUE), (old, next) -> {
        });
        var first = admission.admit((snapshot, closing) -> ClusterName.BLUE);
        admission.admit((snapshot, closing) -> ClusterName.BLUE);
        admission.admit((snapshot, closing) -> ClusterName.GREEN);
        first.release();

        var reading = admission.sample(false);
        assertEquals(4L, reading.appliedVersion());
        assertEquals(Map.of("BLUE", 1L, "GREEN", 1L), reading.inFlight());
        assertNull(admission.sample(true).appliedVersion());
    }

    @Test
    void publicationAdmissionAndSamplingExcludeEachOther() throws Exception {
        var admission = new LocalAdmission(() -> 0);
        admission.publish(applied(2, Mode.BLUE), (old, next) -> {
        });
        var inside = new CountDownLatch(1);
        var leave = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            var admitting = CompletableFuture.supplyAsync(() -> admission.admit(() -> {
                inside.countDown();
                try {
                    leave.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return admission.snapshot();
            }, snapshot -> ClusterName.BLUE), pool);
            assertTrue(inside.await(5, TimeUnit.SECONDS));
            var publishing = CompletableFuture.runAsync(() -> admission.publish(applied(3, Mode.GREEN), (old, next) -> {
            }), pool);
            var sampling = CompletableFuture.supplyAsync(() -> admission.sample(false), pool);
            Thread.sleep(100);
            assertFalse(publishing.isDone());
            assertFalse(sampling.isDone());
            leave.countDown();
            assertEquals(2, admitting.get(5, TimeUnit.SECONDS).state().version());
            publishing.get(5, TimeUnit.SECONDS);
            var reading = sampling.get(5, TimeUnit.SECONDS);
            assertEquals(1L, reading.inFlight().get("BLUE"));
        } finally {
            leave.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSnapshotChangesNeverSplitARequestFromItsSnapshot() throws Exception {
        var admission = new LocalAdmission(() -> 0);
        var chosen = new AtomicInteger();
        var mismatches = new AtomicInteger();
        admission.publish(applied(0, Mode.BLUE), (old, next) -> {
        });
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            var futures = new ArrayList<CompletableFuture<Void>>();
            var publisher = CompletableFuture.runAsync(() -> {
                for (int v = 1; v <= 2000; v++) {
                    admission.publish(applied(v, Mode.BLUE), (old, next) -> {
                        // under the lock, the counts equal the admissions made so far
                        if (admission.inFlight(ClusterName.BLUE) + admission.inFlight(ClusterName.GREEN) != chosen.get()) {
                            mismatches.incrementAndGet();
                        }
                    });
                }
            }, pool);
            for (int t = 0; t < 6; t++) {
                futures.add(CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < 2000; i++) {
                        var admitted = admission.admit((snapshot, closing) -> {
                            chosen.incrementAndGet();
                            return byVersion().route(snapshot, closing);
                        });
                        if (admitted.cluster() != byVersion().route(admitted.state(), false)) {
                            mismatches.incrementAndGet();
                        }
                    }
                }, pool));
            }
            publisher.get(30, TimeUnit.SECONDS);
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, mismatches.get());
        assertEquals(12000, admission.inFlight(ClusterName.BLUE) + admission.inFlight(ClusterName.GREEN));
    }

    @Test
    void aBlockedPublicationKeepsTheNewSnapshotInvisibleUntilItsHookFinished() throws Exception {
        var admission = new LocalAdmission(() -> 0);
        admission.publish(applied(2, Mode.BLUE), (old, next) -> {
        });
        var inHook = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var publishing = CompletableFuture.runAsync(() -> admission.publish(applied(3, Mode.GREEN), (old, next) -> {
                assertEquals(2, old.version());
                assertSame(next, admission.snapshot());
                inHook.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }), pool);
            assertTrue(inHook.await(5, TimeUnit.SECONDS));
            var reading = CompletableFuture.supplyAsync(admission::snapshot, pool);
            assertFalse(reading.isDone());
            var sampling = CompletableFuture.supplyAsync(() -> admission.sample(false), pool);
            assertFalse(sampling.isDone());
            finish.countDown();
            publishing.get(5, TimeUnit.SECONDS);
            assertEquals(3, reading.get(5, TimeUnit.SECONDS).version());
            assertEquals(3, admission.snapshot().version());
            assertEquals(3L, admission.sample(false).appliedVersion());
            assertEquals(Mode.GREEN, admission.admit(byVersion()).state().mode());
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aFailedPublicationLeavesTheSnapshotReadinessAndReportedVersionUnchanged() {
        var admission = new LocalAdmission(() -> 0);
        assertThrows(IllegalStateException.class, () -> admission.publish(applied(1, Mode.BLUE), (old, next) -> {
            throw new IllegalStateException("hook");
        }));
        assertNull(admission.snapshot());
        assertNull(admission.sample(false).appliedVersion());

        admission.publish(applied(2, Mode.BLUE), (old, next) -> {
        });
        assertThrows(IllegalStateException.class, () -> admission.publish(applied(3, Mode.GREEN), (old, next) -> {
            assertEquals(2, old.version());
            throw new IllegalStateException("hook");
        }));
        assertEquals(2, admission.snapshot().version());
        assertEquals(2L, admission.sample(false).appliedVersion());
        assertEquals(Mode.BLUE, admission.admit(byVersion()).state().mode());
    }
}
