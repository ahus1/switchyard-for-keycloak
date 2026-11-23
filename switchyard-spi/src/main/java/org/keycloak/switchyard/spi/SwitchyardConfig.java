// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;

import javax.crypto.SecretKey;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The SPI options {@code --spi-events-listener--switchyard--*} (R-CFG-3).
 */
public record SwitchyardConfig(ClusterName cluster, URI ingestionUrl, String secret, Duration dispatchTimeout, int resyncMaxEntries,
        CaptureState defaultCaptureState, Duration captureRefreshInterval, SecretKey encryptionKey) {

    public static final Duration DEFAULT_DISPATCH_TIMEOUT = Duration.ofMillis(300);
    public static final int DEFAULT_RESYNC_MAX_ENTRIES = 100;
    public static final CaptureState DEFAULT_CAPTURE_STATE = CaptureState.SLEEPING;
    public static final Duration DEFAULT_CAPTURE_REFRESH_INTERVAL = Duration.ofSeconds(60);
    static final String OPTION_PREFIX = "--spi-events-listener--switchyard--";
    /** The shortest shared secret, in UTF-8 bytes (R-CFG-11). */
    static final int MIN_SECRET_BYTES = 32;
    private static final String OPT_CLUSTER = "cluster";
    private static final String OPT_INGESTION_URL = "ingestion-url";
    private static final String OPT_SECRET = "secret";
    private static final String OPT_ENCRYPTION_KEY = "encryption-key";
    private static final String OPT_DISPATCH_TIMEOUT = "dispatch-timeout";
    private static final String OPT_RESYNC_MAX_ENTRIES = "resync-max-entries";
    private static final String OPT_DEFAULT_CAPTURE_STATE = "default-capture-state";
    private static final String OPT_CAPTURE_REFRESH_INTERVAL = "capture-refresh-interval";
    /** The option names without the prefix, as the reference page lists them. */
    static final List<String> OPTIONS = List.of(OPT_CLUSTER, OPT_INGESTION_URL, OPT_SECRET, OPT_ENCRYPTION_KEY, OPT_DISPATCH_TIMEOUT, OPT_RESYNC_MAX_ENTRIES, OPT_DEFAULT_CAPTURE_STATE, OPT_CAPTURE_REFRESH_INTERVAL);

    private static final Logger LOG = Logger.getLogger(SwitchyardConfig.class);

    public static Optional<SwitchyardConfig> read(Config.Scope scope) {
        return read(scope::get);
    }

    /**
     * Returns the configuration, or empty after logging one {@code WARN} if a required option is missing (R-SPI-16),
     * or one {@code ERROR} if the encryption key is missing or is not a base64-encoded 256-bit key (R-CFG-8).
     */
    static Optional<SwitchyardConfig> read(UnaryOperator<String> options) {
        String cluster = blankToNull(options.apply(OPT_CLUSTER));
        String ingestionUrl = blankToNull(options.apply(OPT_INGESTION_URL));
        String secret = blankToNull(options.apply(OPT_SECRET));
        List<String> missing = new ArrayList<>();
        if (cluster == null) {
            missing.add(OPTION_PREFIX + OPT_CLUSTER);
        }
        if (ingestionUrl == null) {
            missing.add(OPTION_PREFIX + OPT_INGESTION_URL);
        }
        if (secret == null) {
            missing.add(OPTION_PREFIX + OPT_SECRET);
        }
        SecretKey encryptionKey = encryptionKey(options.apply(OPT_ENCRYPTION_KEY));
        if (!missing.isEmpty()) {
            LOG.warnf("Switchyard is not configured, so it captures nothing and rejects every apply request. Missing options: %s",
                    String.join(", ", missing));
            return Optional.empty();
        }
        if (encryptionKey == null) {
            return Optional.empty();
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalArgumentException(OPTION_PREFIX + OPT_SECRET + " must be at least " + MIN_SECRET_BYTES + " bytes in UTF-8");
        }
        if ("http".equalsIgnoreCase(URI.create(ingestionUrl).getScheme())) {
            LOG.warnf("The option %s uses http, so the shared secret crosses the network in clear text; use https outside a test environment",
                    OPTION_PREFIX + OPT_INGESTION_URL);
        }
        String timeout = blankToNull(options.apply(OPT_DISPATCH_TIMEOUT));
        String maxEntries = blankToNull(options.apply(OPT_RESYNC_MAX_ENTRIES));
        String captureState = blankToNull(options.apply(OPT_DEFAULT_CAPTURE_STATE));
        String refresh = blankToNull(options.apply(OPT_CAPTURE_REFRESH_INTERVAL));
        return Optional.of(new SwitchyardConfig(ClusterName.valueOf(cluster.toUpperCase(Locale.ROOT)), URI.create(ingestionUrl), secret,
                timeout == null ? DEFAULT_DISPATCH_TIMEOUT : parseDuration(timeout),
                maxEntries == null ? DEFAULT_RESYNC_MAX_ENTRIES : positive(OPT_RESYNC_MAX_ENTRIES, maxEntries),
                captureState == null ? DEFAULT_CAPTURE_STATE : CaptureState.valueOf(captureState.toUpperCase(Locale.ROOT)),
                refresh == null ? DEFAULT_CAPTURE_REFRESH_INTERVAL : positive(OPT_CAPTURE_REFRESH_INTERVAL, parseDuration(refresh)), encryptionKey));
    }

    /** The key, or {@code null} after an {@code ERROR} line that names the option and never the value. */
    private static SecretKey encryptionKey(String value) {
        String option = OPTION_PREFIX + OPT_ENCRYPTION_KEY;
        if (blankToNull(value) == null) {
            LOG.errorf("Switchyard is not configured, so it captures nothing and rejects every apply request. Missing option: %s", option);
            return null;
        }
        try {
            return ItemCipher.parseKey(value);
        } catch (IllegalArgumentException e) {
            LOG.errorf("Switchyard is not configured, so it captures nothing and rejects every apply request. The option %s is %s; it takes a base64-encoded 256-bit key",
                    option, e.getMessage());
            return null;
        }
    }

    private static int positive(String option, String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 1) {
            throw new IllegalArgumentException(OPTION_PREFIX + option + " must be at least 1: " + value);
        }
        return parsed;
    }

    private static Duration positive(String option, Duration value) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(OPTION_PREFIX + option + " must be positive: " + value);
        }
        return value;
    }

    /** Parses {@code 300ms}, {@code 2s} or a plain number of milliseconds. */
    static Duration parseDuration(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(v.substring(0, v.length() - 2).trim()));
        }
        if (v.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(v.substring(0, v.length() - 1).trim()));
        }
        return Duration.ofMillis(Long.parseLong(v));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    @Override
    public String toString() {
        return "SwitchyardConfig[cluster=" + cluster + ", ingestionUrl=" + ingestionUrl + ", dispatchTimeout=" + dispatchTimeout + ", resyncMaxEntries=" + resyncMaxEntries
                + ", defaultCaptureState=" + defaultCaptureState + ", captureRefreshInterval=" + captureRefreshInterval
                + ", keyId=" + (encryptionKey == null ? null : ItemCipher.keyId(encryptionKey)) + "]";
    }
}
