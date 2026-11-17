// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A cluster's capture state and when it was stored in its database (R-WIRE-12, R-CAP-1).
 *
 * @param storedAt epoch milliseconds; {@code null} in a report of a node without a stored record (R-CAP-4)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CaptureRecord(CaptureState state, Long storedAt) {
}
