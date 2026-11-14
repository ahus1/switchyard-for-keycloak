// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonProperty;

/** The delivery state of a batch as known to the proxy (R-ING-1). */
public enum DeliveryOutcome {
    @JsonProperty("applied") APPLIED,
    @JsonProperty("queued") QUEUED,
    @JsonProperty("failed") FAILED
}
