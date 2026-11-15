// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.keycloak.credential.CredentialModel;
import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserConsentModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.organization.OrganizationProvider;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ConsentSnapshot;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.IdentityProviderLink;
import org.keycloak.switchyard.common.OrganizationGroupMembership;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Reads the wire snapshots from the model inside the triggering transaction (R-SPI-6, R-SPI-7, R-SPI-8).
 */
final class SnapshotReader {

    private SnapshotReader() {
    }

    private static final Set<String> SCALAR_ATTRIBUTES = Set.of(UserModel.USERNAME, UserModel.EMAIL, UserModel.FIRST_NAME, UserModel.LAST_NAME);

    /**
     * Reads the snapshot from the user's local copy, so that it holds the stored values only, not those that a user federation provider computes.
     */
    static UserUpsert user(KeycloakSession session, RealmModel realm, UserModel user) {
        Map<String, List<String>> attributes = new TreeMap<>();
        user.getAttributes().forEach((name, values) -> {
            if (!SCALAR_ATTRIBUTES.contains(name)) {
                attributes.put(name, List.copyOf(values));
            }
        });
        List<CredentialSnapshot> credentials = user.credentialManager().getStoredCredentialsStream().map(SnapshotReader::credential).toList();
        List<IdentityProviderLink> links = session.users().getFederatedIdentitiesStream(realm, user)
                .map(link -> new IdentityProviderLink(link.getIdentityProvider(), link.getUserId(), link.getUserName(), link.getToken()))
                .sorted(Comparator.comparing(IdentityProviderLink::alias))
                .toList();
        List<String> realmRoles = new ArrayList<>();
        Map<String, List<String>> clientRoles = new TreeMap<>();
        user.getRoleMappingsStream().forEach(role -> {
            if (role.isClientRole()) {
                clientRoles.computeIfAbsent(((ClientModel) role.getContainer()).getClientId(), id -> new ArrayList<>()).add(role.getName());
            } else {
                realmRoles.add(role.getName());
            }
        });
        clientRoles.values().forEach(Collections::sort);
        List<String> groups = user.getGroupsStream()
                .filter(group -> group.getType() != GroupModel.Type.ORGANIZATION)
                .map(KeycloakModelUtils::buildGroupPath)
                .sorted()
                .toList();
        List<OrganizationMembership> organizations = null;
        List<OrganizationGroupMembership> organizationGroups = null;
        OrganizationProvider provider = session.getProvider(OrganizationProvider.class);
        if (provider != null) {
            organizations = new ArrayList<>();
            organizationGroups = new ArrayList<>();
            for (OrganizationModel organization : provider.getByMember(user).toList()) {
                organizations.add(new OrganizationMembership(organization.getAlias(),
                        provider.isManagedMember(organization, user) ? OrganizationMembership.MANAGED : OrganizationMembership.UNMANAGED));
                provider.getOrganizationGroupsByMember(organization, user)
                        .map(group -> new OrganizationGroupMembership(organization.getAlias(), KeycloakModelUtils.buildGroupPath(group)))
                        .forEach(organizationGroups::add);
            }
            organizations.sort(Comparator.comparing(OrganizationMembership::alias));
            organizationGroups.sort(Comparator.comparing(OrganizationGroupMembership::organizationAlias).thenComparing(OrganizationGroupMembership::groupPath));
        }
        List<ConsentSnapshot> consents = session.users().getConsentsStream(realm, user.getId())
                .map(SnapshotReader::consent)
                .sorted(Comparator.comparing(ConsentSnapshot::clientId))
                .toList();
        return new UserUpsert(user.getId(), user.getUsername(), user.getEmail(), user.isEmailVerified(), user.getFirstName(), user.getLastName(),
                user.isEnabled(), user.getCreatedTimestamp(), realmRoles.stream().sorted().toList(), session.users().getNotBeforeOfUser(realm, user),
                user.getFederationLink(), attributes, user.getRequiredActionsStream().sorted().toList(), credentials, links, clientRoles, groups,
                organizations, organizationGroups, consents);
    }

    private static CredentialSnapshot credential(CredentialModel credential) {
        return new CredentialSnapshot(credential.getId(), credential.getType(), credential.getUserLabel(), credential.getCreatedDate(),
                credential.getSecretData(), credential.getCredentialData());
    }

    // A consent may grant the client itself as a scope; the snapshot names it by its client ID, which the target resolves after the realm's scopes.
    private static ConsentSnapshot consent(UserConsentModel consent) {
        ClientModel client = consent.getClient();
        List<String> scopes = consent.getGrantedClientScopes().stream()
                .map(scope -> scope.getId().equals(client.getId()) ? client.getClientId() : scope.getName())
                .sorted()
                .toList();
        return new ConsentSnapshot(client.getClientId(), scopes);
    }

    static SessionSync session(UserSessionModel userSession) {
        List<ClientSessionSnapshot> clients = new ArrayList<>();
        for (AuthenticatedClientSessionModel clientSession : userSession.getAuthenticatedClientSessions().values()) {
            clients.add(new ClientSessionSnapshot(clientSession.getClient().getClientId(), clientSession.getRedirectUri(), clientSession.getAction(),
                    clientSession.getStarted(), timestamp(clientSession), new HashMap<>(clientSession.getNotes())));
        }
        Map<String, String> notes = new HashMap<>(userSession.getNotes());
        return new SessionSync(userSession.getId(), userSession.getUser().getId(), userSession.getLoginUsername(), userSession.getIpAddress(),
                userSession.getAuthMethod(), userSession.isRememberMe(), userSession.getStarted(), userSession.getLastSessionRefresh(), notes, clients,
                userSession.isOffline() ? Boolean.TRUE : null);
    }

    // DV-1: the only deprecated Keycloak API the SPI uses.
    @SuppressWarnings("removal")
    private static int timestamp(AuthenticatedClientSessionModel clientSession) {
        return clientSession.getTimestamp();
    }
}
