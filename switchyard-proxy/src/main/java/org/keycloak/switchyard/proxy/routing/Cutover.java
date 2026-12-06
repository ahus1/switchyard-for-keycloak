// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.routing;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.proxy.common.StatusCode;

/**
 * A switch in progress: {@code step} is {@code DRAIN} or {@code CLOSING}, {@code deadline} the end of the drain, absent for a drain without one,
 * {@code millisLeft} the time left of the drain, absent in the closing step, {@code requestsInFlight} the public requests in flight to {@code from},
 * and {@code pendingBatches} the batches queued toward {@code to}.
 * {@code codes} are {@code DRAINING}, or {@code CLOSING} with the reasons it waits: {@code REQUESTS_IN_FLIGHT}, {@code PENDING_BATCHES}, {@code OUTBOX_NOT_EMPTY} and {@code NOT_READY}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Cutover(ClusterName from, ClusterName to, String step, Instant deadline, Long millisLeft, long requestsInFlight,
        long pendingBatches, List<StatusCode> codes) {
}
