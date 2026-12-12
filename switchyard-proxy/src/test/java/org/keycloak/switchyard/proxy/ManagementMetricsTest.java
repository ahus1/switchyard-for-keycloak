// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.state.ControllerMetrics;
import org.keycloak.switchyard.proxy.state.ProxyMembership;

@QuarkusTest
class ManagementMetricsTest {

    @ConfigProperty(name = "quarkus.management.port")
    int managementPort;

    @ConfigProperty(name = "quarkus.http.test-port")
    int publicPort;

    @Inject
    ProxyMembership membership;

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

    @Test
    void theControllerServesItsRoleMetricsAndNoProxyOnesAndItsGaugeCountsOnlyActiveProxiesWithoutContactAndNoIdentity() throws Exception {
        String body = get(managementPort, "/q/metrics").body();
        assertTrue(body.contains("switchyard_controller_proxies_disconnected"), body);
        assertFalse(body.contains("switchyard_proxy_applied"), body);

        var registry = new SimpleMeterRegistry();
        ControllerMetrics.register(registry, membership);
        var gauge = registry.get("switchyard.controller.proxies.disconnected").gauge();
        assertTrue(gauge.getId().getTags().isEmpty(), "no pod, incarnation or address tag");
        double before = gauge.value();

        String pod = "metrics-test-" + Instant.now().toEpochMilli();
        long counter = membership.issueCounter(pod, pod + "-i", 0).value();
        assertEquals(ProxyMembership.Outcome.OK, membership.register(pod, pod + "-i", counter).outcome());
        long session = membership.openSession(pod, pod + "-i").value();
        assertEquals(before, gauge.value(), "a proxy in contact is not disconnected");
        assertTrue(membership.report(pod, pod + "-i", session, 1, 0L, java.util.Map.of()).ok());

        assertEquals(List.of(), membership.disconnected().stream().filter(pod::equals).toList());
        assertEquals(ProxyMembership.Outcome.OK, membership.depart(pod, pod + "-i", counter).outcome());
        assertEquals(before, gauge.value(), "a departed proxy is not counted");
    }
}
