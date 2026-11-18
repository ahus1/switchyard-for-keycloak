// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Names a stored event of a resync request by its ID and time (R-RSY-6).
 *
 * @param time epoch milliseconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StoredEventRef(String id, long time) {
}
