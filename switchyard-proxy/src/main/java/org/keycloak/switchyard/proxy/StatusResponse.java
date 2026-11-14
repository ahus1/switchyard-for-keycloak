// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.keycloak.switchyard.common.ClusterName;

/** Body of {@code GET /q/switchyard/status} (R-STA-1, R-STA-2); it never carries item contents. */
public record StatusResponse(Mode mode, Map<ClusterName, Target> targets) {

    /** The state of the queue towards one target cluster; {@code oldestPendingSeqId} and {@code lastError} are null when there are none. */
    public record Target(
            boolean ready,
            long pending,
            long delivered,
            long failed,
            @JsonInclude(JsonInclude.Include.ALWAYS) Long oldestPendingSeqId,
            long inFlight,
            @JsonInclude(JsonInclude.Include.ALWAYS) String lastError,
            List<Failure> failedBatches) {
    }

    public record Failure(long seqId, UUID batchId, String realm, ClusterName sourceCluster, String reason) {
    }
}
