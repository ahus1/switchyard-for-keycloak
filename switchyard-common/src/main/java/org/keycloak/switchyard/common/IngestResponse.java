// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The proxy's answer to an ingested batch (R-ING-1). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IngestResponse(long seqId, DeliveryOutcome outcome) {
}
