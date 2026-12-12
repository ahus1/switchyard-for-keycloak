// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.time.Duration;
import java.util.Objects;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * What a proxy applies from the controller's desired state, immutable and replaced as a whole (feature 027, R-PRX-118, plan "Desired state").
 * The split-role wiring will make {@code WriteGate} and {@code Routing} read the snapshot held by {@link LocalAdmission}.
 * The countdown is monotonic from the receipt of the update, so a wall-clock change cannot shorten or extend a drain.
 *
 * @param captureState   the desired capture state, or {@code null} while the controller has none yet (R-PRX-29, R-PRX-100), which is not {@code SLEEPING};
 *                       {@code frozen} is the controller's decision and stays as sent
 * @param versionMismatch whether the controller runs another Switchyard version, so the proxy assumes sleeping without a freeze and without custom rules
 * @param drainDeadline   the monotonic nanosecond time at which the drain time ends, or {@code null} without a countdown
 */
public record ProxySnapshot(long version, String controllerVersion, Mode mode, boolean closing, CaptureState captureState, boolean frozen,
        String rulesHash, String rules, boolean versionMismatch, Long drainDeadline, InstalledRules installedRules, long rulesRevision) {

    /** Parsed rules stored with the state they belong to. */
    public interface InstalledRules {
    }

    public ProxySnapshot(long version, String controllerVersion, Mode mode, boolean closing, CaptureState captureState, boolean frozen,
            String rulesHash, String rules, boolean versionMismatch, Long drainDeadline) {
        this(version, controllerVersion, mode, closing, captureState, frozen, rulesHash, rules, versionMismatch, drainDeadline, null, 0);
    }

    public ProxySnapshot {
        Objects.requireNonNull(controllerVersion);
        Objects.requireNonNull(mode);
    }

    public ProxySnapshot withInstalledRules(InstalledRules parsed) {
        return new ProxySnapshot(version, controllerVersion, mode, closing, captureState, frozen, rulesHash, rules, versionMismatch, drainDeadline, parsed,
                rulesRevision);
    }

    public boolean captureKnown() {
        return captureState != null;
    }

    /** The drain time left at {@code nowNanos}, zero once it ended, or {@code null} without a countdown. */
    public Duration remainingDrain(long nowNanos) {
        return drainDeadline == null ? null : Duration.ofNanos(Math.max(0, drainDeadline - nowNanos));
    }

    /**
     * Whether the closing step runs at {@code nowNanos}: the controller said so, or the local countdown ended while draining (R-PRX-138).
     * A later snapshot that moves the deadline replaces both, so an expired countdown can be extended.
     */
    public boolean closingAt(long nowNanos) {
        return mode.draining() && (closing || drainExpired(nowNanos));
    }

    /** Whether a countdown exists and has ended at {@code nowNanos}. */
    public boolean drainExpired(long nowNanos) {
        return drainDeadline != null && drainDeadline - nowNanos <= 0;
    }
}
