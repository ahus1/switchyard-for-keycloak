// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

/** Whether the first round of capture reports is done, for the capabilities that may not depend on the capture monitor (D-294). */
public interface CaptureRounds {

    /**
     * Whether every cluster has answered or failed its first capture report and the proxy has adopted what it learned, so a proxy
     * that started without a state file knows whether any cluster records (R-PRX-100, D-270).
     */
    boolean firstRoundDone();
}
