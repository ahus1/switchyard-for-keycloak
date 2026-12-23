// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * How many obligations of a recording epoch a node process has committed to its cluster's outbox and seen confirmed since it started, each
 * counted once after its transaction committed (R-STA-45); the proxy compares two reports of the same process and epoch.
 *
 * @param incarnation the node process, which starts both counts at zero
 * @param epoch       the recording epoch the counts belong to; another epoch starts them at zero
 * @param committed   the obligations that the process's transactions recorded
 * @param confirmed   the obligations that the process retired as applied by the other cluster, without removals by an administrator or cleanup
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ObligationCounts(UUID incarnation, String epoch, long committed, long confirmed) {
}
