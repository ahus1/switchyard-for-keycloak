// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

/** The one role a process starts in, from {@code switchyard.role} (R-CFG-18, R-PRX-115). */
public enum Role {
    /** Routes public traffic, enforces the freeze and calls the controller for its desired state and the hold. */
    PROXY,
    /** Runs the sequencer, queue, spill, state file and cutover state machine, and serves ingestion, status and the operator endpoints. */
    CONTROLLER
}
