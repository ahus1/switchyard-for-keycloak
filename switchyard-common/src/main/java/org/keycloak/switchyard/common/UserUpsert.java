// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Creates or updates a user with the same ID (R-SPI-6).
 * <p>
 * Each field is applied only when present (R-APL-3), except the email, the first and last name, the creation time and the federation link:
 * the reader always fills them, so an absent one clears the field (R-APL-30).
 *
 * @param createdTimestamp      epoch milliseconds
 * @param realmRoles            names of the directly assigned realm roles
 * @param notBefore             epoch seconds
 * @param federationLink        ID of the user federation provider
 * @param credentials           all stored credentials, in the user's order (D-19)
 * @param clientRoles           names of the directly assigned client roles, by client ID
 * @param groups                paths of the group memberships, without organization groups
 * @param organizationGroups    memberships in groups of organizations
 * @param consents              consents by client ID
 * @param verifiableCredentials        the verifiable credentials, or {@code null} if the source's Keycloak version does not store them
 * @param issuedVerifiableCredentials  the credentials issued from them, or {@code null} likewise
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
        List<ConsentSnapshot> consents,
        List<VerifiableCredentialSnapshot> verifiableCredentials,
        List<IssuedVerifiableCredentialSnapshot> issuedVerifiableCredentials) implements SwitchyardPayload {

    public static final String TYPE = "USER_UPSERT";
}
