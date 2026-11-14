// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigTest {

    static final Map<String, String> REQUIRED = Map.of(
            "switchyard.secret", "s3cret",
            "switchyard.clusters.old.url", "http://old:8080",
            "switchyard.clusters.old.management-url", "http://old:9000",
            "switchyard.clusters.new.url", "http://new:8080",
            "switchyard.clusters.new.management-url", "http://new:9000");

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
    void defaults() {
        SwitchyardConfig config = map(REQUIRED);
        assertEquals(Mode.OLD, config.initialMode());
        assertEquals(Duration.ofMillis(200), config.forwardTimeout());
        assertEquals(64 * 1024, config.tokenBodyLimit().asLongValue());
        assertEquals(8, config.delivery().concurrency());
        assertEquals(URI.create("http://old:8080"), config.clusters().oldCluster().url());
        assertEquals(URI.create("http://old:9000"), config.clusters().oldCluster().managementUrl());
        assertEquals(URI.create("http://new:8080"), config.clusters().newCluster().url());
        assertEquals(URI.create("http://new:9000"), config.clusters().newCluster().managementUrl());
    }

    @Test
    void overrides() {
        var properties = new java.util.HashMap<>(REQUIRED);
        properties.put("switchyard.initial-mode", "NEW");
        properties.put("switchyard.forward-timeout", "150ms");
        properties.put("switchyard.delivery.concurrency", "3");
        properties.put("switchyard.token-body-limit", "16K");
        SwitchyardConfig config = map(properties);
        assertEquals(Mode.NEW, config.initialMode());
        assertEquals(Duration.ofMillis(150), config.forwardTimeout());
        assertEquals(3, config.delivery().concurrency());
        assertEquals(16 * 1024, config.tokenBodyLimit().asLongValue());
    }
}
