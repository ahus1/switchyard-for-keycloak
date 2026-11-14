// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Creates or updates a user with the same ID (R-SPI-6).
 *
 * @param createdTimestamp epoch milliseconds
 * @param realmRoles       names of the directly assigned realm roles
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UserUpsert(
        String userId,
        String username,
        String email,
        Boolean emailVerified,
        String firstName,
        String lastName,
        Boolean enabled,
        Long createdTimestamp,
        PasswordCredential password,
        List<String> realmRoles) implements SwitchyardPayload {

    public static final String TYPE = "USER_UPSERT";
}
