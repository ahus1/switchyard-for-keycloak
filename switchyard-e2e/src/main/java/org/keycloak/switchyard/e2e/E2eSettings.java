// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * The clusters' Keycloak versions (D-140), images and build output locations, filtered in by Maven from the parent POM.
 */
public record E2eSettings(String blueVersion, String greenVersion, String blueProvidersVersion, String greenProvidersVersion, Map<String, String> nightlyPin,
        String postgresImage, String jaegerImage, String prometheusImage, String grafanaImage, String alpineImage, String toxiproxyImage,
        Path spiJar,
        Path e2eProvidersJar, Path nightlyProvidersJar, Path proxyImage, Path testProviders) {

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
                properties.getProperty("keycloak.blue.providers.version"),
                properties.getProperty("keycloak.green.providers.version"),
                Map.copyOf(properties.stringPropertyNames().stream().filter(name -> name.startsWith("keycloak.nightly."))
                        .collect(java.util.stream.Collectors.toMap(name -> name, properties::getProperty))),
                properties.getProperty("postgres.image"),
                properties.getProperty("jaeger.image"),
                properties.getProperty("prometheus.image"),
                properties.getProperty("grafana.image"),
                properties.getProperty("alpine.image"),
                properties.getProperty("toxiproxy.image"),
                Path.of(properties.getProperty("switchyard.spi.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.e2e.providers.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.e2e.nightly.providers.jar")).normalize(),
                Path.of(properties.getProperty("switchyard.proxy.image")).normalize(),
                Path.of(properties.getProperty("keycloak.test.providers")).normalize());
    }

    /**
     * Whether a Keycloak version is at least the given release, for tests that need a newer feature than an upgrade path offers (D-141);
     * a snapshot such as {@code 999.0.0-SNAPSHOT} counts as newer than any release.
     */
    public static boolean atLeast(String version, String minimum) {
        int[] actual = numbers(version);
        int[] required = numbers(minimum);
        for (int i = 0; i < Math.max(actual.length, required.length); i++) {
            int a = i < actual.length ? actual[i] : 0;
            int r = i < required.length ? required[i] : 0;
            if (a != r) {
                return a > r;
            }
        }
        return true;
    }

    private static int[] numbers(String version) {
        String[] parts = version.split("-", 2)[0].split("\\.");
        int[] numbers = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            numbers[i] = Integer.parseInt(parts[i]);
        }
        return numbers;
    }

    /** The tag of Keycloak's image for a version: {@code nightly} for the snapshot {@code 999.0.0-SNAPSHOT} (R-CI-11). */
    public static String imageTag(String keycloakVersion) {
        return keycloakVersion.endsWith("-SNAPSHOT") ? "nightly" : keycloakVersion;
    }

    /** Whether a Keycloak version is the moving nightly, which the tests take from the pin. */
    public static boolean isNightly(String keycloakVersion) {
        return keycloakVersion.endsWith("-SNAPSHOT");
    }

    /**
     * The image to build a cluster's Keycloak from: the release's tag, or for the nightly the pinned image index, after the test providers
     * were verified to be the pinned snapshot and the run's inputs were recorded (R-CI-11, R-TST-25, D-335). A malformed pin fails here.
     */
    public String keycloakImage(String keycloakVersion) {
        return keycloakImage(keycloakVersion, System.getProperty("os.arch"), evidenceFile(), previousEvidence());
    }

    String keycloakImage(String keycloakVersion, String osArch, Path evidence, Path previousEvidence) {
        if (!isNightly(keycloakVersion)) {
            return NightlyPin.REPOSITORY + ":" + keycloakVersion;
        }
        NightlyPin pin = NightlyPin.from(nightlyPin);
        String providersVersion = keycloakVersion.equals(blueVersion) ? blueProvidersVersion : greenProvidersVersion;
        String sha = pin.verifyProvider(providersVersion, timeOffsetProvider(keycloakVersion));
        Properties current = pin.evidence(osArch, sha);
        synchronized (E2eSettings.class) {
            if (previousEvidence != null) {
                NightlyPin.requireSameInputs(NightlyPin.read(previousEvidence), current);
            }
            NightlyPin.write(current, evidence);
        }
        return pin.imageReference();
    }

    private Path evidenceFile() {
        return testProviders.resolveSibling("nightly-evidence.properties");
    }

    /** The evidence of an earlier run, whose inputs this run must match: {@code -Dswitchyard.nightly.evidence.previous=<file>}. */
    private static Path previousEvidence() {
        String previous = System.getProperty("switchyard.nightly.evidence.previous");
        return previous == null || previous.isBlank() ? null : Path.of(previous);
    }

    /** The time offset provider of the Keycloak test framework for one Keycloak version (D-11). */
    public Path timeOffsetProvider(String keycloakVersion) {
        return testProviders.resolve("keycloak-test-framework-remote-providers-" + keycloakVersion + ".jar");
    }
}
