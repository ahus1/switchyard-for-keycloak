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
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
import org.junit.jupiter.api.io.TempDir;
import org.keycloak.switchyard.common.CaptureRoute;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;
import org.keycloak.switchyard.proxy.FakeCluster;
import org.keycloak.switchyard.proxy.FakeCut;
import org.keycloak.switchyard.proxy.Refusals;
import org.keycloak.switchyard.proxy.ReportClock;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.ingestion.InMemorySequencer;
import org.keycloak.switchyard.proxy.ingestion.NodeReports;
import org.keycloak.switchyard.proxy.queue.InMemoryEventStore;
import org.keycloak.switchyard.proxy.routing.CutoverRun.RouteSwitch;
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.ControllerState;
import org.keycloak.switchyard.proxy.state.FileStateStore;
import org.keycloak.switchyard.proxy.state.InMemoryStateStore;
import org.keycloak.switchyard.proxy.state.LocalAdmission;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.ProxySnapshot;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The hand-over to the proxy route in the entry step of a cutover and the return to the chosen route in the closing step (R-PRX-111, R-PRX-112). */
@QuarkusTest
@TestProfile(CutoverRunTest.Profile.class)
class CutoverRunTest {

    private static final int BLUE_PORT = 19131;
    private static final int GREEN_PORT = 19132;
    private static final String EMPTY = ",\"outbox\":{\"pending\":0,\"deadLetters\":0}";
    private static final ReportClock REPORT_CLOCK = new ReportClock();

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

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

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
            cluster.cut.reset();
        }
        nodes(CaptureRoute.PROXY);
    }

    private HttpRequest.Builder request(String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/" + path))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private CompletableFuture<HttpResponse<String>> cutover(String drain) {
        return http.sendAsync(request("cutover", "{\"mode\":\"GREEN\",\"drain\":\"" + drain + "\"}").build(), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> request(String body) {
        return http.sendAsync(request("cutover", body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void nodes(CaptureRoute route) {
        for (ClusterName cluster : ClusterName.values()) {
            String node = cluster.name().toLowerCase(java.util.Locale.ROOT) + "-1";
            nodeReports.put(new NodeReport(cluster, node, CaptureState.RECORDING, route, true, true, 1L, 3_600_000L, "run-kc-" + cluster,
                    new NodeReport.View("v1", List.of(node)), List.of(),
                    new NodeReport.Facts(proxyVersion, "26.6.4", "key", 300L, Map.of(), List.of(), 5_000L, null, null), REPORT_CLOCK.next()));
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

    // R-PRX-156: an outbox with entries does not hold the entry, an entry of its cut that the controller has not accepted does
    @Test
    void theEntryWaitsUntilTheControllerAcceptedEveryEntryOfTheCut() throws Exception {
        chooseDirect();
        blue.outbox = ",\"outbox\":{\"pending\":2,\"deadLetters\":0,\"oldestCreatedAt\":1}";
        blue.cut.blockers = List.of(FakeCut.pending("o1"));
        nodes(CaptureRoute.PROXY);

        var response = cutover("1h");
        await("the entry of BLUE's cut is not accepted").during(Duration.ofMillis(300)).until(() -> !response.isDone() && modes.current().mode() == Mode.BLUE);

        blue.cut.blockers = List.of();
        assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        await("the cuts of both sources completed").until(() -> blue.cut.completed.get() == 1 && green.cut.completed.get() == 1);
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

    // R-PRX-153, R-PRX-156: a blocker that remains at the deadline refuses with traffic unchanged and invalidates the cuts
    @Test
    void refusesWithTheOutboxEntryItWaitedForWhenTheBoundExpires() throws Exception {
        green.cut.blockers = List.of(FakeCut.pending("o1"));
        cutoverRun.entryLimit(Duration.ofMillis(400));

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.OUTBOX_NOT_ACCEPTED, "on cluster GREEN has not reached the controller (PENDING)", "\"force\": true");
        assertTrue(response.body().contains("o1"), response.body());
        assertEquals(Mode.BLUE, modes.current().mode());
        assertNull(cutoverRun.entering());
        await("the cuts invalidated").until(() -> blue.cut.invalidated.get() == 1 && green.cut.invalidated.get() == 1);
        assertEquals(0, green.cut.completed.get());
    }

    // R-PRX-153: a source that refuses the cut for the epoch refuses the switch
    @Test
    void refusesWhenASourceDoesNotRecordTheEpoch() throws Exception {
        blue.cut.refusal = org.keycloak.switchyard.common.CutTaken.Refusal.EPOCH;

        var response = cutover("1h").get(10, TimeUnit.SECONDS);
        Refusals.assertRefusal(response, 409, StatusCode.CLUSTER_NOT_RECORDING, "cluster BLUE does not record the established epoch", "wake Switchyard");
        assertEquals(Mode.BLUE, modes.current().mode());
    }

    // R-PRX-162, R-LOG-14: force passes the blockers, which the forced cutover keeps
    @Test
    void forcePassesTheOutboxEntriesAndKeepsThem() throws Exception {
        green.cut.blockers = List.of(FakeCut.pending("o1"), FakeCut.pending("o2"));

        var response = request("{\"mode\":\"GREEN\",\"drain\":\"1h\",\"force\":true}").get(10, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());
        var forced = cutoverRun.forcedCutover().outbox();
        assertEquals(List.of("o1", "o2"), forced.get(ClusterName.GREEN).blockers().stream().map(b -> b.obligationId()).toList());
        assertEquals(0, forced.get(ClusterName.GREEN).omitted());
        assertTrue(forced.get(ClusterName.BLUE) == null || forced.get(ClusterName.BLUE).blockers().isEmpty(), forced.toString());
    }

    // R-PRX-159: the closing step waits for an entry of the drained-from cluster that the controller has not accepted, and completes once it is
    @Test
    void theClosingStepWaitsForAnEntryTheControllerHasNotAccepted() throws Exception {
        assertEquals(200, cutover("1h").get(10, TimeUnit.SECONDS).statusCode());
        blue.cut.blockers = List.of(FakeCut.pending("late"));
        assertTrue(modes.moveDrainDeadline(Mode.DRAINING_TO_GREEN, Instant.now().minusSeconds(1), "test", "test"));

        await("the closing step waits for the outbox of BLUE").until(() -> {
            var view = cutoverRun.view(modes.current(), Instant.now());
            return view != null && view.codes().contains(StatusCode.OUTBOX_UNSETTLED) && view.closingCheck() != null
                    && view.closingCheck().waiting() == ClosingCheck.Waiting.BLOCKED && view.closingCheck().next().contains("late");
        });
        assertTrue(cutoverRun.closingUnsettled(modes.current(), Instant.now()));
        assertEquals(Mode.DRAINING_TO_GREEN, modes.current().mode());

        blue.cut.blockers = List.of();
        await("the cutover finished").atMost(Duration.ofSeconds(10)).until(() -> modes.current().mode() == Mode.GREEN);
        await("the closing cut completed").until(() -> blue.cut.completed.get() >= 2);
        assertEquals(0, green.cut.takes.get() - 1, "only the entry takes a cut of GREEN");
    }

    // R-PRX-161: a return during the closing step invalidates its cut
    @Test
    void aReturnDuringTheClosingStepInvalidatesItsCut() throws Exception {
        assertEquals(200, cutover("1h").get(10, TimeUnit.SECONDS).statusCode());
        blue.cut.blockers = List.of(FakeCut.pending("late"));
        assertTrue(modes.moveDrainDeadline(Mode.DRAINING_TO_GREEN, Instant.now().minusSeconds(1), "test", "test"));
        await("the closing step waits").until(() -> cutoverRun.closingUnsettled(modes.current(), Instant.now()));

        var back = request("{\"mode\":\"BLUE\"}").get(10, TimeUnit.SECONDS);
        assertEquals(200, back.statusCode(), back.body());
        assertEquals(Mode.BLUE, modes.current().mode());
        await("the closing cut invalidated").until(() -> blue.cut.invalidated.get() == 1);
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
        var admission = new LocalAdmission(() -> 0);
        admission.publish(applied(0, Mode.BLUE), (previous, next) -> {
        });
        var held = admission.admit((state, closing) -> ClusterName.BLUE);
        assertEquals(Mode.BLUE, held.state().mode());
        assertEquals(1, admission.inFlight(ClusterName.BLUE));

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
        assertEquals(0, admission.inFlight(ClusterName.BLUE));
        held.release();
        assertEquals(0, admission.inFlight(ClusterName.BLUE));
    }

    @Test
    void aFailedRoutingCountsNothing() {
        var admission = new LocalAdmission(() -> 0);
        admission.publish(applied(0, Mode.BLUE), (previous, next) -> {
        });
        assertThrows(IllegalStateException.class, () -> admission.admit((state, closing) -> {
            throw new IllegalStateException("no route");
        }));
        assertThrows(NullPointerException.class, () -> admission.admit((state, closing) -> null));
        assertEquals(0, admission.inFlight(ClusterName.BLUE) + admission.inFlight(ClusterName.GREEN));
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

    // the controller's coordination of the closing step and the return, without a Quarkus application (R-PRX-136 to R-PRX-140, D-317)

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC);
    private static final Instant DEADLINE = CLOCK.instant().minusSeconds(1);

    @TempDir
    Path dir;

    private record Rig(StateStore store, ProxyMembership membership, CutoverCoordination coordination) {
    }

    private static Rig rig(StateStore store) {
        var membership = new ProxyMembership(store);
        var queues = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
        return new Rig(store, membership, new CutoverCoordination(store, membership, queues::stats, cluster -> true));
    }

    private static Rig draining() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        return rig(store);
    }

    private static long join(Rig r, String pod) {
        var counter = r.membership().issueCounter(pod, pod + "-i", 0);
        assertEquals(ProxyMembership.Outcome.OK, r.membership().register(pod, pod + "-i", counter.value()).outcome());
        return r.membership().openSession(pod, pod + "-i").value();
    }

    private static void report(Rig r, String pod, long session, long sample, long version, long toBlue) {
        assertTrue(r.membership().report(pod, pod + "-i", session, sample, Long.valueOf(version), Map.of("BLUE", toBlue, "GREEN", 0L)).ok());
    }

    private static List<String> waiting(Rig r) {
        return r.coordination().proxiesWaiting(ClusterName.BLUE);
    }

    private static long version(Rig r) {
        return r.store().current().controller().desiredVersion();
    }

    private static StateStore failing(StateStore real, java.util.concurrent.atomic.AtomicBoolean fail) {
        return (StateStore) java.lang.reflect.Proxy.newProxyInstance(StateStore.class.getClassLoader(), new Class<?>[] {StateStore.class}, (proxy, method, args) -> {
            if (fail.get() && (method.getName().equals("compareAndSetController") || method.getName().equals("returnFromDrain"))) {
                throw new StateStore.StateWriteException("disk full", null);
            }
            if (method.isDefault()) {
                return java.lang.invoke.MethodHandles.privateLookupIn(StateStore.class, java.lang.invoke.MethodHandles.lookup())
                        .unreflectSpecial(method, StateStore.class).bindTo(proxy).invokeWithArguments(args == null ? new Object[0] : args);
            }
            try {
                return method.invoke(real, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @Test
    void theClosingStepAcceptsZeroOnlyFromASampleThatAcknowledgesItsVersionAndNeverFromAProxyThatDidNotReport() {
        Rig r = draining();
        long a = join(r, "a");
        long b = join(r, "b");
        long before = version(r);

        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());

        assertEquals(before + 1, closing, "the step publishes a version that proxies acknowledge");
        assertEquals(closing, r.coordination().beginClosing(r.store().current(), CLOCK.instant()), "once per step");
        assertEquals(List.of("a", "b"), waiting(r));
        assertTrue(r.coordination().waitingFor(r.store().current(), 0).contains(StatusCode.REQUESTS_IN_FLIGHT));

        report(r, "a", a, 1, closing, 0);
        report(r, "b", b, 1, before, 0);
        assertEquals(List.of("b"), waiting(r), "a delayed zero from before the closing version proves nothing");
        report(r, "b", b, 2, closing, 2);
        assertEquals(List.of("b"), waiting(r), "a count of requests to the drained-from cluster holds the step");
        assertTrue(r.membership().report("b", "b-i", b, 2, Long.valueOf(closing), Map.of("BLUE", 0L, "GREEN", 0L)).outcome() == ProxyMembership.Outcome.STALE);
        assertEquals(List.of("b"), waiting(r), "a reordered older sample changes nothing");
        report(r, "b", b, 3, closing, 0);
        assertEquals(List.of(), waiting(r));
        assertEquals(List.of(), r.coordination().waitingFor(r.store().current(), 0));
        assertEquals(List.of(StatusCode.REQUESTS_IN_FLIGHT), r.coordination().waitingFor(r.store().current(), 1), "the proxy of this process counts too");
    }

    @Test
    void aSampleWithoutAnAppliedVersionOrACountOfTheClusterIsNoZero() {
        Rig r = draining();
        long a = join(r, "a");
        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());

        assertTrue(r.membership().report("a", "a-i", a, 1, (Long) null, Map.of("BLUE", 0L)).ok());
        assertEquals(List.of("a"), waiting(r), "no configuration applied yet");
        assertTrue(r.membership().report("a", "a-i", a, 2, Long.valueOf(closing), Map.of("GREEN", 0L)).ok());
        assertEquals(List.of("a"), waiting(r), "the cluster's count is missing");
    }

    @Test
    void aProxyJoiningDuringTheClosingStepAndAnIsolatedOneHoldItUntilTheyReportOrAreGone() {
        Rig r = draining();
        long a = join(r, "a");
        long isolated = join(r, "isolated");
        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        report(r, "a", a, 1, closing, 0);
        assertEquals(List.of("isolated"), waiting(r), "an isolated proxy never reports zero");

        join(r, "late");
        assertEquals(List.of("isolated", "late"), waiting(r), "a joining proxy is a known member without a sample");

        assertEquals(ProxyMembership.Outcome.NOT_CONFIRMED, r.membership().fence("isolated", "isolated-i", 3, "op", false).outcome());
        assertEquals(List.of("isolated", "late"), waiting(r), "a timeout is not fencing");
        var registration = r.store().current().controller().members().get("isolated").registrationCounter();
        assertTrue(r.membership().fence("isolated", "isolated-i", registration, "op", true).ok());
        assertEquals(List.of("late"), waiting(r), "a fenced proxy is safely gone");
        assertTrue(r.membership().depart("late", "late-i", r.store().current().controller().members().get("late").registrationCounter()).ok());
        assertEquals(List.of(), waiting(r), "a proxy that departed is safely gone");
        assertTrue(isolated > 0);
    }

    @Test
    void withoutKnownProxiesTheClosingStepStillPublishesItsVersionAndWaitsOnTheLocalCountAsBefore() {
        Rig r = draining();
        var before = r.store().current();

        assertEquals(before.controller().desiredVersion() + 1, r.coordination().beginClosing(before, CLOCK.instant()));

        assertEquals(0, r.coordination().beginClosing(before, DEADLINE.minusSeconds(1)), "no closing step before the deadline");
        assertEquals(List.of(), r.coordination().waitingFor(r.store().current(), 0));
        assertEquals(List.of(StatusCode.REQUESTS_IN_FLIGHT), r.coordination().waitingFor(r.store().current(), 2));
    }

    @Test
    void aFailedWriteLeavesTheClosingStepUnbegunAndNoProxyCanBeAcceptedUntilItsVersionExists() {
        var fail = new java.util.concurrent.atomic.AtomicBoolean();
        var real = new InMemoryStateStore(Mode.BLUE, CLOCK);
        assertTrue(real.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        Rig r = rig(failing(real, fail));
        long a = join(r, "a");
        long before = version(r);
        fail.set(true);

        assertThrows(StateStore.StateWriteException.class, () -> r.coordination().beginClosing(r.store().current(), CLOCK.instant()));

        assertEquals(0, r.coordination().closingVersion());
        assertEquals(before, version(r));
        report(r, "a", a, 1, before, 0);
        assertEquals(List.of("a"), waiting(r), "no sample is accepted before the version is published");
        fail.set(false);
        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        assertEquals(before + 1, closing);
        report(r, "a", a, 2, closing, 0);
        assertEquals(List.of(), waiting(r));
    }

    @Test
    void aMovedDeadlineAndALaterClosingStepGetTheirOwnVersionAndTheReturnForgetsIt() {
        Rig r = draining();
        join(r, "a");
        long first = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        assertTrue(r.store().moveDrainDeadline(Mode.DRAINING_TO_GREEN, CLOCK.instant().plusSeconds(60), "test", "test"));
        assertEquals(0, r.coordination().beginClosing(r.store().current(), CLOCK.instant()), "the extended drain is not closing");
        assertEquals(0, r.coordination().closingVersion());
        assertTrue(r.store().moveDrainDeadline(Mode.DRAINING_TO_GREEN, DEADLINE, "test", "test"));
        long second = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        assertTrue(second > first);

        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        assertEquals(0, r.coordination().closingVersion());
    }

    @Test
    void aReturnEndsTheDrainAtOnceAndPersistsABarrierThatKeepsTheReleaseVersion() {
        Rig r = draining();
        long a = join(r, "a");
        long b = join(r, "b");
        var seeded = r.store().current().controller();
        assertTrue(r.store().compareAndSetController(seeded, new ControllerState(seeded.desiredVersion(), null, null, seeded.counterHighWater(),
                seeded.sessionHighWater(), seeded.members(), 7)));
        long before = version(r);

        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));

        var state = r.store().current();
        assertEquals(Mode.BLUE, state.mode(), "no proxy acknowledgement is awaited");
        assertEquals(before + 1, state.controller().desiredVersion());
        assertEquals(before + 1, state.controller().returnBarrier().version());
        assertEquals("op", state.controller().returnBarrier().by());
        assertEquals(7, state.controller().releaseVersion());
        assertEquals(List.of("a", "b"), r.coordination().returnPending());
        assertFalse(r.coordination().settleReturn());

        report(r, "a", a, 1, before + 1, 0);
        assertEquals(List.of("b"), r.coordination().returnPending());
        assertFalse(r.coordination().settleReturn());
        assertNotNullBarrier(r);
        report(r, "b", b, 1, before + 1, 0);
        assertTrue(r.coordination().settleReturn());
        assertNull(r.store().current().controller().returnBarrier());
        assertEquals(7, r.store().current().controller().releaseVersion());
        assertFalse(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null), "the mode is no longer the expected one");
        assertThrows(IllegalArgumentException.class, () -> r.coordination().returnFromDrain(Mode.BLUE, Mode.GREEN, "op", null));
    }

    private static void assertNotNullBarrier(Rig r) {
        assertTrue(r.store().current().controller().returnBarrier() != null);
    }

    @Test
    void aFencedProxyDoesNotHoldTheReturnBarrierAndAMissingSampleDoesNotClearIt() {
        Rig r = draining();
        long a = join(r, "a");
        join(r, "stale");
        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        long returned = version(r);
        report(r, "a", a, 1, returned, 0);
        assertEquals(List.of("stale"), r.coordination().returnPending());

        assertFalse(r.coordination().settleReturn(), "the stale proxy has not reported");
        assertTrue(r.membership().fence("stale", "stale-i", r.store().current().controller().members().get("stale").registrationCounter(), "op", true).ok());
        assertEquals(List.of(), r.coordination().returnPending());
        assertTrue(r.coordination().settleReturn());
    }

    @Test
    void aFailedWriteKeepsTheDrainWithoutABarrierAndTheBarrierSurvivesARestart() {
        var fail = new java.util.concurrent.atomic.AtomicBoolean();
        var file = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(file.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        Rig r = rig(failing(file, fail));
        join(r, "a");
        fail.set(true);

        assertThrows(StateStore.StateWriteException.class, () -> r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        assertEquals(Mode.DRAINING_TO_GREEN, file.current().mode());
        assertNull(file.current().controller().returnBarrier());

        fail.set(false);
        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        long returned = file.current().controller().returnBarrier().version();

        Rig restarted = rig(FileStateStore.open(dir, Mode.GREEN, CLOCK));
        assertEquals(Mode.BLUE, restarted.store().current().mode());
        assertEquals(returned, restarted.store().current().controller().returnBarrier().version());
        assertEquals(List.of("a"), restarted.coordination().returnPending(), "no report arrived since the restart, so the barrier stands");
        assertFalse(restarted.coordination().settleReturn());
        long session = restarted.membership().openSession("a", "a-i").value();
        report(restarted, "a", session, 1, returned, 0);
        assertTrue(restarted.coordination().settleReturn());
    }

    @Test
    void recordingStaysOnWhileAKnownProxyHasNotAppliedTheReturn() {
        Rig r = draining();
        long a = join(r, "a");
        r.store().setCapture(CaptureState.RECORDING, "test");
        var barrier = new CaptureBarrier(r.store(), r.membership(), () -> 0, () -> null,
                () -> CompletableFuture.completedFuture(Map.of(ClusterName.BLUE, CaptureState.SLEEPING, ClusterName.GREEN, CaptureState.SLEEPING)), state -> true, CLOCK);
        assertTrue(r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        long returned = version(r);

        var refused = barrier.requestStop("op");

        assertEquals(CaptureBarrier.Kind.RETURN_PENDING, refused.kind());
        assertEquals(List.of("a"), refused.blockers());
        assertEquals(returned, refused.version());
        assertEquals(CaptureState.RECORDING, r.store().current().capture(), "nothing changed");
        assertNull(r.store().current().controller().pendingCapture());

        report(r, "a", a, 1, returned, 0);
        assertEquals(CaptureBarrier.Kind.RELEASED, barrier.requestStop("op").kind());
        assertEquals(CaptureState.SLEEPING, r.store().current().capture());
    }

    @Test
    void anEndedDrainsHoldCallAnswersWithoutAHold() throws Exception {
        var queues = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        var properties = new java.util.HashMap<>(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", "150ms");
        var config = org.keycloak.switchyard.proxy.common.ConfigTest.map(properties);
        var hold = ControllerHoldTest.controllerHold(vertx, config, queues);
        var drain = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        hold.modes = drain;
        String call = "{\"target\":\"GREEN\",\"keys\":[\"u:a\"]}";
        io.vertx.core.Future<Void> never = io.vertx.core.Promise.<Void>promise().future();

        var held = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("{\"outcome\":\"TIMEOUT\"}", held.body(), "the drain holds the request while a batch names its key");

        assertTrue(rig(drain).coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        var started = System.nanoTime();
        var ended = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("{\"outcome\":\"NONE\"}", ended.body());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(100)) < 0, "no wait for the batch or the timeout");
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    @Test
    void aProxyThatJoinsAfterAClosingStepWithoutMembersClearsItOnlyByAcknowledgingItsVersion() {
        Rig r = draining();
        long closing = r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        assertEquals(List.of(), waiting(r), "no member, nothing to wait for");
        long a = join(r, "a");

        assertEquals(List.of("a"), waiting(r), "the joiner has not reported");
        report(r, "a", a, 1, closing - 1, 0);
        assertEquals(List.of("a"), waiting(r), "an earlier version is no acknowledgement, whatever the version number");
        report(r, "a", a, 2, closing, 0);
        assertEquals(List.of(), waiting(r));
    }

    @Test
    void aRestartedControllerPublishesANewClosingVersionThatAJoinedProxyMustAcknowledgeAgain() {
        var first = FileStateStore.open(dir, Mode.BLUE, CLOCK);
        assertTrue(first.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        Rig r = rig(first);
        long closing = r.coordination().beginClosing(first.current(), CLOCK.instant());
        long a = join(r, "a");
        report(r, "a", a, 1, closing, 0);
        assertEquals(List.of(), waiting(r));

        Rig restarted = rig(FileStateStore.open(dir, Mode.BLUE, CLOCK));
        assertEquals(List.of("a"), waiting(restarted), "before the step began again, nothing is acknowledged");
        long again = restarted.coordination().beginClosing(restarted.store().current(), CLOCK.instant());

        assertEquals(closing + 1, again);
        assertEquals(List.of("a"), waiting(restarted));
        long session = restarted.membership().openSession("a", "a-i").value();
        report(restarted, "a", session, 1, again, 0);
        assertEquals(List.of(), waiting(restarted));
    }

    @Test
    void aJoinCannotSlipBetweenTheClosingDecisionAndTheSwitch() throws Exception {
        Rig r = draining();
        r.coordination().beginClosing(r.store().current(), CLOCK.instant());
        var joined = new CompletableFuture<Object>();
        var joiner = new Thread(() -> joined.complete(r.membership().issueCounter("late", "late-i", 0)));
        var inSwitch = new AtomicInteger();

        assertTrue(r.coordination().finishIfReady(r.store().current(), 0, true, () -> {
            joiner.start();
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertFalse(joined.isDone(), "the join waits for the switch");
            inSwitch.incrementAndGet();
            return true;
        }));

        assertEquals(1, inSwitch.get());
        joined.get(5, TimeUnit.SECONDS);
        join(r, "b");
        assertFalse(r.coordination().finishIfReady(r.store().current(), 0, true, () -> {
            throw new AssertionError("a member that has not reported must hold the switch");
        }));
    }

    /** Captures what {@link CutoverRun} logs, as level and message. */
    private static List<String> logged(Runnable action) {
        var lines = new ArrayList<String>();
        var logger = java.util.logging.Logger.getLogger(CutoverRun.class.getName());
        var handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                lines.add(record.getLevel().intValue() + " " + new java.util.logging.SimpleFormatter().formatMessage(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return lines;
    }

    private static final String ERROR = java.util.logging.Level.SEVERE.intValue() + " ";

    /** A batch of {@code source} whose items are a user's upsert and a logout of one of its sessions, recorded as the outbox entries {@code obligations}. */
    private static org.keycloak.switchyard.common.SwitchyardBatch recorded(ClusterName source, String user, String session, String... obligations) {
        return org.keycloak.switchyard.proxy.queue.OutcomeLedgerTest.attempt(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.itemBatch(source,
                org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.upsert(user), new org.keycloak.switchyard.common.SessionLogout(session, user)),
                java.util.UUID.randomUUID(), obligations);
    }

    private static org.keycloak.switchyard.proxy.common.QueuedBatch queued(long seqId, org.keycloak.switchyard.common.SwitchyardBatch batch) {
        return new org.keycloak.switchyard.proxy.common.QueuedBatch(seqId, batch, io.opentelemetry.context.Context.root(), CLOCK.instant(), true, false, 0);
    }

    // R-LOG-14, R-PRX-46: a forced cutover names the changes it did not wait for by source, realm, epoch, users, sessions and outbox entries, never a body
    @Test
    void aForcedCutoverLogsAndRecordsThePendingChangesByIdentifierOnlyWhenBatchesWerePending() {
        var run = new CutoverRun();
        run.clock = CLOCK;
        var blue = recorded(ClusterName.BLUE, "user-1", "session-1", "entry-1", "entry-2");
        var green = recorded(ClusterName.GREEN, "user-2", "session-2", "entry-3", "entry-4");
        List<String> lines = logged(() -> {
            run.recordForced("ops", ClusterName.GREEN, List.of(), Map.of());
            run.recordForced("ops", ClusterName.GREEN, List.of(queued(1, blue), queued(2, green), queued(3, recorded(ClusterName.BLUE, "user-3", "session-3",
                    "entry-5", "entry-6"))), Map.of());
        });

        assertEquals(4, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith(java.util.logging.Level.INFO.intValue() + " ") && lines.get(0).contains("no pending batches"), lines.get(0));
        assertTrue(lines.get(1).startsWith(ERROR) && lines.get(1).contains("with 3 pending batches"), lines.get(1));
        assertEquals(ERROR + "Forced cutover by ops to GREEN did not wait for changes of cluster BLUE, realm \"realm\", epoch \"epoch-1\": users [\"user-1\", "
                + "\"user-3\"], sessions [\"session-1\", \"session-3\"], outbox entries [\"entry-1\", \"entry-2\", \"entry-5\", \"entry-6\"]", lines.get(2));
        assertTrue(lines.get(3).contains("cluster GREEN") && lines.get(3).contains("[\"entry-3\", \"entry-4\"]"), lines.get(3));
        assertTrue(lines.stream().noneMatch(line -> line.contains("{")), "no body: " + lines);

        ForcedCutover forced = run.forcedCutover();
        assertEquals(3, forced.pendingBatches());
        assertEquals(0, forced.omittedEntries());
        assertEquals(new ForcedCutover.Pending(ClusterName.GREEN, "realm", "epoch-1", List.of("user-2"), List.of("session-2"), List.of("entry-3", "entry-4")),
                forced.pending().get(1));
    }

    @Test
    void aForcedCutoverListsAtMostTheLimitOfEntriesAndCountsTheRest() {
        var run = new CutoverRun();
        run.clock = CLOCK;
        var pending = new ArrayList<org.keycloak.switchyard.proxy.common.QueuedBatch>();
        for (int i = 0; i < SwitchEntry.MAX_FORCED / 2 + 1; i++) {
            pending.add(queued(i, recorded(ClusterName.BLUE, "user-" + i, "session-" + i, "entry-" + i + "-a", "entry-" + i + "-b")));
        }
        List<String> lines = logged(() -> run.recordForced("ops", ClusterName.GREEN, pending, Map.of()));

        assertEquals(SwitchEntry.MAX_FORCED, run.forcedCutover().pending().getFirst().entries().size());
        assertEquals(2, run.forcedCutover().omittedEntries());
        assertTrue(lines.getLast().startsWith(ERROR) && lines.getLast().endsWith("did not wait for 2 more outbox entries, which it does not list"), lines.getLast());
    }

    // R-LOG-14, R-PRX-114: a batch answered before it was applied while the nodes switch routes is named by its source, epoch, trace and entries
    @Test
    void aBatchAnsweredQueuedWhileTheNodesSwitchRoutesLogsItsEntriesAndTrace() {
        var run = new CutoverRun();
        run.clock = CLOCK;
        var modes = new InMemoryStateStore(Mode.GREEN, CLOCK);
        modes.setRoute(CaptureRoute.DIRECT);
        run.modes = modes;
        run.store = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
        run.observeCapturePush(() -> {
        });
        run.observeRouteReports(route -> List.of("node-a"));
        var batch = recorded(ClusterName.BLUE, "user-1", "session-1", "entry-1", "entry-2");
        var span = io.opentelemetry.api.trace.SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
                io.opentelemetry.api.trace.TraceFlags.getSampled(), io.opentelemetry.api.trace.TraceState.getDefault());
        var traced = io.opentelemetry.context.Context.root().with(io.opentelemetry.api.trace.Span.wrap(span));

        assertTrue(logged(() -> run.warnAnsweredQueued(7, ClusterName.GREEN, batch, traced)).isEmpty(), "no switch, no warning");
        run.advanceRouteSwitch();
        assertEquals(RouteSwitch.CONFIRMING, run.routeSwitch());
        List<String> lines = logged(() -> run.warnAnsweredQueued(7, ClusterName.GREEN, batch, traced));

        assertEquals(1, lines.size(), lines.toString());
        String line = lines.getFirst();
        assertTrue(line.startsWith(ERROR + "Batch 7 (batch " + batch.batchId() + ") of cluster BLUE, realm \"realm\", epoch \"epoch-1\" for GREEN"), line);
        assertTrue(line.contains(", trace 0af7651916cd43dd8448eb211c80319c;"), line);
        assertTrue(line.endsWith("check these on GREEN and correct them there: users [\"user-1\"], sessions [\"session-1\"], outbox entries [\"entry-1\", "
                + "\"entry-2\"]"), line);
    }

    @Test
    void theMembershipIsOneSharedReferenceAcrossRegistrationSamplesTheBarrierAndTheClosingAndReturn() {
        Rig r = draining();
        var run = new CutoverRun();
        run.modes = r.store();
        run.membership = r.membership();
        run.store = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
        run.controllerHold = ControllerHoldTest.controllerHold(vertx, org.keycloak.switchyard.proxy.common.ConfigTest.map(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED), run.store);
        run.clock = CLOCK;
        run.config = org.keycloak.switchyard.proxy.common.ConfigTest.map(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
        assertSame(r.membership(), run.coordination().membership());

        long a = join(r, "a");
        long closing = run.coordination().beginClosing(r.store().current(), CLOCK.instant());
        assertEquals(List.of("a"), run.coordination().proxiesWaiting(ClusterName.BLUE), "a member registered through the shared reference is known to the run");
        report(r, "a", a, 1, closing, 0);
        assertEquals(List.of(), run.coordination().proxiesWaiting(ClusterName.BLUE), "a sample reported through it counts");

        r.store().setCapture(CaptureState.RECORDING, "test");
        var barrier = new CaptureBarrier(r.store(), r.membership(), () -> 0, () -> null,
                () -> CompletableFuture.completedFuture(Map.of(ClusterName.BLUE, CaptureState.SLEEPING, ClusterName.GREEN, CaptureState.SLEEPING)), state -> true, CLOCK);
        assertTrue(run.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
        assertEquals(CaptureBarrier.Kind.RETURN_PENDING, barrier.requestStop("op").kind(), "the barrier sees the return the run persisted");
    }

    @Test
    void aReturnGoesOnlyBackToTheSteadyModeTheDrainLeft() {
        Rig r = draining();

        assertThrows(IllegalArgumentException.class, () -> r.coordination().returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.GREEN, "op", null));
        assertEquals(Mode.DRAINING_TO_GREEN, r.store().current().mode());
        var other = new InMemoryStateStore(Mode.GREEN, CLOCK);
        assertTrue(other.compareAndSet(Mode.GREEN, Mode.DRAINING_TO_BLUE, "test", "test", null, DEADLINE));
        assertThrows(IllegalArgumentException.class, () -> rig(other).coordination().returnFromDrain(Mode.DRAINING_TO_BLUE, Mode.BLUE, "op", null));
        assertThrows(IllegalArgumentException.class, () -> rig(other).coordination().returnFromDrain(Mode.DRAINING_TO_BLUE, Mode.DRAINING_TO_GREEN, "op", null));
        assertTrue(rig(other).coordination().returnFromDrain(Mode.DRAINING_TO_BLUE, Mode.GREEN, "op", null));
    }

    @Test
    void aReturnReleasesAHoldThatWasWaitingWithoutItsBatchOrItsTimeout() throws Exception {
        var queues = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        var properties = new java.util.HashMap<>(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", "60s");
        var hold = ControllerHoldTest.controllerHold(vertx, org.keycloak.switchyard.proxy.common.ConfigTest.map(properties), queues);
        var drain = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        hold.modes = drain;
        var coordination = new CutoverCoordination(drain, new ProxyMembership(drain), queues::stats, cluster -> true, hold::releaseAll);
        io.vertx.core.Future<Void> never = io.vertx.core.Promise.<Void>promise().future();
        var waiting = hold.handle("Bearer " + ControllerHoldTest.SECRET, "{\"target\":\"GREEN\",\"keys\":[\"u:a\"]}", never);
        await().atMost(5, TimeUnit.SECONDS).until(() -> hold.current(ClusterName.GREEN) == 1);
        assertFalse(waiting.isComplete());

        assertTrue(coordination.returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));

        assertEquals("{\"outcome\":\"RELEASED\"}", waiting.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).body());
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    @Test
    void aHoldThatStartsWhileAReturnRunsIsReleasedAlsoWhenANewDrainBeginsAtOnce() throws Exception {
        var queues = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        var properties = new java.util.HashMap<>(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", "60s");
        var hold = ControllerHoldTest.controllerHold(vertx, org.keycloak.switchyard.proxy.common.ConfigTest.map(properties), queues);
        var drain = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        hold.modes = drain;
        var coordination = new CutoverCoordination(drain, new ProxyMembership(drain), queues::stats, cluster -> true, hold::releaseAll);
        String call = "{\"target\":\"GREEN\",\"keys\":[\"u:a\"]}";
        io.vertx.core.Future<Void> never = io.vertx.core.Promise.<Void>promise().future();
        hold.afterDrainCheck = () -> {
            hold.afterDrainCheck = () -> {
            };
            assertTrue(coordination.returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "op", null));
            assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        };

        var old = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never);

        assertEquals("{\"outcome\":\"RELEASED\"}", old.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).body(),
                "the call saw the old drain and cannot wait after the return");
        var next = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never);
        await().atMost(5, TimeUnit.SECONDS).until(() -> hold.current(ClusterName.GREEN) == 1);
        assertFalse(next.isComplete(), "a call under the new drain is held");
        hold.releaseAll();
        next.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    private ControllerHold holdOfADrain(InMemoryEventStore queues, String timeout, InMemoryStateStore drain) {
        var properties = new java.util.HashMap<>(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
        properties.put("switchyard.hold.timeout", timeout);
        var hold = ControllerHoldTest.controllerHold(vertx, org.keycloak.switchyard.proxy.common.ConfigTest.map(properties), queues);
        hold.modes = drain;
        return hold;
    }

    @Test
    void aReleaseEndsTheHoldsOfTheEndedDrainAndNotAHoldThatTheNextDrainRegistersWhileItRuns() throws Exception {
        var queues = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        var drain = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        var hold = holdOfADrain(queues, "60s", drain);
        String call = "{\"target\":\"GREEN\",\"keys\":[\"u:a\"]}";
        io.vertx.core.Future<Void> never = io.vertx.core.Promise.<Void>promise().future();
        var old = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never);
        await().atMost(5, TimeUnit.SECONDS).until(() -> hold.current(ClusterName.GREEN) == 1);
        var next = new java.util.concurrent.atomic.AtomicReference<io.vertx.core.Future<org.keycloak.switchyard.proxy.state.ControllerClient.Reply>>();
        hold.duringRelease = () -> {
            hold.duringRelease = () -> {
            };
            assertTrue(drain.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test", "test", null, null));
            assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
            next.set(hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never));
        };

        hold.releaseAll();

        assertEquals("{\"outcome\":\"RELEASED\"}", old.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).body());
        await().atMost(5, TimeUnit.SECONDS).until(() -> hold.current(ClusterName.GREEN) == 1);
        assertFalse(next.get().isComplete(), "the hold of the next drain survives the release of the earlier one");
        hold.releaseAll();
        next.get().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(0, hold.current(ClusterName.GREEN));
    }

    @Test
    void aReleaseThatEndsAHoldBeforeItInstallsItsTimerAndWaiterLeavesNothingBehind() throws Exception {
        var queues = new InMemoryEventStore(new InMemorySequencer(), Clock.systemUTC());
        queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
        var drain = new InMemoryStateStore(Mode.BLUE, Clock.systemUTC());
        assertTrue(drain.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, Instant.now().plusSeconds(60)));
        var hold = holdOfADrain(queues, "100ms", drain);
        hold.afterRegister = () -> {
            hold.afterRegister = () -> {
            };
            hold.releaseAll();
        };
        String call = "{\"target\":\"GREEN\",\"keys\":[\"u:a\"]}";
        io.vertx.core.Future<Void> never = io.vertx.core.Promise.<Void>promise().future();

        var answer = hold.handle("Bearer " + ControllerHoldTest.SECRET, call, never);

        assertEquals("{\"outcome\":\"RELEASED\"}", answer.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).body());
        Thread.sleep(300);
        assertEquals(0, hold.current(ClusterName.GREEN), "the slot was freed once, and no timer of the ended hold ran after");
        assertEquals(0, hold.current(ClusterName.BLUE));
    }

    @Test
    void aCompletedSwitchEndsTheDrainsHoldsAlsoWhenForcedButNotAnUnfinishedOne() {
        for (boolean forced : new boolean[] {false, true}) {
            var queues = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
            queues.store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "a"));
            var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
            assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE, forced ? 1L : null));
            var released = new AtomicInteger();
            var coordination = new CutoverCoordination(store, new ProxyMembership(store), queues::stats, cluster -> true, released::incrementAndGet);

            boolean done = coordination.finishIfReady(store.current(), 0, true,
                    () -> store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover", "drain", null));

            assertEquals(forced, done, "a queued batch holds an unforced switch only");
            assertEquals(forced ? 1 : 0, released.get());
            assertEquals(forced ? Mode.GREEN : Mode.DRAINING_TO_GREEN, store.current().mode());
        }
    }

    // the bounded wait for reported requests in flight after the drain's deadline (R-PRX-139, R-PRX-44, R-PRX-46, D-320)

    private static final class Ticking extends Clock {
        private volatile Instant now = CLOCK.instant();

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void at(Instant instant) {
            now = instant;
        }
    }

    private static final Duration BOUND = Duration.ofSeconds(2);
    private final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.logging.Logger coordinationLog = java.util.logging.Logger.getLogger(CutoverCoordination.class.getName());
    private final java.util.logging.Handler warningHandler = new java.util.logging.Handler() {
        @Override
        public void publish(java.util.logging.LogRecord record) {
            if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
                warnings.add(new java.util.logging.SimpleFormatter().formatMessage(record));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @org.junit.jupiter.api.BeforeEach
    void captureCoordinationWarnings() {
        coordinationLog.addHandler(warningHandler);
    }

    @AfterEach
    void releaseCoordinationWarnings() {
        coordinationLog.removeHandler(warningHandler);
    }

    private static final class Bounded {
        private final StateStore store;
        private final ProxyMembership membership;
        private final Ticking clock = new Ticking();
        private final InMemoryEventStore queues = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
        private final java.util.concurrent.atomic.AtomicBoolean ready = new java.util.concurrent.atomic.AtomicBoolean(true);
        private final CutoverCoordination coordination;

        Bounded(StateStore store, Duration bound) {
            this(store, new ProxyMembership(store), bound);
        }

        Bounded(StateStore store, ProxyMembership membership, Duration bound) {
            this.store = store;
            this.membership = membership;
            this.coordination = new CutoverCoordination(store, membership, queues::stats, cluster -> ready.get(), () -> {
            }, clock, bound);
        }

        StateStore store() {
            return store;
        }

        ProxyMembership membership() {
            return membership;
        }

        Ticking clock() {
            return clock;
        }

        InMemoryEventStore queues() {
            return queues;
        }

        java.util.concurrent.atomic.AtomicBoolean ready() {
            return ready;
        }

        CutoverCoordination coordination() {
            return coordination;
        }

        boolean finish() {
            return coordination.finishIfReady(store.current(), 0, true,
                    () -> store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover", "drain", null));
        }
    }

    private static Bounded bounded(Duration bound, boolean forced) {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE, forced ? 1L : null));
        return new Bounded(store, bound);
    }

    private static Rig asRig(Bounded b) {
        return new Rig(b.store(), b.membership(), b.coordination());
    }

    @Test
    void anEarlyZeroSwitchesWithoutWaitingForTheBoundAndWithoutAWarning() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        long a = join(r, "a");
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 0);
        b.clock().at(DEADLINE);

        assertTrue(b.finish());
        assertEquals(Mode.GREEN, b.store().current().mode());
        assertEquals(List.of(), warnings);
    }

    @Test
    void aNonzeroCountHoldsUntilTheBoundAfterTheDeadlineThenSwitchesWithAWarningThatNamesTheCounts() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        long a = join(r, "a");
        long c = join(r, "c");
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 3);
        report(r, "c", c, 1, closing, 0);

        b.clock().at(DEADLINE.plus(BOUND).minusMillis(1));
        assertFalse(b.finish(), "just before the bound");
        assertEquals(List.of("a"), b.coordination().proxiesWaiting(b.store().current(), ClusterName.BLUE));
        assertTrue(b.coordination().waitingFor(b.store().current(), 0).contains(StatusCode.REQUESTS_IN_FLIGHT));
        assertEquals(List.of(), warnings);

        b.clock().at(DEADLINE.plus(BOUND));
        assertEquals(List.of(), b.coordination().proxiesWaiting(b.store().current(), ClusterName.BLUE), "at the bound a counted request no longer waits");
        assertTrue(b.finish());
        assertEquals(Mode.GREEN, b.store().current().mode());
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("\"a\"=3"), warnings.get(0));
        assertTrue(warnings.get(0).contains("from DRAINING_TO_GREEN to GREEN") && warnings.get(0).contains("toward BLUE"), "source and target are named: " + warnings.get(0));
        assertTrue(warnings.get(0).contains("overwrite a newer change"), warnings.get(0));
        assertFalse(warnings.get(0).contains("\"c\"="), "a zero count is not reported");
        assertTrue(warnings.get(0).contains("switchyard.hold.timeout"), warnings.get(0));
        assertTrue(warnings.get(0).contains("stale"), warnings.get(0));
    }

    @Test
    void aNonDefaultTimeoutMovesTheBound() {
        Bounded b = bounded(Duration.ofSeconds(30), false);
        Rig r = asRig(b);
        long a = join(r, "a");
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 1);

        b.clock().at(DEADLINE.plus(BOUND).plusSeconds(1));
        assertFalse(b.finish(), "the default 2s is long past");
        b.clock().at(DEADLINE.plusSeconds(30).minusMillis(1));
        assertFalse(b.finish());
        b.clock().at(DEADLINE.plusSeconds(30));
        assertTrue(b.finish());
        assertEquals(1, warnings.size());
    }

    @Test
    void aMissingStaleOrUnreportedSampleHoldsTheStepAfterTheBoundToo() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        long a = join(r, "a");
        long stale = join(r, "stale");
        join(r, "silent");
        long before = version(r);
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 5);
        report(r, "stale", stale, 1, before, 0);
        b.clock().at(DEADLINE.plus(BOUND).plusSeconds(60));

        assertEquals(List.of("stale", "silent"), b.coordination().proxiesWaiting(b.store().current(), ClusterName.BLUE));
        assertFalse(b.finish());
        assertEquals(Mode.DRAINING_TO_GREEN, b.store().current().mode());
        assertEquals(List.of(), warnings);

        assertTrue(r.membership().report("stale", "stale-i", stale, 2, Long.valueOf(closing), Map.of("GREEN", 0L)).ok());
        assertTrue(b.coordination().proxiesWaiting(b.store().current(), ClusterName.BLUE).contains("stale"), "no count of the cluster");
    }

    @Test
    void aFencedMemberDoesNotWaitAndAJoiningOneStillDoesAfterTheBound() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        long a = join(r, "a");
        join(r, "gone");
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 4);
        b.clock().at(DEADLINE.plus(BOUND));
        assertFalse(b.finish(), "a member that never reported holds it");

        var registration = b.store().current().controller().members().get("gone").registrationCounter();
        assertTrue(r.membership().fence("gone", "gone-i", registration, "op", true).ok());
        join(r, "joining");
        assertFalse(b.finish(), "a member that joins during the step has no sample");
        assertEquals(List.of("joining"), b.coordination().proxiesWaiting(b.store().current(), ClusterName.BLUE));
        assertEquals(List.of(), warnings);
    }

    @Test
    void theQueueAndReadinessBarriersHoldAfterTheBoundAndAForcedSwitchSkipsOnlyTheQueue() {
        for (boolean forced : new boolean[] {false, true}) {
            warnings.clear();
            Bounded b = bounded(BOUND, forced);
            Rig r = asRig(b);
            long a = join(r, "a");
            long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
            report(r, "a", a, 1, closing, 2);
            b.queues().store(org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch(ClusterName.BLUE, "u"));
            b.ready().set(false);
            b.clock().at(DEADLINE.plus(BOUND));

            assertEquals(forced ? List.of(StatusCode.NOT_READY) : List.of(StatusCode.PENDING_BATCHES, StatusCode.NOT_READY),
                    b.coordination().waitingFor(b.store().current(), 0));
            assertFalse(b.finish(), "a target that is not ready is never skipped");
            assertEquals(List.of(), warnings, "no warning while the step does not switch");

            b.ready().set(true);
            assertEquals(forced, b.finish());
            assertEquals(forced ? 1 : 0, warnings.size());
        }
    }

    @Test
    void aMovedDeadlineMovesTheBoundAndTheLocalCountIsBoundedLikeASample() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        Bounded b = new Bounded(store, BOUND);
        var moved = DEADLINE.plusSeconds(10);
        store.moveDrainDeadline(Mode.DRAINING_TO_GREEN, moved, "test", "test");
        b.coordination().beginClosing(b.store().current(), moved);

        b.clock().at(DEADLINE.plus(BOUND));
        assertEquals(List.of(StatusCode.REQUESTS_IN_FLIGHT), b.coordination().waitingFor(b.store().current(), 1), "the bound counts from the moved deadline");
        b.clock().at(moved.plus(BOUND));
        assertEquals(List.of(), b.coordination().waitingFor(b.store().current(), 1));
        assertTrue(b.coordination().finishIfReady(b.store().current(), 1, true,
                () -> store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover", "drain", null)));
        assertTrue(warnings.get(0).contains("1 at the proxy of this process"), warnings.get(0));
    }

    @Test
    void aRestartKeepsTheBoundFromThePersistedDeadlineButNeedsFreshSamples() {
        var store = new InMemoryStateStore(Mode.BLUE, CLOCK);
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", null, DEADLINE));
        var membership = new ProxyMembership(store);
        Bounded first = new Bounded(store, membership, BOUND);
        Rig r = asRig(first);
        long a = join(r, "a");
        long closing = first.coordination().beginClosing(store.current(), first.clock().instant());
        report(r, "a", a, 1, closing, 7);

        Bounded restarted = new Bounded(store, membership, BOUND);
        restarted.clock().at(DEADLINE.plus(BOUND).plusSeconds(1));
        long again = restarted.coordination().beginClosing(store.current(), restarted.clock().instant());
        assertTrue(again > closing);
        assertEquals(List.of("a"), restarted.coordination().proxiesWaiting(store.current(), ClusterName.BLUE), "the old sample does not acknowledge the new version");
        assertFalse(restarted.finish());

        report(r, "a", a, 2, again, 7);
        assertTrue(restarted.finish(), "the bound passed from the persisted deadline, and the fresh sample is valid");
        assertTrue(warnings.get(0).contains("\"a\"=7"), warnings.get(0));
    }

    @Test
    void aFailedStateWriteAtTheBoundKeepsTheDrainWithoutAWarningAndTheNextAttemptSwitches() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        long a = join(r, "a");
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 1, closing, 2);
        b.clock().at(DEADLINE.plus(BOUND));
        var released = new AtomicInteger();
        var coordination = new CutoverCoordination(b.store(), b.membership(), b.queues()::stats, cluster -> true, released::incrementAndGet, b.clock(), BOUND);
        coordination.beginClosing(b.store().current(), b.clock().instant());
        report(r, "a", a, 2, coordination.closingVersion(), 2);

        assertThrows(StateStore.StateWriteException.class, () -> coordination.finishIfReady(b.store().current(), 0, true, () -> {
            throw new StateStore.StateWriteException("disk full", null);
        }));
        assertEquals(Mode.DRAINING_TO_GREEN, b.store().current().mode());
        assertEquals(List.of(), warnings);
        assertEquals(0, released.get());

        assertTrue(coordination.finishIfReady(b.store().current(), 0, true,
                () -> b.store().compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover", "drain", null)));
        assertEquals(1, warnings.size());
        assertEquals(1, released.get());
    }

    @Test
    void aStableModeOnTheDirectRouteCountsAsSwitchingBeforeTheTickerBeginsTheSwitchSoNoBatchIsAnsweredEarly() {
        var run = new CutoverRun();
        var store = new InMemoryStateStore(Mode.DRAINING_TO_GREEN, CLOCK);
        store.setRoute(CaptureRoute.DIRECT);
        assertEquals(RouteSwitch.OFF, run.routeSwitch());

        assertTrue(store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.GREEN, "cutover"));
        assertTrue(run.switchingRoutes(store.current()), "the mode changed and the switch has not begun");
        assertFalse(run.switchingRoutes(), "which the state-free check cannot know");

        store.setRoute(CaptureRoute.PROXY);
        assertFalse(run.switchingRoutes(store.current()), "the chosen route is the proxy");
    }

    @Test
    void theRunBoundsTheClosingWaitByTheControllersHoldTimeout() {
        for (String timeout : new String[] {"500ms", "5s"}) {
            Rig r = draining();
            var run = new CutoverRun();
            run.modes = r.store();
            run.membership = r.membership();
            run.store = new InMemoryEventStore(new InMemorySequencer(), CLOCK);
            run.clock = CLOCK;
            var properties = new java.util.HashMap<>(org.keycloak.switchyard.proxy.common.ConfigTest.REQUIRED);
            properties.put("switchyard.hold.timeout", timeout);
            run.config = org.keycloak.switchyard.proxy.common.ConfigTest.map(properties);
            run.controllerHold = ControllerHoldTest.controllerHold(vertx, run.config, run.store);
            run.readiness = new ReadinessMonitor();
            run.readiness.update(ClusterName.GREEN, true);
            long a = join(r, "a");
            long closing = run.coordination().beginClosing(r.store().current(), CLOCK.instant());
            report(r, "a", a, 1, closing, 2);

            assertEquals(timeout.equals("500ms") ? List.of() : List.of(StatusCode.REQUESTS_IN_FLIGHT), run.waitingFor(r.store().current()),
                    "the deadline passed one second ago");
        }
    }

    @Test
    void theWarningEscapesAndBoundsInstanceIdsButKeepsTheLongestAcceptedWhole() {
        Bounded b = bounded(BOUND, false);
        Rig r = asRig(b);
        String hostile = "pod\n2026 FORGED \u001b[31m\"x\"";
        String longest = "p".repeat(256);
        var ids = List.of(hostile, longest);
        var sessions = new java.util.HashMap<String, Long>();
        for (String id : ids) {
            var counter = r.membership().issueCounter(id, id + "-i", 0);
            assertEquals(ProxyMembership.Outcome.OK, r.membership().register(id, id + "-i", counter.value()).outcome());
            sessions.put(id, r.membership().openSession(id, id + "-i").value());
        }
        long closing = b.coordination().beginClosing(b.store().current(), b.clock().instant());
        long n = 1;
        for (String id : ids) {
            Long count = n++;
            assertTrue(r.membership().report(id, id + "-i", sessions.get(id).longValue(), 1, Long.valueOf(closing), Map.of("BLUE", count, "GREEN", 0L)).ok());
        }
        b.clock().at(DEADLINE.plus(BOUND));

        assertTrue(b.finish());

        String warning = warnings.get(0);
        assertFalse(warning.contains("\n") || warning.contains("\u001b"), "no control character reaches the log");
        assertTrue(warning.contains("\"pod\\u000a2026 FORGED \\u001b[31m\\\"x\\\"\"=1"), warning);
        assertTrue(warning.contains("\"" + longest + "\"=2"), "the longest accepted ID stays whole");
    }

    @Test
    void anEntryStepThatStartsBeforeTheSwitchOfRoutesBeginsKeepsBothTargetsSynchronousButOrdinaryEntryIsUnchanged() {
        var run = new CutoverRun();
        run.modes = new InMemoryStateStore(Mode.GREEN, CLOCK);
        var store = (InMemoryStateStore) run.modes;
        store.setRoute(CaptureRoute.DIRECT);
        assertTrue(run.beginEntry(ClusterName.BLUE));
        assertEquals(RouteSwitch.OFF, run.routeSwitch(), "the entry step leaves a switch that has not begun");
        assertEquals(ClusterName.BLUE, run.entering());
        assertTrue(run.switchingRoutes(store.current()), "the handover to the direct route has not begun, and the nodes still use the proxy");
        run.endEntry();

        store.setRoute(CaptureRoute.PROXY);
        assertTrue(run.beginEntry(ClusterName.BLUE));
        assertFalse(run.switchingRoutes(store.current()), "on the proxy route only the entry's target is synchronous");
        assertEquals(ClusterName.BLUE, run.entering());
    }
}
