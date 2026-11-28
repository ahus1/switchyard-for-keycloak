// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Instant;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ResyncRequest;

/** A forced cutover: when and by whom, the target cluster, the batches pending toward it then and the resync body for their users and sessions (L-32). */
public record ForcedCutover(Instant at, String by, ClusterName to, long pendingBatches, ResyncRequest resync) {
}
