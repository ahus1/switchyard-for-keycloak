// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.StatusCode;
import org.keycloak.switchyard.proxy.state.StateStore;

/** The {@code writes} of the status JSON with a rules file (R-STA-18); it has its own application, so no capture change came before. */
@QuarkusTest
@TestProfile(StatusWritesTest.Own.class)
class StatusWritesTest {

    private static final Path RULES = Path.of("target", "status-writes-test-rules.yaml");

    public static class Own implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Files.createDirectories(RULES.getParent());
                Files.writeString(RULES, """
                        responses:
                          locked: {status: 423, message: custom frozen}
                        rules:
                          - path: /realms/{realm}/custom/{thing}
                            methods: [POST]
                            category: frozen
                            response: locked
                          - path: /realms/{realm}/open/{thing}
                            category: open
                        """);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return Map.of("switchyard.rules-file", RULES.toAbsolutePath().toString());
        }
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    StateStore modes;

    @Inject
    WriteStats writeStats;

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode status() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return mapper.readTree(response.body()).get("writes");
    }

    @Test
    void showsTheCountsSinceWakingAndTheRulesInEffect() throws Exception {
        JsonNode before = status();
        assertTrue(before.get("since").isNull(), "Switchyard has not woken since the proxy started");
        assertEquals(0, before.get("refused").size());

        modes.setCapture(CaptureState.RECORDING, "test");
        writeStats.refused(StatusCode.STRUCTURAL_FREEZE);
        writeStats.refused(StatusCode.STRUCTURAL_FREEZE);
        writeStats.refused(StatusCode.UMA_FREEZE);
        writeStats.unknown("POST /admin/realms/{realm}/my-extension/…");
        JsonNode after = status();
        assertEquals(2, after.get("refused").get("STRUCTURAL_FREEZE").asInt());
        assertEquals(1, after.get("refused").get("UMA_FREEZE").asInt());
        assertEquals(modes.current().captureChangedAt(), Instant.parse(after.get("since").asText()));
        assertEquals(1, after.get("unknown").get("POST /admin/realms/{realm}/my-extension/…").asInt());

        JsonNode rules = after.get("rules");
        assertEquals(RULES.toAbsolutePath().toString(), rules.get("path").asText());
        assertEquals(WriteRules.read(RULES).sha256(), rules.get("sha256").asText());
        assertFalse(rules.get("loadedAt").isNull());
        assertEquals(2, rules.get("rules").size());
        JsonNode custom = rules.get("rules").get(0);
        assertEquals("POST /realms/{realm}/custom/{thing}", custom.get("name").asText());
        assertEquals("FROZEN", custom.get("category").asText());
        assertEquals(423, custom.get("response").get("status").asInt());
        assertEquals("custom frozen", custom.get("response").get("message").asText());
        assertFalse(custom.get("response").has("body"));
        assertFalse(rules.get("rules").get(1).has("response"));
    }
}
