// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.proxy.TestIngest;
import org.keycloak.switchyard.proxy.queue.SwitchyardEventStore;
import org.keycloak.switchyard.proxy.routing.RoutingDecisions;

/** The ingestion span of a batch that arrives with a {@code traceparent}, with Quarkus' tracing enabled (R-TRC-2). */
@QuarkusTest
@TestProfile(TracingTest.Profile.class)
class TracingTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.otel.sdk.disabled", "false", "quarkus.otel.simple", "true", "quarkus.otel.metrics.exporter", "none");
        }
    }

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CALLER_SPAN_ID = "00f067aa0ba902b7";

    @ConfigProperty(name = "quarkus.http.test-port")
    int controllerPort;

    @Inject
    InMemorySpanExporter spans;

    @Inject
    ObjectMapper mapper;

    @Inject
    RoutingDecisions decisions;

    @Inject
    ReadinessMonitor readiness;

    @Inject
    SwitchyardEventStore store;

    @Test
    void recordsTheIngestSpanUnderTheReceivedTraceparent() throws Exception {
        String epoch = TestIngest.establish(decisions, readiness, 18081, 18082);
        spans.reset();
        SwitchyardBatch batch = new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L,
                List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY, null, null)), null, null, epoch, null);

        var response = HttpClient.newHttpClient().send(TestIngest.admitted(HttpRequest.newBuilder(URI.create("http://localhost:" + controllerPort + "/q/switchyard/events")), store, ClusterName.BLUE)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer test-secret-at-least-32-bytes-long")
                .header("traceparent", "00-" + TRACE_ID + "-" + CALLER_SPAN_ID + "-01")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(batch))).build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        List<SpanData> ingest = spans.getFinishedSpanItems().stream().filter(s -> s.getName().equals("switchyard ingest")).toList();
        assertEquals(1, ingest.size());
        assertEquals(TRACE_ID, ingest.getFirst().getTraceId());
        assertEquals(CALLER_SPAN_ID, ingest.getFirst().getParentSpanId());
        assertEquals("queued", ingest.getFirst().getAttributes().get(Tracing.OUTCOME));
        assertTrue(ingest.getFirst().getAttributes().get(Tracing.SEQ_ID) > 0);
    }
}
