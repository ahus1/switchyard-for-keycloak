// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A link of the user to an identity provider (R-SPI-6).
 *
 * @param userId   the user's ID at the identity provider
 * @param username the user's name at the identity provider
 * @param token    the stored identity provider token, which is credential material (A-16)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IdentityProviderLink(
        String alias,
        String userId,
        String username,
        String token) {

    @Override
    public String toString() {
        return "IdentityProviderLink[alias=" + alias + "]";
    }
}
