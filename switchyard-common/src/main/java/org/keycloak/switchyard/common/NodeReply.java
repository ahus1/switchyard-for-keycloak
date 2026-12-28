// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The controller's answer to a node's report (R-ING-8, R-ING-11).
 *
 * @param queueId the current incarnation of the target queue
 * @param targetReady whether the target accepts batches
 * @param directionIdle whether nothing of the direction is queued or in flight
 * @param requestTimeoutMillis how long one delivery of a queued batch may take, after which a queue that the controller replaced delivers
 *     nothing more (D-387)
 * @param repliedAt the controller's clock when it answered, in epoch milliseconds, which the node compares with its own (R-PRE-17)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NodeReply(String queueId, boolean targetReady, boolean directionIdle, long requestTimeoutMillis, long repliedAt) {
}
