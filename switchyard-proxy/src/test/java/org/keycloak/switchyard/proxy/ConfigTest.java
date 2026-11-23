// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigTest {

    static final Map<String, String> REQUIRED = Map.of(
            "switchyard.secret", "s3cret-s3cret-s3cret-s3cret-s3cret",
            "switchyard.clusters.blue.url", "http://blue:8080",
            "switchyard.clusters.green.url", "http://green:8080");

    static SwitchyardConfig map(Map<String, String> properties) {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .addDiscoveredConverters()
                .withMapping(SwitchyardConfig.class)
                .withSources(new io.smallrye.config.PropertiesConfigSource(properties, "test", 100))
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
        assertEquals(URI.create("http://blue:8080"), config.clusters().blueCluster().url());
        assertEquals(URI.create("http://green:8080"), config.clusters().greenCluster().url());
        assertTrue(config.trustedProxies().isEmpty());
        assertEquals(SwitchyardConfig.TrustedProxyHeaders.FORWARDED, config.trustedProxyHeaders());
        assertEquals("data", config.state().directory());
        assertTrue(config.state().enabled());
    }

    @Test
    void acceptsTheDeprecatedManagementUrl() {
        assertTrue(map(REQUIRED).clusters().blueCluster().managementUrl().isEmpty());
        var properties = new java.util.HashMap<>(REQUIRED);
        properties.put("switchyard.clusters.blue.management-url", "http://blue:9000");
        assertEquals(URI.create("http://blue:9000"), map(properties).clusters().blueCluster().managementUrl().orElseThrow());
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
        properties.put("switchyard.trusted-proxies", "10.0.0.1,fd00::/8");
        properties.put("switchyard.trusted-proxy-headers", "xforwarded");
        SwitchyardConfig config = map(properties);
        assertEquals(Mode.GREEN, config.initialMode());
        assertEquals(Duration.ofMillis(150), config.forwardTimeout());
        assertEquals(3, config.delivery().concurrency());
        assertEquals(16 * 1024, config.tokenBodyLimit().asLongValue());
        assertEquals(Duration.ofMillis(500), config.hold().timeout());
        assertEquals(10, config.hold().maxRequests());
        assertEquals(java.util.List.of("10.0.0.1", "fd00::/8"), config.trustedProxies().orElseThrow());
        assertEquals(SwitchyardConfig.TrustedProxyHeaders.XFORWARDED, config.trustedProxyHeaders());
    }
}
