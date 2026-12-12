// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The controller role on its regular listener: the private protocol's authentication and bounds, the hold's trace context, and the absence of the proxy's routes (R-PRX-142, R-PRX-143, R-PRX-132). */
@QuarkusTest
@TestProfile(RoleRoutesTest.Tracing.class)
class RoleRoutesTest {

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";
    private static final List<String> PROTOCOL = List.of(ControllerProtocol.COUNTER_PATH, ControllerProtocol.REGISTER_PATH, ControllerProtocol.SESSION_PATH,
            ControllerProtocol.POLL_PATH, ControllerProtocol.DEPART_PATH, ControllerProtocol.HOLD_PATH);

    public static class Tracing implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.otel.sdk.disabled", "false", "quarkus.otel.simple", "true", "quarkus.otel.metrics.exporter", "none", "switchyard.delivery.poll-interval", "1h");
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    SwitchyardEventStore events;

    @Inject
    StateStore store;

    @Inject
    InMemorySpanExporter spans;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private HttpResponse<String> post(int port, String path, String authorization, HttpRequest.BodyPublisher body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).POST(body).header("Content-Type", "application/json");
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.BodyPublisher text(String body) {
        return HttpRequest.BodyPublishers.ofString(body);
    }

    private static HttpRequest.BodyPublisher bytes(int length) {
        return HttpRequest.BodyPublishers.ofByteArray(new byte[length]);
    }

    @Test
    void everyProtocolRouteAnswers401WithoutTheSecretOrWithAWrongOne() throws Exception {
        for (String path : PROTOCOL) {
            assertEquals(401, post(controllerPort, path, null, text("{}")).statusCode(), path);
            assertEquals(401, post(controllerPort, path, "Bearer wrong-secret-wrong-secret-wrong-secret", text("{}")).statusCode(), path);
            assertEquals(401, post(controllerPort, path, null, bytes(ControllerProtocol.MAX_POLL_BODY_BYTES + 1)).statusCode(), path + " answers before it reads a body");
        }
    }

