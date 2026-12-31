// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * The controller's answer to a source node's check, {@code GET /q/switchyard/admission?source=} (R-PRX-167, R-WIRE-21).
 *
 * @param accepting whether the controller's queue for the source's peer accepts batches (R-DLV-36)
 * @param peerReady whether the source's peer is ready (R-DLV-11), which gates releases (R-SPI-128)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Admission(boolean accepting, boolean peerReady) {
}
