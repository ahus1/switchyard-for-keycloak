// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Adds a token ID to the revoked tokens (R-WIRE-10).
 *
 * @param expiresAt epoch milliseconds
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TokenRevoke(String tokenId, Long expiresAt) implements SwitchyardPayload {

    public static final String TYPE = "TOKEN_REVOKE";

    @Override
    public String userId() {
        return null;
    }
}
