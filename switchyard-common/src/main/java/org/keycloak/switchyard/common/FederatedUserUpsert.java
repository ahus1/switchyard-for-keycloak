// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.common;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Replaces the local data that federated storage holds for a user of a federation without import (R-WIRE-15).
 * <p>
 * It carries nothing that the federation provider supplies, such as the username or email.
 * Each field is applied only when present (R-APL-3).
 *
 * @param federationLink        component ID of the user's federation, from its {@code StorageId}
 * @param notBefore             epoch seconds
 * @param attributes            the attributes that federated storage holds
 * @param credentials           all stored credentials, in the user's order (D-19)
 * @param realmRoles            names of the directly assigned realm roles
 * @param clientRoles           names of the directly assigned client roles, by client ID
 * @param groups                paths of the group memberships, without organization groups
 * @param organizationGroups    memberships in groups of organizations
 * @param consents              consents by client ID
 * @param verifiableCredentials        the verifiable credentials, or {@code null} if the source's Keycloak version does not store them
 * @param issuedVerifiableCredentials  the credentials issued from them, or {@code null} likewise
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FederatedUserUpsert(
        String userId,
        String federationLink,
        Integer notBefore,
        Map<String, List<String>> attributes,
        List<String> requiredActions,
        List<CredentialSnapshot> credentials,
        List<IdentityProviderLink> identityProviderLinks,
        List<String> realmRoles,
        Map<String, List<String>> clientRoles,
        List<String> groups,
        List<OrganizationMembership> organizations,
        List<OrganizationGroupMembership> organizationGroups,
        List<ConsentSnapshot> consents,
        List<VerifiableCredentialSnapshot> verifiableCredentials,
        List<IssuedVerifiableCredentialSnapshot> issuedVerifiableCredentials) implements SwitchyardPayload {

    public static final String TYPE = "FEDERATED_USER_UPSERT";
}
