// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.NodeReport;

/** The node reports and their endpoint (R-CAP-12, R-CAP-15, D-171). */
@QuarkusTest
class NodeReportsTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static NodeReport report(ClusterName cluster, String node, long sentAt, CaptureState state) {
        return new NodeReport(cluster, node, state, 1000L, "kc", new NodeReport.View("v1", List.of(node)), List.of(),
                new NodeReport.Facts("1.0.0", "26.6.4", "key", 300L, Map.of(), List.of()), sentAt);
    }

    private final MutableClock clock = new MutableClock();
    private final NodeReports unit = new NodeReports(clock);

    @Test
    void storesAndReplacesPerNode() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));
        unit.put(report(ClusterName.BLUE, "n2", 10, CaptureState.SLEEPING));
        clock.now = clock.now.plusSeconds(1);
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));

        var entries = unit.reports(ClusterName.BLUE);
        assertEquals(2, entries.size());
        assertEquals(CaptureState.RECORDING, entries.get(0).report().captureState());
        assertEquals(clock.now, entries.get(0).receivedAt());
        assertEquals(CaptureState.SLEEPING, entries.get(1).report().captureState());
    }

    @Test
    void ignoresAnOlderReport() {
        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.SLEEPING));

        assertEquals(CaptureState.RECORDING, unit.reports(ClusterName.BLUE).get(0).report().captureState());
    }

    @Test
    void separatesClusters() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));
        unit.put(report(ClusterName.GREEN, "n1", 10, CaptureState.SLEEPING));

        assertEquals(1, unit.reports(ClusterName.BLUE).size());
        assertEquals(CaptureState.SLEEPING, unit.reports(ClusterName.GREEN).get(0).report().captureState());
    }

    @Test
    void nodeIsSilentAfterTwoRefreshIntervals() {
        unit.put(report(ClusterName.BLUE, "n1", 10, CaptureState.RECORDING));

        clock.now = clock.now.plus(2000, ChronoUnit.MILLIS);
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
        clock.now = clock.now.plus(1, ChronoUnit.MILLIS);
        assertTrue(unit.reports(ClusterName.BLUE).get(0).silent());

        unit.put(report(ClusterName.BLUE, "n1", 20, CaptureState.RECORDING));
        assertFalse(unit.reports(ClusterName.BLUE).get(0).silent());
    }

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @Inject
    NodeReports reports;

    @Inject
    ObjectMapper mapper;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> post(String body, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/q/switchyard/nodes")).POST(HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final String SECRET = "Bearer test-secret-at-least-32-bytes-long";

    private boolean stored(String node) {
        return reports.reports(ClusterName.BLUE).stream().anyMatch(e -> e.report().nodeName().equals(node));
    }

    @Test
    void answers401WithoutTheCorrectSecretAndKeepsNothing() throws Exception {
        String body = mapper.writeValueAsString(report(ClusterName.BLUE, "http-unauth", 1, CaptureState.RECORDING));

        assertEquals(401, post(body, null).statusCode());
        assertEquals(401, post(body, "Bearer wrong-secret-wrong-secret-wrong-secret").statusCode());
        assertFalse(stored("http-unauth"));
    }

    @Test
    void answers400ForInvalidReports() throws Exception {
        assertEquals(400, post("not json", SECRET).statusCode());
        assertEquals(400, post("{}", SECRET).statusCode());
        var blank = mapper.writeValueAsString(report(ClusterName.BLUE, " ", 1, CaptureState.RECORDING));
        assertEquals(400, post(blank, SECRET).statusCode());
        var noInterval = mapper.writeValueAsString(report(ClusterName.BLUE, "http-bad", 1, CaptureState.RECORDING)).replace("\"refreshIntervalMillis\":1000", "\"refreshIntervalMillis\":0");
        assertEquals(400, post(noInterval, SECRET).statusCode());
        assertFalse(stored("http-bad"));
    }

    @Test
    void storesAReportWithTheSecret() throws Exception {
        var response = post(mapper.writeValueAsString(report(ClusterName.BLUE, "http-ok", 1, CaptureState.RECORDING)), SECRET);

        assertEquals(204, response.statusCode());
        assertTrue(stored("http-ok"));
    }
}
