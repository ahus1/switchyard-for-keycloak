// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Creates or updates a user with the same ID (R-SPI-6).
 * <p>
 * Each field is applied only when present (R-APL-3).
 *
 * @param createdTimestamp      epoch milliseconds
 * @param password              the Milestone 1 form of the password; senders use {@code credentials}, and the target reads this field only
 *                              when {@code credentials} is absent (D-19)
 * @param realmRoles            names of the directly assigned realm roles
 * @param notBefore             epoch seconds
 * @param federationLink        ID of the user federation provider
 * @param credentials           all stored credentials, in the user's order
 * @param clientRoles           names of the directly assigned client roles, by client ID
 * @param groups                paths of the group memberships, without organization groups
 * @param organizationGroups    memberships in groups of organizations
 * @param consents              consents by client ID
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
        List<String> realmRoles,
        Integer notBefore,
        String federationLink,
        Map<String, List<String>> attributes,
        List<String> requiredActions,
        List<CredentialSnapshot> credentials,
        List<IdentityProviderLink> identityProviderLinks,
        Map<String, List<String>> clientRoles,
        List<String> groups,
        List<OrganizationMembership> organizations,
        List<OrganizationGroupMembership> organizationGroups,
        List<ConsentSnapshot> consents) implements SwitchyardPayload {

    public static final String TYPE = "USER_UPSERT";

    /** The fields of Milestone 1 only; all others are absent. */
    public UserUpsert(String userId, String username, String email, Boolean emailVerified, String firstName, String lastName, Boolean enabled,
            Long createdTimestamp, PasswordCredential password, List<String> realmRoles) {
        this(userId, username, email, emailVerified, firstName, lastName, enabled, createdTimestamp, password, realmRoles, null, null, null, null, null,
                null, null, null, null, null, null);
    }
}
