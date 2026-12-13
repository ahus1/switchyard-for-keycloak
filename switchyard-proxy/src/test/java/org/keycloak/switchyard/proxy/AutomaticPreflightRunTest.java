// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;

/** The controller runs the preflight check by itself when a cluster turns ready, in an application of its own where no test runs it or sets its result (R-PRE-1). */
@QuarkusTest
@TestProfile(AutomaticPreflightRunTest.Profile.class)
class AutomaticPreflightRunTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("switchyard.readiness.interval", "100ms");
        }
    }

    @Inject
    Preflight preflight;

    @Inject
    ReadinessMonitor readiness;

    @Test
    void firstReadinessAndRecoveryRunTheCheckAndUnchangedPollsDoNot() throws Exception {
        assertNull(preflight.last(), "nothing runs before a cluster is ready");
        var vertx = Vertx.vertx();
        var green = new FakeCluster(vertx, ClusterName.GREEN, 18082, CaptureState.SLEEPING, true);
        try {
            green.start();
            var first = await("the first readiness runs the check").pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(30)).until(preflight::last, r -> r != null);
            await("polls that find the cluster still ready run nothing").during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(5))
                    .pollInterval(Duration.ofMillis(20)).until(() -> preflight.last() == first);

            green.stop();
            await("GREEN is not ready").pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(30)).until(() -> !readiness.isReady(ClusterName.GREEN));
            await("turning not ready runs nothing").during(Duration.ofMillis(600)).atMost(Duration.ofSeconds(5))
                    .pollInterval(Duration.ofMillis(20)).until(() -> preflight.last() == first);
            green.start();
            var again = await("the recovery runs the check").pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(30)).until(preflight::last, r -> r != first);
            assertTrue(again.at().isAfter(first.at()));
        } finally {
            green.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
