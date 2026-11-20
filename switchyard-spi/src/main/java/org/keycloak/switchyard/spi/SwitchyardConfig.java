// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;

/**
 * The SPI options {@code --spi-events-listener--switchyard--*} (R-CFG-3).
 */
public record SwitchyardConfig(ClusterName cluster, URI ingestionUrl, String secret, Duration dispatchTimeout, int resyncMaxEntries,
        CaptureState defaultCaptureState, Duration captureRefreshInterval, boolean captureCheck) {

    public static final Duration DEFAULT_DISPATCH_TIMEOUT = Duration.ofMillis(300);
    public static final int DEFAULT_RESYNC_MAX_ENTRIES = 100;
    public static final CaptureState DEFAULT_CAPTURE_STATE = CaptureState.SLEEPING;
    public static final Duration DEFAULT_CAPTURE_REFRESH_INTERVAL = Duration.ofSeconds(60);
    static final String OPTION_PREFIX = "--spi-events-listener--switchyard--";

    private static final Logger LOG = Logger.getLogger(SwitchyardConfig.class);

    public static Optional<SwitchyardConfig> read(Config.Scope scope) {
        return read(scope::get);
    }

    /**
     * Returns the configuration, or empty after logging one {@code WARN} if a required option is missing (R-SPI-16).
     */
    static Optional<SwitchyardConfig> read(UnaryOperator<String> options) {
        String cluster = blankToNull(options.apply("cluster"));
        String ingestionUrl = blankToNull(options.apply("ingestion-url"));
        String secret = blankToNull(options.apply("secret"));
        List<String> missing = new ArrayList<>();
        if (cluster == null) {
            missing.add(OPTION_PREFIX + "cluster");
        }
        if (ingestionUrl == null) {
            missing.add(OPTION_PREFIX + "ingestion-url");
        }
        if (secret == null) {
            missing.add(OPTION_PREFIX + "secret");
        }
        if (!missing.isEmpty()) {
            LOG.warnf("Switchyard is not configured, so it captures nothing and rejects every apply request. Missing options: %s",
                    String.join(", ", missing));
            return Optional.empty();
        }
        String timeout = blankToNull(options.apply("dispatch-timeout"));
        String maxEntries = blankToNull(options.apply("resync-max-entries"));
        String captureState = blankToNull(options.apply("default-capture-state"));
        String refresh = blankToNull(options.apply("capture-refresh-interval"));
        // D-117: hidden, set only by the end-to-end environment until the old capture paths are removed
        boolean captureCheck = Boolean.parseBoolean(blankToNull(options.apply("capture-check")));
        return Optional.of(new SwitchyardConfig(ClusterName.valueOf(cluster.toUpperCase(Locale.ROOT)), URI.create(ingestionUrl), secret,
                timeout == null ? DEFAULT_DISPATCH_TIMEOUT : parseDuration(timeout),
                maxEntries == null ? DEFAULT_RESYNC_MAX_ENTRIES : positive("resync-max-entries", maxEntries),
                captureState == null ? DEFAULT_CAPTURE_STATE : CaptureState.valueOf(captureState.toUpperCase(Locale.ROOT)),
                refresh == null ? DEFAULT_CAPTURE_REFRESH_INTERVAL : positive("capture-refresh-interval", parseDuration(refresh)), captureCheck));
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
                + ", defaultCaptureState=" + defaultCaptureState + ", captureRefreshInterval=" + captureRefreshInterval + "]";
    }
}
