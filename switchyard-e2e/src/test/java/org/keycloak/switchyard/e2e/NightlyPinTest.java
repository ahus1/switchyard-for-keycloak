// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NightlyPinTest {

    private static final String INDEX = "sha256:" + "1".repeat(64);
    private static final String AMD64 = "sha256:" + "2".repeat(64);
    private static final String ARM64 = "sha256:" + "3".repeat(64);
    private static final String SNAPSHOT = "999.0.0-20261216.112505-168";

    @TempDir
    Path dir;

    private static Map<String, String> pin(String providersSha) {
        Map<String, String> values = new HashMap<>();
        values.put("keycloak.nightly.image.digest", INDEX);
        values.put("keycloak.nightly.platform.amd64.digest", AMD64);
        values.put("keycloak.nightly.platform.arm64.digest", ARM64);
        values.put("keycloak.nightly.providers.version", SNAPSHOT);
        values.put("keycloak.nightly.providers.sha256", providersSha);
        return values;
    }

    private Path jar(String content) throws IOException {
        Path jar = dir.resolve("providers/keycloak-test-framework-remote-providers-999.0.0-SNAPSHOT.jar");
        Files.createDirectories(jar.getParent());
        Files.writeString(jar, content);
        return jar;
    }

    private E2eSettings settings(Map<String, String> nightly) {
        return new E2eSettings("26.8.2", "999.0.0-SNAPSHOT", "26.8.2", SNAPSHOT, nightly, null, null, null, null, null, null,
                null, null, null, null, dir.resolve("providers"));
    }

    @Test
    void releasesKeepTheirTagAndNeverReadThePin() {
        E2eSettings settings = settings(Map.of("keycloak.nightly.image.digest", "malformed"));

        assertEquals("quay.io/keycloak/keycloak:26.8.2", settings.keycloakImage("26.8.2", "amd64", dir.resolve("e.properties"), null));
        assertTrue(Files.notExists(dir.resolve("e.properties")));
    }

    @Test
    void theNightlyIsTheIndexDigestForEveryEnvironmentThatAsksForIt() throws IOException {
        E2eSettings settings = settings(pin(NightlyPin.sha256(jar("matching"))));
        Path evidence = dir.resolve("e.properties");

        // shared, rebuilt and independent environments all ask the settings, so they get the same immutable reference
        String first = settings.keycloakImage("999.0.0-SNAPSHOT", "amd64", evidence, null);
        String rebuilt = settings.keycloakImage("999.0.0-SNAPSHOT", "amd64", evidence, null);

        assertEquals("quay.io/keycloak/keycloak@" + INDEX, first);
        assertEquals(first, rebuilt);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "latest", "sha256:abc", "sha256:ZZZZ" })
    void aMalformedImageDigestFailsBeforeAnythingStarts(String digest) throws IOException {
        Map<String, String> values = pin(NightlyPin.sha256(jar("matching")));
        values.put("keycloak.nightly.image.digest", digest);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> settings(values).keycloakImage("999.0.0-SNAPSHOT", "amd64", dir.resolve("e.properties"), null));
        assertTrue(e.getMessage().contains("keycloak.nightly.image.digest"), e.getMessage());
    }

    @Test
    void aMissingOrMovingProviderSnapshotAndEqualDigestsAreRefused() throws IOException {
        Map<String, String> missing = pin(NightlyPin.sha256(jar("matching")));
        missing.remove("keycloak.nightly.providers.sha256");
        assertThrows(IllegalArgumentException.class, () -> NightlyPin.from(missing));

        Map<String, String> moving = pin(NightlyPin.sha256(jar("matching")));
        moving.put("keycloak.nightly.providers.version", "999.0.0-SNAPSHOT");
        assertThrows(IllegalArgumentException.class, () -> NightlyPin.from(moving));

        Map<String, String> same = pin(NightlyPin.sha256(jar("matching")));
        same.put("keycloak.nightly.platform.arm64.digest", AMD64);
        assertThrows(IllegalArgumentException.class, () -> NightlyPin.from(same));
    }

    @Test
    void anUnmatchedProviderJarOrResolvedVersionFails() throws IOException {
        NightlyPin pin = NightlyPin.from(pin(NightlyPin.sha256(jar("published"))));
        Path other = jar("a local build");

        assertThrows(IllegalArgumentException.class, () -> pin.verifyProvider(SNAPSHOT, other));
        assertThrows(IllegalArgumentException.class, () -> pin.verifyProvider("999.0.0-20270101.000000-1", jar("published")));
    }

    @Test
    void evidenceNamesTheHostsPlatformImageAndAnUnsupportedArchitectureFails() throws IOException {
        NightlyPin pin = NightlyPin.from(pin(NightlyPin.sha256(jar("published"))));
        String sha = pin.verifyProvider(SNAPSHOT, jar("published"));

        assertEquals(AMD64, pin.evidence("x86_64", sha).getProperty("image.platform"));
        assertEquals(ARM64, pin.evidence("aarch64", sha).getProperty("image.platform"));
        assertEquals(INDEX, pin.evidence("amd64", sha).getProperty("image.index"));
        assertEquals(SNAPSHOT, pin.evidence("amd64", sha).getProperty("providers.version"));
        assertThrows(IllegalArgumentException.class, () -> pin.evidence("riscv64", sha));
    }

    @Test
    void aRunWithChangedInputsFailsAgainstTheEarlierRunsEvidence() throws IOException {
        E2eSettings settings = settings(pin(NightlyPin.sha256(jar("published"))));
        Path first = dir.resolve("first.properties");
        settings.keycloakImage("999.0.0-SNAPSHOT", "amd64", first, null);

        // the same inputs are accepted
        settings.keycloakImage("999.0.0-SNAPSHOT", "amd64", dir.resolve("second.properties"), first);

        // a different pin (a changed index and provider) is not one green run with the first
        Map<String, String> changed = pin(NightlyPin.sha256(jar("republished")));
        changed.put("keycloak.nightly.image.digest", "sha256:" + "4".repeat(64));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> settings(changed).keycloakImage("999.0.0-SNAPSHOT", "amd64", dir.resolve("third.properties"), first));
        assertTrue(e.getMessage().contains("image.index") && e.getMessage().contains("providers.sha256"), e.getMessage());
    }

    @Test
    void evidenceSurvivesAWriteAndRead() {
        Properties evidence = new Properties();
        evidence.setProperty("image.index", INDEX);
        Path file = dir.resolve("out/e.properties");

        NightlyPin.write(evidence, file);

        assertEquals(evidence, NightlyPin.read(file));
        assertTrue(NightlyPin.differences(evidence, NightlyPin.read(file)).isEmpty());
    }
}
