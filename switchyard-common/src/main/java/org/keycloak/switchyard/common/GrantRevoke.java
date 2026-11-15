// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Removes the offline sessions a user has for a client (R-SPI-22).
 *
 * @param online whether the client's online client sessions are removed too; absent means no
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GrantRevoke(String userId, String clientId, Boolean online) implements SwitchyardPayload {

    public static final String TYPE = "GRANT_REVOKE";
}
