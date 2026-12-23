// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.CutPage;
import org.keycloak.switchyard.proxy.common.StatusCode;

/**
 * A switch in progress: {@code step} is {@code DRAIN} or {@code CLOSING}, {@code deadline} the end of the drain, absent for a drain without one,
 * {@code millisLeft} the time left of the drain, absent in the closing step, {@code requestsInFlight} the public requests in flight to {@code from},
 * and {@code pendingBatches} the batches queued toward {@code to}.
 * {@code codes} are {@code DRAINING}, or {@code CLOSING} with the reasons it waits: {@code REQUESTS_IN_FLIGHT}, {@code PENDING_BATCHES}, {@code NOT_READY}
 * and {@code OUTBOX_UNSETTLED}; {@code closingCheck} is the check of the drained-from cluster in the closing step (R-PRX-159, R-PRX-45).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Cutover(ClusterName from, ClusterName to, String step, Instant deadline, Long millisLeft, long requestsInFlight,
        long pendingBatches, List<StatusCode> codes, ClosingStatus closingCheck) {

    /**
     * What the closing step's check of {@code source} waits for, or {@code waiting} null once clear.
     *
     * @param blocker the outbox entry it waits for, for {@code BLOCKED}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClosingStatus(ClusterName source, ClosingCheck.Waiting waiting, CutPage.Blocker blocker, String next) {

        static ClosingStatus of(ClosingCheck.Verdict verdict, ClusterName source) {
            return new ClosingStatus(verdict.source() == null ? source : verdict.source(), verdict.waiting(), verdict.blocker(), verdict.nextAction());
        }
    }
}
