// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.e2e.SharedEnvironment.TIMEOUT;
import static org.keycloak.switchyard.e2e.SharedEnvironment.createUser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.keycloak.switchyard.e2e.SharedEnvironment.TestUser;

/**
 * A login while recording yields one trace from the Keycloak request through the proxy to the apply on the other cluster (D-82).
 */
class TracingIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final List<String> HOPS = List.of("switchyard dispatch", "switchyard ingest", "switchyard deliver", "switchyard apply");

    private static SwitchyardEnvironment environment;

    @RegisterExtension
    static final Diagnostics DIAGNOSTICS = new Diagnostics(SharedEnvironment::diagnostics);

    @BeforeAll
    static void start() {
        environment = SharedEnvironment.get();
    }

    @Test
    void loginIsTracedFromRequestToApply() {
        ProxyNode proxy = environment.proxy();
        assertEquals("BLUE", proxy.status().get("mode").asText());
        TestUser user = createUser(environment.blueNode());
        long startMicros = System.currentTimeMillis() * 1000;
        JsonNode tokens = new Browser(proxy.publicUrl(), proxy.publicUrl())
                .login(user.username(), user.password(), environment.secrets().clientSecret());
        String sid = Browser.claims(tokens.get("refresh_token").asText()).get("sid").asText();

        Trace trace = awaitTrace(startMicros);
        Map<String, JsonNode> hops = new HashMap<>();
        for (String hop : HOPS) {
            hops.put(hop, trace.single(hop));
        }

        JsonNode dispatch = hops.get("switchyard dispatch");
        assertEquals("keycloak-blue", trace.service(dispatch));
        JsonNode request = trace.parent(dispatch);
        assertNotNull(request, "the dispatch is a child of the Keycloak request's span");
        assertEquals("keycloak-blue", trace.service(request));
        assertTrue(trace.isAncestor(dispatch, hops.get("switchyard ingest")), "dispatch → ingest");
        assertTrue(trace.isAncestor(hops.get("switchyard ingest"), hops.get("switchyard deliver")), "ingest → deliver");
        assertTrue(trace.isAncestor(hops.get("switchyard deliver"), hops.get("switchyard apply")), "deliver → apply");
        assertEquals("switchyard-proxy", trace.service(hops.get("switchyard ingest")));
        assertEquals("switchyard-proxy", trace.service(hops.get("switchyard deliver")));
        assertEquals("keycloak-green", trace.service(hops.get("switchyard apply")));

        String batchId = tag(dispatch, "switchyard.batch.id");
        assertNotNull(batchId);
        for (JsonNode span : hops.values()) {
            String name = span.get("operationName").asText();
            assertEquals(batchId, tag(span, "switchyard.batch.id"), name);
            assertEquals(SwitchyardEnvironment.REALM, tag(span, "switchyard.realm"), name);
            assertEquals("BLUE", tag(span, "switchyard.source"), name);
            assertEquals("GREEN", tag(span, "switchyard.target"), name);
            assertNotNull(tag(span, "switchyard.source_version"), name);
            assertTrue(tag(span, "switchyard.items").contains("SESSION_SYNC=1"), name + ": " + tag(span, "switchyard.items"));
            assertEquals("true", tag(span, "switchyard.guarded"), name);
        }
        assertEquals("sent", tag(dispatch, "switchyard.outcome"));
        // The ingestion delivers right away and reports the delivery's outcome unless the delivery takes longer than its wait.
        assertTrue(List.of("applied", "queued").contains(tag(hops.get("switchyard ingest"), "switchyard.outcome")));
        assertEquals("applied", tag(hops.get("switchyard deliver"), "switchyard.outcome"));
        assertEquals("applied", tag(hops.get("switchyard apply"), "switchyard.outcome"));
        String seqId = tag(hops.get("switchyard ingest"), "switchyard.seq_id");
        assertNotNull(seqId);
        assertEquals(seqId, tag(hops.get("switchyard deliver"), "switchyard.seq_id"));

        // R-TRC-4: no user or session ID in any of switchyard's attributes.
        for (JsonNode span : trace.spans()) {
            if (!span.get("operationName").asText().startsWith("switchyard ")) {
                continue;
            }
            for (JsonNode tag : span.get("tags")) {
                String value = tag.get("value").asText();
                assertFalse(value.contains(user.id()) || value.contains(sid), span.get("operationName").asText() + " " + tag);
            }
        }
    }

    /** Waits until Jaeger has the login's trace with all its hops, as the services export in batches. */
    private Trace awaitTrace(long startMicros) {
        AtomicReference<Trace> found = new AtomicReference<>();
        Await.until(TIMEOUT, "the login's trace in Jaeger", () -> {
            JsonNode traces = query("/api/traces?service=keycloak-blue&limit=50&start=" + startMicros + "&operation="
                    + URLEncoder.encode("switchyard dispatch", StandardCharsets.UTF_8));
            for (JsonNode candidate : traces.path("data")) {
                Trace trace = new Trace(query("/api/traces/" + candidate.get("traceID").asText()).get("data").get(0));
                JsonNode dispatch = trace.first("switchyard dispatch");
                if (dispatch != null && tag(dispatch, "switchyard.items").contains("SESSION_SYNC")
                        && HOPS.stream().allMatch(hop -> trace.first(hop) != null)) {
                    found.set(trace);
                    return true;
                }
            }
            return false;
        });
        return found.get();
    }

    private static JsonNode query(String path) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(environment.jaegerUrl() + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return JSON.createObjectNode();
            }
            assertEquals(200, response.statusCode(), response.body());
            return JSON.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String tag(JsonNode span, String key) {
        for (JsonNode tag : span.get("tags")) {
            if (key.equals(tag.get("key").asText())) {
                return tag.get("value").asText();
            }
        }
        return null;
    }

    /** A trace in the format of Jaeger's query API. */
    private record Trace(JsonNode json) {

        List<JsonNode> spans() {
            return json.get("spans").valueStream().toList();
        }

        JsonNode first(String operation) {
            return spans().stream().filter(span -> operation.equals(span.get("operationName").asText())).findFirst().orElse(null);
        }

        JsonNode single(String operation) {
            List<JsonNode> matching = spans().stream().filter(span -> operation.equals(span.get("operationName").asText())).toList();
            assertEquals(1, matching.size(), operation);
            return matching.getFirst();
        }

        String service(JsonNode span) {
            return json.get("processes").get(span.get("processID").asText()).get("serviceName").asText();
        }

        JsonNode parent(JsonNode span) {
            for (JsonNode reference : span.path("references")) {
                if ("CHILD_OF".equals(reference.get("refType").asText())) {
                    String id = reference.get("spanID").asText();
                    return spans().stream().filter(candidate -> id.equals(candidate.get("spanID").asText())).findFirst().orElse(null);
                }
            }
            return null;
        }

        boolean isAncestor(JsonNode ancestor, JsonNode span) {
            for (JsonNode current = parent(span); current != null; current = parent(current)) {
                if (ancestor.get("spanID").asText().equals(current.get("spanID").asText())) {
                    return true;
                }
            }
            return false;
        }
    }
}
