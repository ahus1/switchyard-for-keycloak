// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Versions and build output locations, filtered in by Maven from the parent POM.
 */
public record E2eSettings(String keycloakOldVersion, String keycloakNewVersion, String postgresImage, Path spiJar, Path proxyApp) {

    public static E2eSettings load() {
        Properties properties = new Properties();
        try (InputStream in = E2eSettings.class.getResourceAsStream("/switchyard-e2e.properties")) {
            properties.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new E2eSettings(
                properties.getProperty("keycloak.old.version"),
                properties.getProperty("keycloak.new.version"),
                properties.getProperty("postgres.image"),
                Path.of(properties.getProperty("switchyard.spi.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.proxy.app")).normalize());
    }
}
