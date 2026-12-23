// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Instant;
import java.util.Map;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ResyncRequest;

/**
 * A forced cutover: when and by whom, the target cluster, the batches pending toward it then, the resync body for their users and sessions, and per
 * source the outbox entries that the controller had not accepted when the entry passed them (R-PRX-162, R-LOG-14, L-32).
 */
public record ForcedCutover(Instant at, String by, ClusterName to, long pendingBatches, ResyncRequest resync, Map<ClusterName, SwitchEntry.Forced> outbox) {

    public ForcedCutover {
        outbox = Map.copyOf(outbox);
    }
}
