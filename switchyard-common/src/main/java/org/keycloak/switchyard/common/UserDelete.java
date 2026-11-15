// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Removes a user and its sessions if it exists (R-SPI-19). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UserDelete(String userId) implements SwitchyardPayload {

    public static final String TYPE = "USER_DELETE";
}
