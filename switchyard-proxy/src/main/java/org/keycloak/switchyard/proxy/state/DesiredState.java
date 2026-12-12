// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.Objects;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * The desired state that the controller sends a proxy in every long-poll response (feature 027, R-PRX-117, R-PRX-136).
 * The rules travel as an opaque validated payload with their hash, so that the proxy installs them in the same snapshot as the mode.
 *
 * @param version           the desired-state version the proxy acknowledges after applying it
 * @param controllerVersion the Switchyard version of the controller; a proxy of another version assumes sleeping (R-PRX-116)
 * @param closing           whether the cutover is in its closing step
 * @param captureState      the desired capture state, or {@code null} while it is unknown (R-PRX-29, R-PRX-100); unknown is not {@code SLEEPING}
 * @param frozen            whether the write freeze applies
 * @param remainingDrainMs  the freshly calculated remaining drain time, or {@code null} when no drain runs
 * @param rulesHash         the hash of {@code rules}, or {@code null} without custom rules
 * @param rules             the validated custom rules, or {@code null}
 * @param rulesRevision     the desired-state version at the last controller start or successful rules reload
 */
public record DesiredState(long version, String controllerVersion, Mode mode, boolean closing, CaptureState captureState, boolean frozen,
        Long remainingDrainMs, String rulesHash, String rules, long rulesRevision) {

    public DesiredState(long version, String controllerVersion, Mode mode, boolean closing, CaptureState captureState, boolean frozen,
            Long remainingDrainMs, String rulesHash, String rules) {
        this(version, controllerVersion, mode, closing, captureState, frozen, remainingDrainMs, rulesHash, rules, 0);
    }

    public DesiredState {
        Objects.requireNonNull(controllerVersion);
        Objects.requireNonNull(mode);
        if ((rulesHash == null) != (rules == null)) {
            throw new IllegalArgumentException("The rules and their hash are set together");
        }
    }

    /** The same state with the controller's validated rules and their hash, or without custom rules when both are {@code null}. */
    public DesiredState withRules(String hash, String text) {
        return withRules(hash, text, rulesRevision);
    }

    public DesiredState withRules(String hash, String text, long revision) {
        return new DesiredState(version, controllerVersion, mode, closing, captureState, frozen, remainingDrainMs, hash, text, revision);
    }
}
