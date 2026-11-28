// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import org.keycloak.switchyard.common.CaptureReport;
import org.keycloak.switchyard.common.CaptureState;

/**
 * The last report that a cluster answered with, whether its last read succeeded and, when it did not, why, in words an operator can act on.
 */
public record ObservedCapture(CaptureReport report, boolean reachable, String problem) {
    public boolean recording() {
        return reachable && report != null && report.record() != null && report.record().state() == CaptureState.RECORDING;
    }
}
