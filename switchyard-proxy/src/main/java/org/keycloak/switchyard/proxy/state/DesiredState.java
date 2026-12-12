// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.state;

import java.util.Objects;

import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.proxy.common.Mode;

/**
 * The desired state that the controller sends a proxy in every long-poll response (feature 027, R-PRX-117, R-PRX-136).
 * The rules travel as an opaque validated payload with their hash, so that the proxy installs them in the same snapshot as the mode (T-333 fills them).
 *
 * @param version           the desired-state version the proxy acknowledges after applying it
 * @param controllerVersion the Switchyard version of the controller; a proxy of another version assumes sleeping (R-PRX-116)
 * @param closing           whether the cutover is in its closing step
 * @param captureState      the desired capture state, or {@code null} while it is unknown (R-PRX-29, R-PRX-100); unknown is not {@code SLEEPING}
 * @param frozen            whether the write freeze applies
 * @param remainingDrainMs  the freshly calculated remaining drain time, or {@code null} when no drain runs
 * @param rulesHash         the hash of {@code rules}, or {@code null} without custom rules
 * @param rules             the validated custom rules, or {@code null}
 */
public record DesiredState(long version, String controllerVersion, Mode mode, boolean closing, CaptureState captureState, boolean frozen,
        Long remainingDrainMs, String rulesHash, String rules) {

    public DesiredState {
        Objects.requireNonNull(controllerVersion);
        Objects.requireNonNull(mode);
    }
}
