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
import org.keycloak.switchyard.proxy.state.ProxyMembership;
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

    @Inject
    ProxyMembership membership;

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
        assertTrue(ready.body().contains("controller state ready"), ready.body());
        assertFalse(ready.body().contains("write freeze decided"), ready.body());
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
                List.of(user), List.of(), null, List.of(), null, null, null, null));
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

    private static final String FENCE = "/q/switchyard/proxies/fence";

    private long join(String instance, String incarnation, long observed) {
        long counter = membership.issueCounter(instance, incarnation, observed).value();
        assertTrue(membership.register(instance, incarnation, counter).ok());
        return counter;
    }

    private static String fenceBody(String instance, String incarnation, long counter, String confirmation) {
        return "{\"instanceId\":\"" + instance + "\",\"incarnationId\":\"" + incarnation + "\",\"registrationCounter\":" + counter + confirmation + "}";
    }

    @Test
    void anOperatorFencesAMissingProxyOnceAndARepeatIsAccepted() throws Exception {
        String pod = "fence-" + UUID.randomUUID();
        long counter = join(pod, "a", 0);
        var reply = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "a", counter, ",\"externallyFenced\":true")));
        assertEquals(200, reply.statusCode(), reply.body());
        assertTrue(reply.body().contains("\"OK\""), reply.body());
        assertEquals(ProxyMembership.Outcome.FENCED, membership.openSession(pod, "a").outcome());
        assertEquals(ProxyMembership.Outcome.FENCED, membership.register(pod, "a", counter).outcome(), "a delayed registration cannot revive it");

        var repeated = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "a", counter, ",\"externallyFenced\":true")));
        assertEquals(200, repeated.statusCode(), repeated.body());
    }

    @Test
    void aFenceNeedsTheSecretAndTheManagementListenerDoesNotServeIt() throws Exception {
        String pod = "fence-" + UUID.randomUUID();
        long counter = join(pod, "a", 0);
        String body = fenceBody(pod, "a", counter, ",\"externallyFenced\":true");
        assertEquals(401, post(controllerPort, FENCE, null, text(body)).statusCode());
        assertEquals(401, post(controllerPort, FENCE, "Bearer wrong-secret-wrong-secret-wrong-secret", text(body)).statusCode());
        assertEquals(404, post(managementPort, FENCE, SECRET, text(body)).statusCode());
        assertTrue(membership.openSession(pod, "a").ok(), "nothing is fenced");
    }

    @Test
    void aFenceWithoutTheConfirmationOrWithAMalformedBodyExcludesNobody() throws Exception {
        String pod = "fence-" + UUID.randomUUID();
        long counter = join(pod, "a", 0);
        for (String confirmation : List.of("", ",\"externallyFenced\":false")) {
            var reply = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "a", counter, confirmation)));
            assertEquals(409, reply.statusCode(), reply.body());
            assertTrue(reply.body().contains("NOT_CONFIRMED"), reply.body());
        }
        for (String body : List.of("{}", "not json", fenceBody(pod, "a", -1, ",\"externallyFenced\":true"), fenceBody(pod, "a", counter, ",\"externallyFenced\":\"yes\""),
                "{\"incarnationId\":\"a\",\"registrationCounter\":1,\"externallyFenced\":true}")) {
            assertEquals(400, post(controllerPort, FENCE, SECRET, text(body)).statusCode(), body);
        }
        assertTrue(membership.openSession(pod, "a").ok(), "the member stays active");
    }

    @Test
    void aDelayedFenceForAnEarlierIncarnationOrCounterExcludesNobody() throws Exception {
        String pod = "fence-" + UUID.randomUUID();
        long first = join(pod, "a", 0);
        long second = join(pod, "b", first);
        String confirmed = ",\"externallyFenced\":true";

        var prior = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "a", first, confirmed)));
        assertEquals(409, prior.statusCode(), prior.body());
        assertTrue(prior.body().contains("PRIOR_INCARNATION"), prior.body());
        var counter = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "b", first, confirmed)));
        assertEquals(409, counter.statusCode(), counter.body());
        assertTrue(counter.body().contains("STALE"), counter.body());
        var unknownIncarnation = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "c", second, confirmed)));
        assertEquals(409, unknownIncarnation.statusCode(), unknownIncarnation.body());
        var unknownMember = post(controllerPort, FENCE, SECRET, text(fenceBody("nobody-" + pod, "a", 1, confirmed)));
        assertEquals(409, unknownMember.statusCode(), unknownMember.body());
        assertTrue(unknownMember.body().contains("UNKNOWN_MEMBER"), unknownMember.body());
        assertTrue(membership.openSession(pod, "b").ok(), "the replacement stays active");
    }

    @Test
    void aClosedMemberCannotBeFenced() throws Exception {
        String pod = "fence-" + UUID.randomUUID();
        long counter = join(pod, "a", 0);
        assertTrue(membership.depart(pod, "a", counter).ok());
        var reply = post(controllerPort, FENCE, SECRET, text(fenceBody(pod, "a", counter, ",\"externallyFenced\":true")));
        assertEquals(409, reply.statusCode(), reply.body());
        assertTrue(reply.body().contains("CLOSED"), reply.body());
    }

    @Test
    void aFenceAcceptsTheLongestEscapedNamesAndRefusesABodyOverItsLimit() throws Exception {
        String instance = "\u0001".repeat(256);
        String incarnation = "\"".repeat(256);
        long counter = join(instance, incarnation, 0);
        String escaped = "{\"instanceId\":\"" + "\\u0001".repeat(256) + "\",\"incarnationId\":\"" + "\\\"".repeat(256) + "\",\"registrationCounter\":" + counter
                + ",\"externallyFenced\":true}";
        assertTrue(escaped.length() > 1024);
        assertEquals(200, post(controllerPort, FENCE, SECRET, text(escaped)).statusCode());
        assertEquals(ProxyMembership.Outcome.FENCED, membership.openSession(instance, incarnation).outcome());

        assertEquals(413, post(controllerPort, FENCE, SECRET, bytes(16 * 1024 + 1)).statusCode());
        assertEquals(400, post(controllerPort, FENCE, SECRET, text(fenceBody("n".repeat(257), "a", 1, ",\"externallyFenced\":true"))).statusCode());
    }

    @Test
    void aFenceLogsTheNamesQuotedSoTheyCannotForgeALogLine() throws Exception {
        var logger = java.util.logging.Logger.getLogger(ManagementRoutes.class.getName());
        var lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                lines.add(new java.util.logging.SimpleFormatter().formatMessage(record));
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
            String instance = "pod\nWARN forged\r\u001b[31m-" + UUID.randomUUID();
            long counter = join(instance, "a", 0);
            String body = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("instanceId", instance, "incarnationId", "a", "registrationCounter", counter,
                    "externallyFenced", true));
            assertEquals(200, post(controllerPort, FENCE, SECRET, text(body)).statusCode());
            String line = lines.stream().filter(l -> l.contains("safely gone")).findFirst().orElseThrow();
            assertTrue(line.contains("pod\\u000aWARN forged\\u000d\\u001b[31m-"), line);
            assertTrue(line.chars().noneMatch(c -> c < 0x20), line);
        } finally {
            logger.removeHandler(handler);
        }
    }
}
