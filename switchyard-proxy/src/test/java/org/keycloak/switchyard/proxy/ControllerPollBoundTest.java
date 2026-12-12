// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.state.ControllerProtocol;
import org.keycloak.switchyard.proxy.state.ProxyCounters;
import org.keycloak.switchyard.proxy.state.ProxyMembership;

/** The controller's poll route takes the largest valid poll, whose rules text and 1001 keys are all escaped as six characters each, and keeps its counts (R-STA-18, D-319). */
@QuarkusTest
class ControllerPollBoundTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    ProxyMembership membership;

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
}
