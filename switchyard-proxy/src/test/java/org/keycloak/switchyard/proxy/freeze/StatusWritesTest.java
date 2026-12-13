// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.freeze;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.keycloak.switchyard.proxy.state.ProxyCounters;
import org.keycloak.switchyard.proxy.state.ProxyMembership;

/** The {@code writes} of the status JSON with a rules file and the counts that proxies report (R-STA-18, R-STA-19, R-PRX-21, R-PRX-22); it has its own application, so no proxy came before. */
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

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    ProxyMembership membership;

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode root() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/status"))
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long").build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return mapper.readTree(response.body());
    }

    private JsonNode status() throws Exception {
        return root().get("writes");
    }

    private JsonNode proxy(String instance) throws Exception {
        for (JsonNode p : root().path("controller").path("proxies")) {
            if (p.get("instanceId").asText().equals(instance)) {
                return p;
            }
        }
        throw new AssertionError("no proxy " + instance);
    }

    private String page() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/?view=diagnostics")).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private final java.util.Map<String, Long> registrations = new java.util.HashMap<>();

    private long register(String instance, String incarnation) {
        long counter = membership.issueCounter(instance, incarnation, registrations.getOrDefault(instance, 0L)).value();
        var registered = membership.register(instance, incarnation, counter);
        assertTrue(registered.ok(), registered.toString());
        registrations.put(instance, registered.value());
        return registered.value();
    }

    private void report(String instance, String incarnation, long sample, ProxyCounters counters) {
        long session = membership.openSession(instance, incarnation).value();
        assertTrue(membership.report(instance, incarnation, session, sample, 0L, null, Map.of(), counters).ok());
    }

    @Test
    void showsTheLatestCountsOfEachProxyWithTheirFreshnessAndNoCountsOfNoProxy() throws Exception {
        assertNull(status().get("unknown"), "no proxy reported: no unknown write count, not an empty one");
        for (JsonNode target : root().get("targets")) {
            assertTrue(target.get("held").isNull(), "no proxy reported: the hold counts are unavailable, not zero");
        }

        String one = "writes-one-" + System.nanoTime();
        String two = "writes-two-" + System.nanoTime();
        long registration = register(one, "a");
        register(two, "a");
        assertEquals("UNAVAILABLE", proxy(one).get("counters").get("availability").asText());
        assertFalse(proxy(one).get("counters").has("unknown"));
        assertNull(status().get("unknown"));

        Instant wokeOne = Instant.parse("2026-01-01T10:00:00Z");
        report(one, "a", 1, new ProxyCounters(Map.of("BLUE", new ProxyCounters.Target(3, 1, 2), "GREEN", new ProxyCounters.Target(0, 0, 0)),
                Map.of("STRUCTURAL_FREEZE", 2L, "UMA_FREEZE", 1L), wokeOne, Map.of("POST /admin/realms/{realm}/my-extension/…", 1L, "other", 4L)));
        report(two, "a", 1, new ProxyCounters(Map.of("BLUE", new ProxyCounters.Target(5, 0, 0)), Map.of("STRUCTURAL_FREEZE", 7L), Instant.parse("2026-01-01T10:05:00Z"),
                Map.of("POST /admin/realms/{realm}/my-extension/…", 2L)));

        JsonNode counters = proxy(one).get("counters");
        assertEquals("CURRENT", counters.get("availability").asText());
        assertEquals(3, counters.get("targets").get("BLUE").get("held").asInt());
        assertEquals(2, counters.get("targets").get("BLUE").get("holdOverflows").asInt());
        assertEquals(2, counters.get("refused").get("STRUCTURAL_FREEZE").asInt());
        assertEquals("2026-01-01T10:00:00Z", counters.get("refusedSince").asText());
        assertEquals(7, proxy(two).get("counters").get("refused").get("STRUCTURAL_FREEZE").asInt(), "each proxy's refusals stay its own");

        JsonNode writes = status();
        assertEquals(3, writes.get("unknown").get("POST /admin/realms/{realm}/my-extension/…").asInt(), "unknown writes add up per key since each proxy started");
        assertEquals(4, writes.get("unknown").get("other").asInt());
        assertFalse(writes.has("refused"), "refusals of different wake periods are not added up");
        assertEquals(8, root().get("targets").get("BLUE").get("held").asInt());
        assertEquals(1, root().get("targets").get("BLUE").get("holdTimeouts").asInt());
        String html = page();
        assertTrue(html.contains("<th>Held for BLUE</th><th>Hold timeouts for BLUE</th><th>Hold overflows for BLUE</th>"), html);
        assertTrue(html.matches("(?s).*<tr><td>1</td><td>current</td><td>\\d+ s</td><td>3</td><td>5</td><td>3</td><td>1</td><td>2</td><td>0</td><td>0</td><td>0</td></tr>.*"), html);
        assertTrue(html.matches("(?s).*<tr><td>2</td><td>current</td><td>\\d+ s</td><td>7</td><td>2</td><td>5</td><td>0</td><td>0</td><td>unavailable</td><td>unavailable</td><td>unavailable</td></tr>.*"), html);
        assertFalse(html.contains(one) || html.contains(two) || html.contains("STRUCTURAL_FREEZE"), html);
        assertFalse(html.contains("my-extension"), html);

        assertTrue(membership.depart(one, "a", registration).ok());
        JsonNode stale = proxy(one).get("counters");
        assertEquals("STALE", stale.get("availability").asText(), "a proxy that left shows the counts it last reported");
        assertEquals(3, stale.get("targets").get("BLUE").get("held").asInt());
        assertTrue(stale.has("ageMillis") && stale.has("sampledAt"));

        // a restarted proxy counts from zero and shows nothing of its earlier incarnation until it reports
        register(two, "b");
        assertEquals("UNAVAILABLE", proxy(two).get("counters").get("availability").asText());
        assertEquals(1, status().get("unknown").get("POST /admin/realms/{realm}/my-extension/…").asInt());
        assertTrue(page().contains("<td>unavailable</td><td>unavailable</td><td>unavailable</td>"), "no report is shown as unavailable, not as zero");
        var overview = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(overview.contains("Write counts: 1 proxies have not reported and 1 show the counts they last reported"), overview);
        assertTrue(overview.contains("Historical observation: the proxies that reported counted 5 unknown writes"), overview);
        assertFalse(overview.contains(one) || overview.contains(two) || overview.contains("<th>Held for BLUE</th>"), overview);
    }

    @Test
    void showsTheRulesInEffect() throws Exception {
        JsonNode after = status();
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
