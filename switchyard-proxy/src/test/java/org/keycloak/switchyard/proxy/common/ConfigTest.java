// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.keycloak.switchyard.proxy.ingestion.CaptureMonitor;

public class ConfigTest {

    public static final Map<String, String> REQUIRED = Map.of(
            "switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret",
            "switchyard.clusters.blue.url", "http://blue:8080",
            "switchyard.clusters.green.url", "http://green:8080");

    public static SwitchyardConfig map(Map<String, String> properties) {
        var withRole = new java.util.HashMap<>(properties);
        withRole.putIfAbsent("switchyard.role", "controller");
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .addDiscoveredConverters()
                .withMapping(SwitchyardConfig.class)
                .withSources(new io.smallrye.config.PropertiesConfigSource(withRole, "test", 100))
                .build();
        return config.getConfigMapping(SwitchyardConfig.class);
    }

    @Test
    void selectsTheClustersWithAnHttpUrl() {
        assertEquals(java.util.List.of(org.keycloak.switchyard.common.ClusterName.BLUE, org.keycloak.switchyard.common.ClusterName.GREEN),
                CaptureMonitor.insecureClusters(map(REQUIRED)));
        var properties = new java.util.HashMap<>(REQUIRED);
        properties.put("switchyard.clusters.blue.url", "https://blue:8443");
        assertEquals(java.util.List.of(org.keycloak.switchyard.common.ClusterName.GREEN), CaptureMonitor.insecureClusters(map(properties)));
    }

    @Test
    void defaults() {
        SwitchyardConfig config = map(REQUIRED);
        assertEquals(Mode.BLUE, config.initialMode());
        assertEquals(Duration.ofMillis(200), config.forwardTimeout());
        assertEquals(64 * 1024, config.tokenBodyLimit().asLongValue());
        assertEquals(8, config.delivery().concurrency());
        assertEquals(Duration.ofMinutes(2), config.connection().maxLifetime());
        assertEquals(Duration.ofSeconds(2), config.hold().timeout());
        assertEquals(1000, config.hold().maxRequests());
        assertEquals(100_000, config.drain().maxBacklog());
        assertEquals(URI.create("http://blue:8080"), config.clusters().blueCluster().url());
        assertEquals(URI.create("http://green:8080"), config.clusters().greenCluster().url());
        assertTrue(config.trustedProxies().isEmpty());
        assertEquals(SwitchyardConfig.ProxyHeaders.FORWARDED, config.proxyHeaders());
        assertEquals("data", config.state().directory());
        assertTrue(config.state().enabled());
        assertEquals(2L * 1024 * 1024 * 1024, config.queue().maxSize().asLongValue());
        assertEquals(64L * 1024 * 1024, config.queue().memorySize().asLongValue());
        assertEquals(java.util.Optional.of("spill"), config.queue().spillDirectory());
    }

    @Test
    void refusesUnknownAndRemovedOptions() {
        var valid = UnknownOptions.validNames();
        assertTrue(valid.containsAll(Set.of("switchyard.secret", "switchyard.clusters.blue.url", "switchyard.delivery.concurrency",
                "switchyard.state.enabled", "switchyard.connection.max-lifetime")));
        assertTrue(UnknownOptions.check(Set.of("switchyard.secret", "%test.switchyard.state.enabled", "switchyard.trusted-proxies[0]", "quarkus.http.port"),
                Set.of("SWITCHYARD_SECRET", "SWITCHYARD_CLUSTERS_BLUE_URL", "PATH"), valid).isEmpty());
        // Kubernetes service links for Services named switchyard and switchyard-proxy
        assertTrue(UnknownOptions.check(Set.of(), Set.of("SWITCHYARD_SERVICE_HOST", "SWITCHYARD_PORT", "SWITCHYARD_PROXY_SERVICE_PORT_HTTPS",
                "SWITCHYARD_PROXY_PORT_9000_TCP_ADDR", "SWITCHYARD_PROXY_PORT_8443_TCP"), valid).isEmpty());

        assertEquals(List.of("Unknown option switchyard.delivery.concurrenzy; did you mean switchyard.delivery.concurrency?"),
                UnknownOptions.check(Set.of("switchyard.delivery.concurrenzy"), Set.of(), valid));
        assertEquals(List.of("Unknown environment variable SWITCHYARD_DELIVERY_CONCURRENZY; did you mean SWITCHYARD_DELIVERY_CONCURRENCY?"),
                UnknownOptions.check(Set.of(), Set.of("SWITCHYARD_DELIVERY_CONCURRENZY"), valid));

        var removed = UnknownOptions.check(Set.of("switchyard.clusters.blue.management-url"), Set.of("SWITCHYARD_CLUSTERS_GREEN_MANAGEMENT_URL"), valid);
        assertEquals(2, removed.size(), removed.toString());
        var renamed = UnknownOptions.check(Set.of("switchyard.trusted-proxy-headers"), Set.of("SWITCHYARD_TRUSTED_PROXY_HEADERS"), valid);
        assertEquals(2, renamed.size(), renamed.toString());
        assertTrue(renamed.get(0).startsWith("The option switchyard.trusted-proxy-headers was removed; ") && renamed.get(0).contains("switchyard.proxy-headers"), renamed.get(0));
        assertTrue(renamed.get(1).contains("SWITCHYARD_TRUSTED_PROXY_HEADERS") && renamed.get(1).contains("switchyard.proxy-headers"), renamed.get(1));
        assertTrue(removed.get(0).startsWith("The option switchyard.clusters.blue.management-url was removed; ")
                && removed.get(0).contains("switchyard.clusters.blue.url"), removed.get(0));
        assertTrue(removed.get(1).contains("SWITCHYARD_CLUSTERS_GREEN_MANAGEMENT_URL") && removed.get(1).contains("switchyard.clusters.green.url"), removed.get(1));

        assertEquals(2, UnknownOptions.check(Set.of("switchyard.secrett", "switchyard.hold.timout"), Set.of(), valid).size());
    }

    @Test
    void overrides() {
        var properties = new java.util.HashMap<>(REQUIRED);
        properties.put("switchyard.initial-mode", "GREEN");
        properties.put("switchyard.forward-timeout", "150ms");
        properties.put("switchyard.delivery.concurrency", "3");
        properties.put("switchyard.token-body-limit", "16K");
        properties.put("switchyard.hold.timeout", "500ms");
        properties.put("switchyard.hold.max-requests", "10");
        properties.put("switchyard.drain.max-backlog", "5000");
        properties.put("switchyard.trusted-proxies", "10.0.0.1,fd00::/8");
        properties.put("switchyard.proxy-headers", "xforwarded");
        SwitchyardConfig config = map(properties);
        assertEquals(Mode.GREEN, config.initialMode());
        assertEquals(Duration.ofMillis(150), config.forwardTimeout());
        assertEquals(3, config.delivery().concurrency());
        assertEquals(16 * 1024, config.tokenBodyLimit().asLongValue());
        assertEquals(Duration.ofMillis(500), config.hold().timeout());
        assertEquals(10, config.hold().maxRequests());
        assertEquals(5000, config.drain().maxBacklog());
        assertEquals(java.util.List.of("10.0.0.1", "fd00::/8"), config.trustedProxies().orElseThrow());
        assertEquals(SwitchyardConfig.ProxyHeaders.XFORWARDED, config.proxyHeaders());
    }
}
