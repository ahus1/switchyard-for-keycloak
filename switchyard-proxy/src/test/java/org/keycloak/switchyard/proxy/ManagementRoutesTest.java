// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.queue.InMemoryEventStoreTest.batch;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.WireHeaders;
import org.keycloak.switchyard.proxy.common.ReadinessMonitor;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;

/** The check route of the controller and the status of its queue's admission (R-PRX-167, R-STA-51); GREEN runs here and BLUE does not, so BLUE's queue keeps what it is given. */
@QuarkusTest
@TestProfile(ManagementRoutesTest.Profile.class)
class ManagementRoutesTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            // GREEN serves, so BLUE's queue may spill and is limited to 70 MiB, of which the read-back reserve takes 16 MiB; 56 MB of declared bytes then refuse the next batch
            // and stay above three quarters of the limit
            return Map.of("switchyard.initial-mode", "GREEN", "switchyard.queue.max-size", "70M",
                    "switchyard.queue.spill-directory", "target/management-routes-spill");
        }
    }

    private static final String BEARER = "Bearer test-secret-at-least-32-bytes-long";

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    ObjectMapper mapper;

    private static Vertx vertx;
    private static FakeCluster green;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startGreen() throws Exception {
        vertx = Vertx.vertx();
        green = new FakeCluster(vertx, ClusterName.GREEN, 18082, CaptureState.SLEEPING, true);
        green.start();
    }

    @AfterAll
    static void stopGreen() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ReadinessMonitor readiness = Arc.container().instance(ReadinessMonitor.class).get();
        await("GREEN no longer ready").atMost(Duration.ofSeconds(10)).until(() -> !readiness.isReady(ClusterName.GREEN));
    }

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + path));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode admission(String source) throws Exception {
        var response = get("/q/switchyard/admission?source=" + source, BEARER);
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue(WireHeaders.SWITCHYARD_VERSION).isPresent(), "the extension counts only an answer with the version as the controller's");
        return mapper.readTree(response.body());
    }

    private JsonNode status(ClusterName target) throws Exception {
        return mapper.readTree(get("/q/switchyard/status", BEARER).body()).get("targets").get(target.name());
    }

    private void fillBlue() {
        var limits = new SwitchyardEventStore.Limits(64L * 1024 * 1024, 70L * 1024 * 1024, true);
        assertTrue(store.store(batch(ClusterName.GREEN, "fills"), 56_000_000, limits, false).accepted());
        assertEquals(SwitchyardEventStore.Rejection.QUEUE_FULL, store.store(batch(ClusterName.GREEN, "refused"), 2_000_000, limits, false).rejection());
    }

    @Test
    void theCheckRouteNeedsTheSecretAndAnswersWhetherTheQueueAcceptsAndThePeerIsReady() throws Exception {
        assertEquals(401, get("/q/switchyard/admission?source=GREEN", null).statusCode());
        assertEquals(401, get("/q/switchyard/admission?source=GREEN", "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertEquals(400, get("/q/switchyard/admission", BEARER).statusCode());
        assertEquals(400, get("/q/switchyard/admission?source=RED", BEARER).statusCode());

        await("GREEN ready").until(() -> admission("BLUE").get("peerReady").asBoolean());
        assertTrue(admission("BLUE").get("accepting").asBoolean());
        JsonNode toBlue = admission("GREEN");
        assertTrue(toBlue.get("accepting").asBoolean());
        assertFalse(toBlue.get("peerReady").asBoolean(), "BLUE does not run here");
    }

    @Test
    void theCheckRouteAnswersForTheQueueTowardThePeerAndChangesNothingWhileItRefuses() throws Exception {
        try {
            fillBlue();
            var before = store.stats(ClusterName.BLUE);
            assertFalse(admission("GREEN").get("accepting").asBoolean());
            assertTrue(admission("BLUE").get("accepting").asBoolean(), "the queue toward GREEN is not the queue toward BLUE");
            var after = store.stats(ClusterName.BLUE);
            assertEquals(before.rejected(), after.rejected());
            assertEquals(before.pending(), after.pending());
            assertEquals(before.openBytes(), after.openBytes());
        } finally {
            store.purge(ClusterName.BLUE);
        }
        assertTrue(admission("GREEN").get("accepting").asBoolean());
    }

    // R-STA-51
    @Test
    void theStatusShowsTheAdmissionWithItsTimesAndWarnsWhileTheQueueRefuses() throws Exception {
        JsonNode accepting = status(ClusterName.BLUE);
        assertEquals("ACCEPTING", accepting.get("admission").asText());
        assertFalse(accepting.has("refusingSince") || accepting.has("lastRefusal"), accepting.toString());
        assertFalse(codes(accepting).contains("QUEUE_FULL"));
        try {
            fillBlue();
            JsonNode refusing = status(ClusterName.BLUE);
            assertEquals("REFUSING", refusing.get("admission").asText());
            assertTrue(refusing.has("refusingSince") && refusing.has("lastRefusal"), refusing.toString());
            assertTrue(codes(refusing).contains("QUEUE_FULL"), refusing.toString());
            assertTrue(get("/?view=diagnostics", null).body().contains("refusing batches since"));
        } finally {
            store.purge(ClusterName.BLUE);
        }
        JsonNode purged = status(ClusterName.BLUE);
        assertEquals("ACCEPTING", purged.get("admission").asText());
        assertFalse(purged.has("lastRefusal"), "a purge forgets the refusals");
    }

    // R-STA-52
    @Test
    void theStatusShowsTheRatesOrSaysTheyAreUnknown() throws Exception {
        JsonNode rates = await("the rates").atMost(Duration.ofSeconds(10)).until(() -> status(ClusterName.GREEN).get("rates"), r -> "KNOWN".equals(r.get("state").asText()));
        assertTrue(rates.get("acceptedPerSecond").asDouble() >= 0, rates.toString());
        assertTrue(rates.get("deliveredPerSecond").asDouble() >= 0, rates.toString());
        assertEquals(60_000, rates.get("intervalMillis").asLong());
        assertTrue(get("/", null).body().contains("per s"), "the page shows them next to the queue");
    }

    private static List<String> codes(JsonNode target) {
        var codes = new java.util.ArrayList<String>();
        target.get("codes").forEach(code -> codes.add(code.asText()));
        return codes;
    }
}
