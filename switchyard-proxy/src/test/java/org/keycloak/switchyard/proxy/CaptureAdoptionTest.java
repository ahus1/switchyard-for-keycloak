// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/** Without a state file, the proxy adopts SLEEPING once both clusters answered and none records, and sends nothing (R-PRX-29). */
@QuarkusTest
@TestProfile(CaptureAdoptionTest.Profile.class)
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
    private static FakeCluster blue;
    private static FakeCluster green;

    @Inject
    StateStore states;

    @BeforeAll
    static void startStubs() throws Exception {
        vertx = Vertx.vertx();
        blue = new FakeCluster(vertx, ClusterName.BLUE, BLUE_PORT, CaptureState.SLEEPING, false);
        green = new FakeCluster(vertx, ClusterName.GREEN, GREEN_PORT, CaptureState.SLEEPING, true);
        blue.start();
        green.start();
    }

    @AfterAll
    static void stopStubs() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void adoptsSleepingWhenNoClusterRecords() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (states.current().capture() == null) {
            assertTrue(System.nanoTime() < deadline, "no adoption in time");
            Thread.sleep(5);
        }
        assertEquals(CaptureState.SLEEPING, states.current().capture());
        Thread.sleep(200);
        assertTrue(blue.posts.isEmpty() && green.posts.isEmpty());
    }
}
