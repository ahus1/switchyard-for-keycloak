// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;

/**
 * The clusters' Keycloak versions (D-140), images and build output locations, filtered in by Maven from the parent POM.
 */
public record E2eSettings(String blueVersion, String greenVersion, String postgresImage, String jaegerImage, String alpineImage, Path spiJar,
        Path e2eProvidersJar, Path proxyApp, Path testProviders) {

    public static E2eSettings load() {
        Properties properties = new Properties();
        try (InputStream in = E2eSettings.class.getResourceAsStream("/switchyard-e2e.properties")) {
            properties.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new E2eSettings(
                properties.getProperty("keycloak.blue.version"),
                properties.getProperty("keycloak.green.version"),
                properties.getProperty("postgres.image"),
                properties.getProperty("jaeger.image"),
                properties.getProperty("alpine.image"),
                Path.of(properties.getProperty("switchyard.spi.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.e2e.providers.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.proxy.app")).normalize(),
                Path.of(properties.getProperty("keycloak.test.providers")).normalize());
    }

    /** The time offset provider of the Keycloak test framework for one Keycloak version (D-11). */
    public Path timeOffsetProvider(String keycloakVersion) {
        return testProviders.resolve("keycloak-test-framework-remote-providers-" + keycloakVersion + ".jar");
    }
}
