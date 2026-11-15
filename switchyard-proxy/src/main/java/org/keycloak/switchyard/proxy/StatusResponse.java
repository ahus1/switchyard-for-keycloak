// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.keycloak.switchyard.common.ClusterName;

/** Body of {@code GET /q/switchyard/status} (R-STA-1, R-STA-2); it never carries item contents. */
public record StatusResponse(Mode mode, Map<ClusterName, Target> targets) {

    /**
     * The state of one cluster and the queue towards it; {@code oldestPendingSeqId} and {@code lastError} are null when there are none,
     * and {@code keycloakVersion} until the cluster has reported its version.
     */
    public record Target(
            @JsonInclude(JsonInclude.Include.ALWAYS) String keycloakVersion,
            boolean ready,
            long pending,
            long delivered,
            long failed,
            long rejected,
            long droppedItems,
            long echoedLogouts,
            long held,
            long holdTimeouts,
            long holdOverflows,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long oldestPendingSeqId,
            long inFlight,
            @JsonInclude(JsonInclude.Include.ALWAYS) String lastError,
            List<Failure> failedBatches) {
    }

    public record Failure(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason) {
    }
}
