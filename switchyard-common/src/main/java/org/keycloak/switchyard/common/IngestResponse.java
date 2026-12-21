// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The proxy's answer to an ingested batch (R-ING-1).
 *
 * @param queueId the queue incarnation that accepted the batch, or the current one when the batch was rejected for a mismatch (R-ING-8, R-ING-10)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IngestResponse(long seqId, DeliveryOutcome outcome, String queueId) {
}