    @Test
    void anAuthenticatedMalformedCallIsRefusedNotAnswered() throws Exception {
        for (String path : List.of(ControllerProtocol.COUNTER_PATH, ControllerProtocol.REGISTER_PATH, ControllerProtocol.SESSION_PATH, ControllerProtocol.DEPART_PATH)) {
            assertEquals(400, post(controllerPort, path, SECRET, text("{}")).statusCode(), path);
        }
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, text("{}")).statusCode());
    }

    @Test
    void theControlCallsHaveASmallBodyLimit() throws Exception {
        assertEquals(413, post(controllerPort, ControllerProtocol.COUNTER_PATH, SECRET, bytes(17 * 1024)).statusCode());
    }

    @Test
    void thePollBodyIsBoundedWhetherItsLengthIsAnnouncedOrStreamed() throws Exception {
        assertEquals(413, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, bytes(ControllerProtocol.MAX_POLL_BODY_BYTES + 1)).statusCode());
        var streamed = HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofByteArray(new byte[ControllerProtocol.MAX_POLL_BODY_BYTES + 1]));
        assertEquals(413, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, streamed).statusCode());
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, bytes(ControllerProtocol.MAX_POLL_BODY_BYTES)).statusCode(),
                "a body at the limit is read, and refused as not JSON");
    }

    @Test
    void aPollWithAMalformedAppliedStateOrCountsIsRefused() throws Exception {
        String head = "{\"instanceId\":\"p\",\"incarnationId\":\"i\",\"session\":1,\"sampleCounter\":1,\"inFlight\":{}";
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, text(head + ",\"applied\":{\"mode\":\"NOPE\",\"frozen\":true}}")).statusCode());
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, text(head + ",\"applied\":{\"mode\":\"BLUE\",\"frozen\":\"yes\"}}")).statusCode());
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET,
                text("{\"instanceId\":\"p\",\"incarnationId\":\"i\",\"session\":-1,\"sampleCounter\":1,\"inFlight\":{}}")).statusCode());
        for (String counters : List.of(
                "[]",
                "{\"targets\":{},\"refused\":{},\"unknown\":{\"key\":-1}}",
                "{\"targets\":{},\"refused\":{},\"unknown\":{\"" + "k".repeat(201) + "\":1}}",
                "{\"targets\":{},\"refused\":{},\"unknown\":{\"key\":\"1\"}}")) {
            assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, text(head + ",\"counters\":" + counters + "}")).statusCode(), counters);
        }
        String keys = java.util.stream.IntStream.range(0, 1002).mapToObj(i -> "\"key" + i + "\":1").collect(java.util.stream.Collectors.joining(","));
        String tooMany = head + ",\"counters\":{\"targets\":{},\"refused\":{},\"unknown\":{" + keys + "}}}";
        assertEquals(400, post(controllerPort, ControllerProtocol.POLL_PATH, SECRET, text(tooMany)).statusCode(), "too many unknown-write keys");
    }

    @Test
    void theHoldBodyIsBounded() throws Exception {
        assertEquals(413, post(controllerPort, ControllerProtocol.HOLD_PATH, SECRET, bytes(1024 * 1024 + 1)).statusCode());
    }

    @Test
    void theControlFunctionsAreOnTheRegularListenerOnlyAndNotTheProxysRoutes() throws Exception {
        assertEquals(401, get(controllerPort, "/q/switchyard/status").statusCode());
        assertEquals(404, get(managementPort, "/q/switchyard/status").statusCode());
        assertEquals(404, post(managementPort, ControllerProtocol.POLL_PATH, SECRET, text("{}")).statusCode());
        assertEquals(404, get(managementPort, "/").statusCode(), "the proxy's identification page is not on the controller's management listener");
        assertEquals(404, get(controllerPort, "/realms/master/account").statusCode(), "the controller does not route public traffic");

        var ready = get(managementPort, "/q/health/ready");
        assertTrue(ready.body().contains("controller routes serving"), ready.body());
        assertFalse(ready.body().contains("public routes serving"), ready.body());
        assertFalse(ready.body().contains("controller configuration applied"), ready.body());
    }

    @Test
    void theHoldsTraceContextReachesTheControllerThroughTheLiveRoute() throws Exception {
        spans.reset();
        assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test"));
        try {
            heldCallCarriesTheTrace();
        } finally {
            store.compareAndSet(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test");
        }
    }

    private void heldCallCarriesTheTrace() throws Exception {
        String user = "user-" + UUID.randomUUID();
        long seqId = events.store(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "realm", 0L,
                List.of(user), List.of(), null, List.of(), null, null));
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String parentId = "00f067aa0ba902b7";
        var held = CompletableFuture.supplyAsync(() -> {
            try {
                return post(controllerPort, ControllerProtocol.HOLD_PATH, SECRET, text("{\"target\":\"GREEN\",\"keys\":[\"u:" + user + "\"]}"),
                        "traceparent", "00-" + traceId + "-" + parentId + "-01");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(200);
        assertFalse(held.isDone(), "the controller holds the call while the batch is queued: " + (held.isDone() ? held.join().body() : ""));
        assertTrue(events.claim(ClusterName.GREEN, seqId).isPresent());
        events.complete(seqId, DeliveryOutcome.APPLIED, null);
        var reply = held.get(10, TimeUnit.SECONDS);
        assertEquals(200, reply.statusCode(), reply.body());
        assertTrue(reply.body().contains("RELEASED"), reply.body());

        Awaitility.await("the route's span").atMost(Duration.ofSeconds(10)).until(() -> spans.getFinishedSpanItems().stream()
                .anyMatch(s -> s.getTraceId().equals(traceId) && s.getParentSpanId().equals(parentId)));
    }

    @Test
    void aHoldOutsideADrainAnswersNoneAtOnce() throws Exception {
        var reply = post(controllerPort, ControllerProtocol.HOLD_PATH, SECRET, text("{\"target\":\"GREEN\",\"keys\":[\"nobody\"]}"));
        assertEquals(200, reply.statusCode(), reply.body());
        assertTrue(reply.body().contains("NONE"), reply.body());
    }
}
