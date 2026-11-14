// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import java.util.UUID;
import org.keycloak.switchyard.common.ClusterName;

/** A batch the target rejected as not applicable; it carries no item contents (R-STA-2). */
public record FailedBatch(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason) {
}
