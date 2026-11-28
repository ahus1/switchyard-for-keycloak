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
import org.keycloak.models.ClientScopeModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserConsentModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.organization.OrganizationProvider;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.ConsentSnapshot;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.IdentityProviderLink;
import org.keycloak.switchyard.common.OrganizationGroupMembership;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.user.FederatedStorageProxy;
import org.keycloak.switchyard.spi.user.VerifiableCredentials;

/**
 * Reads the wire snapshots from the model after the commit, in the race guard's transaction (R-SPI-6, R-SPI-7, R-SPI-8).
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
        // the local storage, not the cache, whose entry another node's write may just have invalidated (D-113)
        UserProvider local = UserStoragePrivateUtil.userLocalStorage(session);
        VerifiableCredentials vc = VerifiableCredentials.get();
        return new UserUpsert(user.getId(), user.getUsername(), user.getEmail(), user.isEmailVerified(), user.getFirstName(), user.getLastName(),
                user.isEnabled(), user.getCreatedTimestamp(), realmRoles.stream().sorted().toList(), session.users().getNotBeforeOfUser(realm, user),
                user.getFederationLink(), attributes, user.getRequiredActionsStream().sorted().toList(), credentials, links, clientRoles, groups,
                organizations, organizationGroups, consents, vc.verifiableCredentials(local, user.getId()),
                vc.issuedVerifiableCredentials(local, user.getId()));
    }

    /**
     * Reads the snapshot of a user without import from the source's federated storage, never through the user federation provider,
     * so building it never calls the federation (R-WIRE-15, R-SPI-64).
     * Keycloak's JPA organization provider counts a member without a {@code USER_ENTITY} row as unmanaged.
     */
    static FederatedUserUpsert federatedUser(KeycloakSession session, RealmModel realm, String userId) {
        UserFederatedStorageProvider storage = FederatedStorageProxy.unwrap(UserStorageUtil.userFederatedStorage(session));
        Map<String, List<String>> attributes = new TreeMap<>();
        storage.getAttributes(realm, userId).forEach((name, values) -> attributes.put(name, List.copyOf(values)));
        List<CredentialSnapshot> credentials = storage.getStoredCredentialsStream(realm, userId).map(SnapshotReader::credential).toList();
        List<IdentityProviderLink> links = storage.getFederatedIdentitiesStream(userId, realm)
                .map(link -> new IdentityProviderLink(link.getIdentityProvider(), link.getUserId(), link.getUserName(), link.getToken()))
                .sorted(Comparator.comparing(IdentityProviderLink::alias))
                .toList();
        List<String> realmRoles = new ArrayList<>();
        Map<String, List<String>> clientRoles = new TreeMap<>();
        storage.getRoleMappingsStream(realm, userId).forEach(role -> {
            if (role.isClientRole()) {
                clientRoles.computeIfAbsent(((ClientModel) role.getContainer()).getClientId(), id -> new ArrayList<>()).add(role.getName());
            } else {
                realmRoles.add(role.getName());
            }
        });
        clientRoles.values().forEach(Collections::sort);
        List<String> groups = new ArrayList<>();
        List<OrganizationMembership> organizations = new ArrayList<>();
        List<OrganizationGroupMembership> organizationGroups = new ArrayList<>();
        storage.getGroupsStream(realm, userId).forEach(group -> {
            if (group.getType() != GroupModel.Type.ORGANIZATION) {
                groups.add(KeycloakModelUtils.buildGroupPath(group));
                return;
            }
            OrganizationModel organization = group.getOrganization();
            if (organization == null) {
                return;
            }
            // the organization's internal group, at the root, holds its members
            if (group.getParentId() == null) {
                organizations.add(new OrganizationMembership(organization.getAlias(), OrganizationMembership.UNMANAGED));
            } else {
                organizationGroups.add(new OrganizationGroupMembership(organization.getAlias(), KeycloakModelUtils.buildGroupPath(group)));
            }
        });
        groups.sort(null);
        organizations.sort(Comparator.comparing(OrganizationMembership::alias));
        organizationGroups.sort(Comparator.comparing(OrganizationGroupMembership::organizationAlias).thenComparing(OrganizationGroupMembership::groupPath));
        List<ConsentSnapshot> consents = storage.getConsentsStream(realm, userId)
                .map(SnapshotReader::consent)
                .sorted(Comparator.comparing(ConsentSnapshot::clientId))
                .toList();
        return new FederatedUserUpsert(userId, new StorageId(userId).getProviderId(), storage.getNotBeforeOfUser(realm, userId), attributes,
                storage.getRequiredActionsStream(realm, userId).sorted().toList(), credentials, links, realmRoles.stream().sorted().toList(),
                clientRoles, List.copyOf(groups), organizations, organizationGroups, consents, VerifiableCredentials.get().verifiableCredentials(storage, userId),
                VerifiableCredentials.get().issuedVerifiableCredentials(storage, userId));
    }

    private static CredentialSnapshot credential(CredentialModel credential) {
        return new CredentialSnapshot(credential.getId(), credential.getType(), credential.getUserLabel(), credential.getCreatedDate(),
                credential.getSecretData(), credential.getCredentialData());
    }

    // R-SPI-71, D-267: a consent may grant the client itself as a scope, which a flag tells from a client scope of the same name
    private static ConsentSnapshot consent(UserConsentModel consent) {
        ClientModel client = consent.getClient();
        boolean clientGranted = consent.getGrantedClientScopes().stream().anyMatch(scope -> scope.getId().equals(client.getId()));
        List<String> scopes = consent.getGrantedClientScopes().stream()
                .filter(scope -> !scope.getId().equals(client.getId()))
                .map(ClientScopeModel::getName)
                .sorted()
                .toList();
        return new ConsentSnapshot(client.getClientId(), scopes, clientGranted ? Boolean.TRUE : null);
    }

    static SessionSync session(UserSessionModel userSession) {
        List<ClientSessionSnapshot> clients = new ArrayList<>();
        for (AuthenticatedClientSessionModel clientSession : userSession.getAuthenticatedClientSessions().values()) {
            clients.add(new ClientSessionSnapshot(clientSession.getClient().getClientId(), clientSession.getRedirectUri(), clientSession.getAction(),
                    clientSession.getStarted(), timestamp(clientSession), new HashMap<>(clientSession.getNotes())));
        }
        Map<String, String> notes = new HashMap<>(userSession.getNotes());
        return new SessionSync(userSession.getId(), userSession.getUser().getId(), userSession.getLoginUsername(), userSession.getIpAddress(),
                userSession.getAuthMethod(), userSession.isRememberMe(), userSession.getStarted(), userSession.getLastSessionRefresh(), state(userSession), notes, clients,
                userSession.isOffline() ? Boolean.TRUE : null);
    }

    // R-SML-3: Keycloak leaves the state unset until a logout starts
    private static String state(UserSessionModel userSession) {
        UserSessionModel.State state = userSession.getState();
        return (state == null ? UserSessionModel.State.LOGGED_IN : state).name();
    }

    // DV-1: the only deprecated Keycloak API the SPI uses.
    @SuppressWarnings("removal")
    private static int timestamp(AuthenticatedClientSessionModel clientSession) {
        return clientSession.getTimestamp();
    }
}
