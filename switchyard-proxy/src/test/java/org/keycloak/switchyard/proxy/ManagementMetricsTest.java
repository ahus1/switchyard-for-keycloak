// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import io.quarkus.test.junit.QuarkusTest;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ManagementMetricsTest {

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.http.test-port")
    int publicPort;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void metricsAreServedWithoutTheSecretAndWithoutHttpServerMetrics() throws Exception {
        get(publicPort, "/realms/master");
        get(managementPort, "/q/health/live");
        var response = get(managementPort, "/q/metrics");
        assertEquals(200, response.statusCode());
        String body = response.body();
        assertTrue(body.contains("jvm_memory_used_bytes"), body);
        assertTrue(body.contains("switchyard_mode{state=\"BLUE\"}"), body);
        assertTrue(body.contains("switchyard_build_info{"), body);
        assertTrue(body.contains("switchyard_cluster_ready{cluster=\"BLUE\",state=\"ready\"}"), body);
        assertFalse(body.contains("http_server_requests"), body);
    }
}
