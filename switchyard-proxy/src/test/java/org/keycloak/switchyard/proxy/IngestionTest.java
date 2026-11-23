// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.keycloak.switchyard.proxy.TestBodies.BODY;
import static org.keycloak.switchyard.proxy.TestBodies.NONCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.DeliveryOutcome;
import org.keycloak.switchyard.common.IngestResponse;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;

@QuarkusTest
class IngestionTest {

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    SwitchyardEventStore store;

    @Inject
    StateStore modes;

    @Inject
    ObjectMapper mapper;

    @Inject
    InMemorySpanExporter spans;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> post(String authorization, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String envelope(ClusterName source) throws Exception {
        return envelope(source, null);
    }

    private String envelope(ClusterName source, Boolean resync) throws Exception {
        return mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(), source, "26.6.4",
                "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), null, List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY)), resync, null));
    }

    private long pending(ClusterName target) {
        return store.stats(target).pending();
    }

    @Test
    void acceptsBatchesFromBothClustersInEveryMode() throws Exception {
        long last = 0;
        for (Mode mode : Mode.values()) {
            for (ClusterName source : ClusterName.values()) {
                Mode before = modes.current().mode();
                assertTrue(modes.compareAndSet(before, mode, "test"));
                long pendingBefore = pending(source.peer());
                long othersBefore = pending(source);

                var response = post(SECRET, envelope(source));

                assertEquals(202, response.statusCode(), mode + " " + source);
                IngestResponse body = mapper.readValue(response.body(), IngestResponse.class);
                assertTrue(body.seqId() > last, "seqId must strictly increase");
                last = body.seqId();
                assertEquals(DeliveryOutcome.QUEUED, body.outcome());
                assertEquals(pendingBefore + 1, pending(source.peer()));
                assertEquals(othersBefore + (mode.draining() ? 1 : 0), pending(source), "the echo of the logout while draining (R-PRX-27)");
            }
        }
        modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
    }

    @Test
    void recordsNoSpanWhileTracingIsDisabled() throws Exception {
        spans.reset();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/events"))
                .header("Content-Type", "application/json")
                .header("Authorization", SECRET)
                .header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .POST(HttpRequest.BodyPublishers.ofString(envelope(ClusterName.BLUE))).build();

        assertEquals(202, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());

        assertTrue(spans.getFinishedSpanItems().isEmpty());
    }

    @Test
    void rejectsMissingOrWrongSecretAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        for (String authorization : new String[] {null, "", "Bearer wrong", "test-secret-at-least-32-bytes-long", "Basic dGVzdC1zZWNyZXQtYXQtbGVhc3QtMzItYnl0ZXMtbG9uZw=="}) {
            assertEquals(401, post(authorization, envelope(ClusterName.BLUE)).statusCode(), String.valueOf(authorization));
        }
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void rejectsMalformedEnvelopesAndUnknownClustersAndStoresNothing() throws Exception {
        long blue = pending(ClusterName.BLUE);
        long neu = pending(ClusterName.GREEN);
        String valid = envelope(ClusterName.BLUE);
        String[] bodies = {
                "",
                "not json",
                "[]",
                "{}",
                valid.replace("\"BLUE\"", "\"OTHER\""),
                valid.replace("\"BLUE\"", "null"),
                valid.replace("\"schemaVersion\":3", "\"schemaVersion\":1"),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\",", ""),
                valid.replaceAll("\"sourceVersion\":\"[^\"]*\"", "\"sourceVersion\":\"\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\"", "\"batchId\":\"nope\""),
                valid.replaceAll("\"batchId\":\"[^\"]*\",", ""),
                valid.replace("\"realm\":\"master\"", "\"realm\":\"\""),
                valid.replace("\"userIds\":[\"u1\"],", ""),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[\"s1\",null]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":null"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[{\"nonce\":\"n\",\"body\":\"b\"}]"),
                valid.replaceAll("\"items\":.*\\}\\]", "\"items\":[null]"),
                valid.replaceAll("\"body\":\"[^\"]*\"", "\"body\":\"not base64!\""),
        };
        for (String body : bodies) {
            assertEquals(400, post(SECRET, body).statusCode(), body);
        }
        String withKeys = mapper.writeValueAsString(new SwitchyardBatch(SwitchyardBatch.SCHEMA_VERSION, UUID.randomUUID(),
                ClusterName.BLUE, "26.6.4", "0123456789abcdef", "master", 1L, List.of("u1"), List.of("s1"), List.of("h1"),
                List.of(SwitchyardItem.of(new SessionLogout("s1", "u1"), NONCE, BODY)), null, null));
        assertEquals(400, post(SECRET, withKeys.replace("[\"h1\"]", "[\"h1\",null]")).statusCode());
        assertEquals(blue, pending(ClusterName.BLUE));
        assertEquals(neu, pending(ClusterName.GREEN));
    }

    @Test
    void acceptsAbsentOrEmptySessionIds() throws Exception {
        String valid = envelope(ClusterName.BLUE);
        for (String body : new String[] {
                valid.replace("\"sessionIds\":[\"s1\"],", ""),
                valid.replace("\"sessionIds\":[\"s1\"]", "\"sessionIds\":[]")}) {
            long before = pending(ClusterName.GREEN);
            assertEquals(202, post(SECRET, body).statusCode(), body);
            assertEquals(before + 1, pending(ClusterName.GREEN));
        }
    }

    @Test
    void acceptsAResyncBatchOnlyInTheModeOfItsSource() throws Exception {
        try {
            for (Mode mode : Mode.values()) {
                for (ClusterName source : ClusterName.values()) {
                    assertTrue(modes.compareAndSet(modes.current().mode(), mode, "test"));
                    long before = pending(source.peer());
                    boolean allowed = mode.name().equals(source.name());

                    var response = post(SECRET, envelope(source, true));

                    assertEquals(allowed ? 202 : 409, response.statusCode(), mode + " " + source);
                    if (!allowed) {
                        Refusals.assertRefusal(response, 409, StatusCode.RESYNC_WRONG_MODE, "is accepted only in mode " + source, "resync again once the mode is " + source);
                    }
                    assertEquals(allowed ? before + 1 : before, pending(source.peer()), mode + " " + source);
                }
            }
        } finally {
            modes.compareAndSet(modes.current().mode(), Mode.BLUE, "test");
        }
    }
}
