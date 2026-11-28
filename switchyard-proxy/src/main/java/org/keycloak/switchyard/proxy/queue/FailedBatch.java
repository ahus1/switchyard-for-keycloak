// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.queue;

import java.util.UUID;

import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.ResyncRequest;

/** A batch the target rejected as not applicable; it carries no item contents (R-STA-1), only the resync request that heals it (R-DLV-16). */
public record FailedBatch(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason, ResyncRequest resync) {
}
