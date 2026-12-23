// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.ingestion;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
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
import org.keycloak.switchyard.proxy.state.CaptureBarrier;
import org.keycloak.switchyard.proxy.state.StateStore;

/**
 * Without a state file, the controller freezes its desired state and stays unready until each cluster answered or failed its first capture report (R-PRX-100);
 * the original source alone proves first use when it stores no decision, as the peer may not be installed yet, and a peer that starts later is sent
 * nothing (R-PRX-29, A-98).
 */
@QuarkusTest
@TestProfile(CaptureAdoptionTest.Profile.class)
@WithTestResource(value = CaptureAdoptionTest.HoldingBlue.class, scope = TestResourceScope.RESTRICTED_TO_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CaptureAdoptionTest {

    private static final int BLUE_PORT = 19095;
    private static final int GREEN_PORT = 19096;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "switchyard.clusters.blue.url", "http://localhost:" + BLUE_PORT,
                    "switchyard.clusters.green.url", "http://localhost:" + GREEN_PORT,
                    "switchyard.readiness.interval", "20ms");
        }
    }

    private static Vertx vertx;
    private static FakeCluster green;

    /** Starts BLUE before the proxy, holding its answers until the test releases them, and GREEN stays down, so the first round is observable. */
    public static class HoldingBlue implements QuarkusTestResourceLifecycleManager {
        private Vertx vertx;
        private FakeCluster blue;

        @Override
        public Map<String, String> start() {
            vertx = Vertx.vertx();
            blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.SLEEPING, false);
            blue.hold = new CompletableFuture<>();
            try {
                blue.start();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return Map.of();
        }

        @Override
        public void inject(TestInjector injector) {
            injector.injectIntoFields(blue.hold, new TestInjector.AnnotatedAndMatchesType(BlueHold.class, CompletableFuture.class));
        }

        @Override
        public void stop() {
            blue.hold.complete(null);
            vertx.close();
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface BlueHold {
    }

    @BlueHold
    CompletableFuture<Void> holdOfBlue;

    @Inject
    StateStore states;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeAll
    static void startGreen() {
        vertx = Vertx.vertx();
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.SLEEPING, true);
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private int status(int port, String path, String method) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    @Order(1)
    void freezesAndIsNotReadyUntilEachClusterAnsweredOrFailed() throws Exception {
        assertNull(states.current().capture());
        assertEquals(503, status(managementPort, "/q/health/ready", "GET"));
        assertTrue(CaptureBarrier.frozen(states.current()), "the controller's desired state freezes while the capture state is unknown");

        holdOfBlue.complete(null);
        await("ready with GREEN down").pollInterval(Duration.ofMillis(10)).until(() -> status(managementPort, "/q/health/ready", "GET") == 200);
        await("first use proven by the original source alone").pollInterval(Duration.ofMillis(5)).until(() -> states.current().capture() != null);
        assertEquals(CaptureState.SLEEPING, states.current().capture());
        assertFalse(CaptureBarrier.frozen(states.current()), "the desired state no longer freezes once each cluster answered or failed");
    }

    @Test
    @Order(2)
    void sendsNothingToAPeerThatStartsLaterWithTheSameDecision() throws Exception {
        green.start();
        await("GREEN answers").pollInterval(Duration.ofMillis(5)).until(() -> green.decisions.stored() != null && green.postsArrived.get() == 0);
        assertEquals(CaptureState.SLEEPING, states.current().capture());
        await("no pushes").during(Duration.ofMillis(200)).until(() -> green.posts.isEmpty());
    }
}
