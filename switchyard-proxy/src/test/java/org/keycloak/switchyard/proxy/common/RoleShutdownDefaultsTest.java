// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import java.util.ServiceLoader;

import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

/** Each role's shutdown delay and timeout, which an operator's setting of either overrides on its own (R-PRX-145, R-PRX-50, D-354). */
class RoleShutdownDefaultsTest {

    // the application.properties of the proxy, at its ordinal
    private static final Map<String, String> APPLICATION = Map.of("%dev.quarkus.shutdown.delay", "0s", "%test.quarkus.shutdown.delay", "0s");

    private static SmallRyeConfig read(String profile, Map<String, String> properties) {
        var builder = new SmallRyeConfigBuilder().addDefaultInterceptors().withSources(new RoleShutdownDefaults())
                .withSources(new PropertiesConfigSource(APPLICATION, "application", 250))
                .withSources(new PropertiesConfigSource(properties, "operator", 300));
        if (profile != null) {
            builder.withProfile(profile);
        }
        return builder.build();
    }

    private static Map<String, String> role(String role, String... more) {
        var properties = new HashMap<String, String>();
        properties.put("switchyard.role", role);
        for (int i = 0; i < more.length; i += 2) {
            properties.put(more[i], more[i + 1]);
        }
        return properties;
    }

    private static void assertShutdown(String delay, String timeout, SmallRyeConfig config) {
        assertEquals(delay, config.getRawValue("quarkus.shutdown.delay"));
        assertEquals(timeout, config.getRawValue("quarkus.shutdown.timeout"));
    }

    @Test
    void theControllerLeavesWithinSecondsAndTheProxyKeepsServingFirst() {
        assertShutdown("1s", "5s", read(null, role("controller")));
        assertShutdown("5s", "20s", read(null, role("proxy")));
        assertShutdown("5s", "20s", read(null, role("PROXY")));
    }

    @Test
    void anExplicitDelayAndTimeoutOverrideEachOtherIndependently() {
        assertShutdown("9s", "5s", read(null, role("controller", "quarkus.shutdown.delay", "9s")));
        assertShutdown("1s", "30s", read(null, role("controller", "quarkus.shutdown.timeout", "30s")));
        assertShutdown("2s", "20s", read(null, role("proxy", "quarkus.shutdown.delay", "2s")));
        assertShutdown("5s", "40s", read(null, role("proxy", "quarkus.shutdown.timeout", "40s")));
        assertShutdown("0s", "0s", read(null, role("proxy", "quarkus.shutdown.delay", "0s", "quarkus.shutdown.timeout", "0s")));
    }

    @Test
    void theDevelopmentAndTestProfilesStillHaveNoDelayForEitherRole() {
        for (String profile : new String[] {"dev", "test"}) {
            assertShutdown("0s", "5s", read(profile, role("controller")));
            assertShutdown("0s", "20s", read(profile, role("proxy")));
            assertShutdown("3s", "20s", read(profile, role("proxy", "quarkus.shutdown.delay", "3s")));
        }
        assertShutdown("5s", "20s", read("prod", role("proxy")));
    }

    @Test
    void aMissingOrInvalidRoleGetsNoDefaultsAndStillFailsTheOptionsMapping() {
        for (String role : new String[] {"monolith", "both", ""}) {
            var config = read(null, role(role));
            assertNull(config.getRawValue("quarkus.shutdown.delay"));
            assertNull(config.getRawValue("quarkus.shutdown.timeout"));
        }
        assertNull(read(null, Map.of()).getRawValue("quarkus.shutdown.timeout"));
        var failure = assertThrows(RuntimeException.class, () -> new SmallRyeConfigBuilder().addDefaultInterceptors().addDiscoveredConverters()
                .withSources(new RoleShutdownDefaults()).withMapping(SwitchyardConfig.class)
                .withSources(new PropertiesConfigSource(ConfigTest.REQUIRED, "operator", 300)).build());
        org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains("switchyard.role"), failure.getMessage());
    }

    @Test
    void theFactoryIsRegisteredForTheRuntime() {
        assertEquals(1, ServiceLoader.load(ConfigSourceFactory.class).stream().filter(provider -> provider.type() == RoleShutdownDefaults.class).count());
    }
}
