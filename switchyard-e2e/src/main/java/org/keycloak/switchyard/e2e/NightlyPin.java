// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.e2e;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The version-controlled pin of Keycloak's moving nightly (R-CI-11, R-TST-25, D-335): the image index, the platform images in it and the published
 * snapshot of the test framework's remote providers, which only the tests use. The production image selection does not read it.
 * <p>
 * The pin is validated when a test needs it, so a malformed pin does not affect a run on supported releases.
 */
public record NightlyPin(String indexDigest, String amd64Digest, String arm64Digest, String providersVersion, String providersSha256) {

    public static final String REPOSITORY = "quay.io/keycloak/keycloak";

    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TIMESTAMPED_SNAPSHOT = Pattern.compile("999\\.0\\.0-\\d{8}\\.\\d{6}-\\d+");

    public NightlyPin {
        require("keycloak.nightly.image.digest", indexDigest, DIGEST);
        require("keycloak.nightly.platform.amd64.digest", amd64Digest, DIGEST);
        require("keycloak.nightly.platform.arm64.digest", arm64Digest, DIGEST);
        require("keycloak.nightly.providers.version", providersVersion, TIMESTAMPED_SNAPSHOT);
        require("keycloak.nightly.providers.sha256", providersSha256, SHA256);
        if (indexDigest.equals(amd64Digest) || indexDigest.equals(arm64Digest) || amd64Digest.equals(arm64Digest)) {
            throw new IllegalArgumentException("The nightly pin's index and platform digests must differ from each other");
        }
    }

    public static NightlyPin from(Map<String, String> values) {
        return new NightlyPin(values.get("keycloak.nightly.image.digest"), values.get("keycloak.nightly.platform.amd64.digest"),
                values.get("keycloak.nightly.platform.arm64.digest"), values.get("keycloak.nightly.providers.version"),
                values.get("keycloak.nightly.providers.sha256"));
    }

    private static void require(String name, String value, Pattern pattern) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("The nightly pin " + name + " is missing or malformed: '" + value + "'; expected " + pattern.pattern());
        }
    }

    /** The image reference of the pinned index, which Docker resolves to the host's platform image. */
    public String imageReference() {
        return REPOSITORY + "@" + indexDigest;
    }

    /** The pinned digest of the platform image that the index selects on a host architecture, as {@code os.arch} names it. */
    public String platformDigest(String osArch) {
        return switch (osArch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> amd64Digest;
            case "aarch64", "arm64" -> arm64Digest;
            default -> throw new IllegalArgumentException("The nightly pin has no platform image for the architecture " + osArch);
        };
    }

    /**
     * Checks that a provider JAR is the pinned snapshot: the version that the build resolved and the JAR's content.
     * A moving {@code 999.0.0-SNAPSHOT} resolves to a newer timestamp and fails here, instead of testing an unmatched provider.
     *
     * @return the JAR's actual SHA-256
     */
    public String verifyProvider(String resolvedVersion, Path jar) {
        if (!providersVersion.equals(resolvedVersion)) {
            throw new IllegalArgumentException("The test providers resolve to " + resolvedVersion + ", but the nightly pin is " + providersVersion);
        }
        String actual = sha256(jar);
        if (!providersSha256.equals(actual)) {
            throw new IllegalArgumentException("The test providers " + jar + " have SHA-256 " + actual + ", but the nightly pin is " + providersSha256);
        }
        return actual;
    }

    /**
     * The inputs of a run. The platform digest is the pinned one for the host architecture: it is not read back from Docker,
     * which resolves the pinned index itself, so the evidence says where it comes from.
     */
    public Properties evidence(String osArch, String actualProvidersSha256) {
        Properties evidence = new Properties();
        evidence.setProperty("image.index", indexDigest);
        evidence.setProperty("image.platform", platformDigest(osArch));
        evidence.setProperty("image.platform.architecture", osArch);
        evidence.setProperty("image.platform.source", "pinned platform digest of the pinned index; Docker resolves the index itself");
        evidence.setProperty("providers.version", providersVersion);
        evidence.setProperty("providers.sha256", actualProvidersSha256);
        return evidence;
    }

    /** The differences between the evidence of two runs, empty when they tested the same inputs. */
    public static Map<String, String> differences(Properties previous, Properties current) {
        Map<String, String> differences = new TreeMap<>();
        for (String key : current.stringPropertyNames()) {
            if (!current.getProperty(key).equals(previous.getProperty(key))) {
                differences.put(key, previous.getProperty(key) + " -> " + current.getProperty(key));
            }
        }
        for (String key : previous.stringPropertyNames()) {
            if (current.getProperty(key) == null) {
                differences.put(key, previous.getProperty(key) + " -> (missing)");
            }
        }
        return differences;
    }

    /** Fails when a run's inputs differ from an earlier run's, so results of different nightlies are never one green run (R-TST-25). */
    public static void requireSameInputs(Properties previous, Properties current) {
        Map<String, String> differences = differences(previous, current);
        if (!differences.isEmpty()) {
            throw new IllegalStateException("The nightly inputs changed between runs: " + differences);
        }
    }

    public static void write(Properties evidence, Path file) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            try (OutputStream out = Files.newOutputStream(file)) {
                evidence.store(out, "Inputs of a Keycloak nightly run (R-TST-25)");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Properties read(Path file) {
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return properties;
    }

    static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            for (int read; (read = in.read(buffer)) >= 0;) {
                digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
