// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Removes all online sessions of a user (R-SPI-20). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UserLogout(String userId) implements SwitchyardPayload {

    public static final String TYPE = "USER_LOGOUT";
}
