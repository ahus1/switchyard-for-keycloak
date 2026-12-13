// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.common.Mode;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.ProxyCounters;
import org.keycloak.switchyard.proxy.state.ProxyMembership;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The controller's poll route takes the largest valid poll, whose rules text and 1001 keys are all escaped as six characters each, and keeps its counts (R-STA-18, D-319). */
@QuarkusTest
class ControllerPollBoundTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    ProxyMembership membership;

    @Inject
    StateStore store;

    @Test
    void theLargestEscapedPollIsAcceptedAndItsFullSampleKept() throws Exception {
        String instance = "bound-" + System.nanoTime();
        long counter = membership.issueCounter(instance, "a", 0).value();
        assertTrue(membership.register(instance, "a", counter).ok());
        long session = membership.openSession(instance, "a").value();

        ObjectNode unknown = MAPPER.createObjectNode();
        for (int i = 0; i < ProxyCounters.MAX_UNKNOWN_KEYS; i++) {
            unknown.put(String.format("%04d", i) + "\u0001".repeat(ProxyCounters.MAX_KEY_CHARS - 4), Long.MAX_VALUE);
        }
        ObjectNode counters = MAPPER.createObjectNode();
        counters.putObject("targets").putObject("BLUE").put("held", Long.MAX_VALUE).put("holdTimeouts", 1).put("holdOverflows", 2);
        counters.putObject("refused").put("STRUCTURAL_FREEZE", 3);
        counters.putNull("refusedSince");
        counters.set("unknown", unknown);
        ObjectNode body = MAPPER.createObjectNode().put("instanceId", instance).put("incarnationId", "a").put("session", session).put("sampleCounter", 1)
                .put("appliedVersion", 0);
        body.putObject("applied").put("mode", "BLUE").put("frozen", false).put("rulesHash", "0".repeat(64)).put("rules", "\u0001".repeat(ControllerProtocol.MAX_RULES_BYTES));
        body.putObject("inFlight");
        body.set("counters", counters);

        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(bytes.length > 6 * ControllerProtocol.MAX_RULES_BYTES + 6 * 200 * 1_000, bytes.length + " bytes are escaped in full");
        assertTrue(bytes.length <= ControllerProtocol.MAX_POLL_BODY_BYTES);

        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + ControllerProtocol.POLL_PATH))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        HttpResponse<String> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());

        var sample = membership.latestCounters(instance);
        assertNotNull(sample);
        assertEquals(ProxyCounters.MAX_UNKNOWN_KEYS, sample.counters().unknown().size());
        assertEquals(Long.MAX_VALUE, sample.counters().targets().get("BLUE").held());
    }

    @Test
    void anUnchangedPollIsHeldWhileStableUntilTheVersionChangesAndAnsweredWithinTheDrainPollThen() throws Exception {
        var proxy = new PollingProxy();
        long version = proxy.poll(null).get(5, TimeUnit.SECONDS).version();
        var held = proxy.poll(version);
        assertThrows(TimeoutException.class, () -> held.get(2, TimeUnit.SECONDS));
        try {
            assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", Map.of(), Instant.now().plus(Duration.ofHours(1))));
            assertTrue(held.get(3, TimeUnit.SECONDS).version() > version, "the change of the version ends the poll at once");
        } finally {
            store.returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test", "test", Map.of());
        }
    }

    @Test
    void anUnchangedPollDuringADrainOrItsClosingIsAnsweredWithinTheDrainPoll() throws Exception {
        for (Instant deadline : new Instant[] {Instant.now().plus(Duration.ofHours(1)), Instant.now().minusSeconds(1)}) {
            assertTrue(store.compareAndSet(Mode.BLUE, Mode.DRAINING_TO_GREEN, "test", "test", Map.of(), deadline));
            try {
                var proxy = new PollingProxy();
                var current = proxy.poll(null).get(5, TimeUnit.SECONDS);
                assertEquals(deadline.isBefore(Instant.now()), current.closing());
                // the versions right after the change may still follow each other; the poll that returns the version it carried was held until the poll's own bound
                long sent = current.version();
                long elapsed = 0;
                for (int attempt = 0; attempt < 5; attempt++) {
                    long start = System.nanoTime();
                    var again = proxy.poll(sent).get(3, TimeUnit.SECONDS);
                    elapsed = System.nanoTime() - start;
                    if (again.version() == sent) {
                        break;
                    }
                    sent = again.version();
                }
                assertTrue(elapsed >= Duration.ofMillis(500).toNanos(), "an unchanged poll is held, not answered at once");
            } finally {
                store.returnFromDrain(Mode.DRAINING_TO_GREEN, Mode.BLUE, "test", "test", Map.of());
            }
        }
    }

    private record Desired(long version, boolean closing) {
    }

    /** A registered proxy that polls the real route of the controller. */
    private final class PollingProxy {
        private final String instance = "poll-" + System.nanoTime();
        private final long session;
        private long sample;

        PollingProxy() {
            long counter = membership.issueCounter(instance, "a", 0).value();
            assertTrue(membership.register(instance, "a", counter).ok());
            session = membership.openSession(instance, "a").value();
        }

        CompletableFuture<Desired> poll(Long appliedVersion) {
            ObjectNode body = MAPPER.createObjectNode().put("instanceId", instance).put("incarnationId", "a").put("session", session).put("sampleCounter", ++sample);
            if (appliedVersion != null) {
                body.put("appliedVersion", appliedVersion);
                body.putObject("applied").put("mode", "BLUE").put("frozen", false).put("rulesHash", "0".repeat(64)).put("rules", "");
            }
            body.putObject("inFlight");
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + ControllerProtocol.POLL_PATH))
                    .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
                assertEquals(200, response.statusCode(), response.body());
                try {
                    var node = MAPPER.readTree(response.body());
                    return new Desired(node.path("version").asLong(), node.path("closing").asBoolean());
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }
}
