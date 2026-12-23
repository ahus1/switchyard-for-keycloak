// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.keycloak.switchyard.common.ClusterName;

/**
 * A forced cutover: when and by whom, the target cluster, the batches pending toward it then with the source outbox entries of their changes, and per
 * source the outbox entries that the controller had not accepted when the entry passed them (R-PRX-46, R-PRX-162, R-LOG-14, L-32).
 *
 * @param pending        the pending batches' changes by source, realm and epoch, without payloads or resync bodies
 * @param omittedEntries how many outbox entries of the pending batches {@code pending} does not list, beyond the first {@link SwitchEntry#MAX_FORCED}
 */
public record ForcedCutover(Instant at, String by, ClusterName to, long pendingBatches, List<Pending> pending, long omittedEntries,
        Map<ClusterName, SwitchEntry.Forced> outbox) {

    public ForcedCutover {
        pending = List.copyOf(pending);
        outbox = Map.copyOf(outbox);
    }

    /**
     * The changes of pending batches from one source, realm and epoch.
     *
     * @param entries the obligation IDs of the changes, which the source's outbox administration lists (R-APL-33)
     */
    public record Pending(ClusterName source, String realm, String epoch, List<String> users, List<String> sessions, List<String> entries) {

        public Pending {
            users = List.copyOf(users);
            sessions = List.copyOf(sessions);
            entries = List.copyOf(entries);
        }
    }
}
