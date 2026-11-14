// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Removes a user session if it exists (R-SPI-3). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record SessionLogout(String sessionId, String userId) implements SwitchyardPayload {

    public static final String TYPE = "SESSION_LOGOUT";
}
