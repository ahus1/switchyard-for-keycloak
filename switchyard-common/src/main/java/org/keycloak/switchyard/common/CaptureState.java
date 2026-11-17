// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

/** Whether a cluster captures and sends its changes (R-WIRE-12, R-CAP-3). */
public enum CaptureState {
    SLEEPING,
    RECORDING
}
