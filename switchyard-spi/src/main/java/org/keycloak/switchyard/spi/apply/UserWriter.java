// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.keycloak.credential.CredentialModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.ClientScopeModel;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.ModelException;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserConsentModel;
import org.keycloak.models.UserManager;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserProvider;
import org.keycloak.models.cache.UserCache;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.organization.OrganizationProvider;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.ConsentSnapshot;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.IdentityProviderLink;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.OrganizationGroupMembership;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Applies a {@code USER_UPSERT} field by field, each present field as an exact copy (R-APL-3, R-APL-7).
 * <p>
 * It writes the user's local copy, as the source read it: through the user cache, a 26.6 user drops the membership type of
 * {@code joinGroup(group, metadata)}, and through a user federation provider a write would reach its store, which the source already wrote.
 * The user cache is evicted before and after, with the old and the new username and email.
 */
final class UserWriter {

    private final KeycloakSession session;
    private final RealmModel realm;

    UserWriter(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realm = realm;
    }

    void upsert(UserUpsert item) {
        // Only local rows can conflict; a lookup through session.users() would ask the federation, which may import the user under another ID
        UserProvider local = UserStoragePrivateUtil.userLocalStorage(session);
        if (item.username() != null) {
            checkOwner("username", local.getUserByUsername(realm, item.username()), item.userId());
        }
        if (item.email() != null && !realm.isDuplicateEmailsAllowed()) {
            checkOwner("email", local.getUserByEmail(realm, item.email()), item.userId());
        }
        UserCache cache = session.getProvider(UserCache.class);
        UserModel user = local.getUserById(realm, item.userId());
        if (user == null) {
            if (item.username() == null) {
                throw new MissingReferenceException(MissingReference.Kind.USER, item.userId(), "user " + item.userId() + " does not exist and the item has no username");
            }
            user = session.users().addUser(realm, item.userId(), item.username(), false, false);
        } else {
            if (cache != null) {
                cache.evict(realm, user);
            }
            if (item.username() != null && !item.username().equalsIgnoreCase(user.getUsername())) {
                user.setUsername(item.username());
            }
        }
        scalars(user, item);
        if (item.credentials() != null) {
            credentials(user, item.credentials());
        }
        if (item.realmRoles() != null) {
            realmRoles(user, item.realmRoles());
        }
        if (item.clientRoles() != null) {
            clientRoles(user, item.clientRoles());
        }
        if (item.groups() != null) {
            groups(user, item.groups());
        }
        if (item.identityProviderLinks() != null) {
            identityProviderLinks(user, item.identityProviderLinks());
        }
        if (item.organizations() != null || item.organizationGroups() != null) {
            OrganizationProvider organizations = session.getProvider(OrganizationProvider.class);
            if (item.organizations() != null) {
                organizations(organizations, user, item.organizations());
            }
            if (item.organizationGroups() != null) {
                organizationGroups(organizations, user, item.organizationGroups());
            }
        }
        if (item.consents() != null) {
            consents(user, item.consents());
        }
        if (cache != null) {
            cache.evict(realm, user);
        }
    }

    /**
     * Removes the user's local copy; the user removed event then removes its sessions (R-APL-11).
     * The pre-removal event lets the organization cache forget the memberships, as Keycloak's own removal does.
     */
    void delete(UserDelete item) {
        UserProvider local = UserStoragePrivateUtil.userLocalStorage(session);
        UserModel user = local.getUserById(realm, item.userId());
        if (user == null) {
            return;
        }
        UserCache cache = session.getProvider(UserCache.class);
        if (cache != null) {
            cache.evict(realm, user);
        }
        session.getKeycloakSessionFactory().publish(new UserModel.UserPreRemovedEvent() {
            @Override
            public RealmModel getRealm() {
                return realm;
            }

            @Override
            public UserModel getUser() {
                return user;
            }

            @Override
            public KeycloakSession getKeycloakSession() {
                return session;
            }
        });
        new UserManager(session).removeUser(realm, user, local);
    }

    // TM-13: names the user IDs, not the username or email, which reach the proxy's status and logs
    private static void checkOwner(String field, UserModel owner, String userId) {
        if (owner != null && !owner.getId().equals(userId)) {
            throw new NotApplicableException("the " + field + " of user " + userId + " belongs to user " + owner.getId());
        }
    }

    // R-APL-30, D-266: the reader always fills the email, the names, the creation time and the federation link, so null there means empty
    private void scalars(UserModel user, UserUpsert item) {
        if (!Objects.equals(item.email(), user.getEmail())) {
            user.setEmail(item.email());
        }
        if (item.emailVerified() != null) {
            user.setEmailVerified(item.emailVerified());
        }
        if (!Objects.equals(item.firstName(), user.getFirstName())) {
            user.setFirstName(item.firstName());
        }
        if (!Objects.equals(item.lastName(), user.getLastName())) {
            user.setLastName(item.lastName());
        }
        if (item.enabled() != null) {
            user.setEnabled(item.enabled());
        }
        if (!Objects.equals(item.createdTimestamp(), user.getCreatedTimestamp())) {
            user.setCreatedTimestamp(item.createdTimestamp());
        }
        if (item.notBefore() != null) {
            session.users().setNotBeforeForUser(realm, user, item.notBefore());
        }
        if (!Objects.equals(item.federationLink(), user.getFederationLink())) {
            if (item.federationLink() != null && realm.getComponent(item.federationLink()) == null) {
                throw new MissingReferenceException(MissingReference.Kind.USER_FEDERATION_PROVIDER, item.federationLink(), "user federation provider " + item.federationLink() + " does not exist");
            }
            user.setFederationLink(item.federationLink());
        }
        if (item.requiredActions() != null) {
            Set<String> wanted = new HashSet<>(item.requiredActions());
            user.getRequiredActionsStream().filter(action -> !wanted.contains(action)).toList().forEach(user::removeRequiredAction);
            Set<String> present = user.getRequiredActionsStream().collect(Collectors.toSet());
            wanted.stream().filter(action -> !present.contains(action)).forEach(user::addRequiredAction);
        }
        if (item.attributes() != null) {
            Map<String, List<String>> present = new HashMap<>(user.getAttributes());
            present.keySet().removeAll(Set.of(UserModel.USERNAME, UserModel.EMAIL, UserModel.FIRST_NAME, UserModel.LAST_NAME));
            present.keySet().stream().filter(name -> !item.attributes().containsKey(name)).toList().forEach(user::removeAttribute);
            item.attributes().forEach((name, values) -> {
                if (!Objects.equals(present.get(name), values)) {
                    user.setAttribute(name, values);
                }
            });
        }
    }

    private static void credentials(UserModel user, List<CredentialSnapshot> wanted) {
        SubjectCredentialManager credentials = user.credentialManager();
        Set<String> wantedIds = wanted.stream().map(CredentialSnapshot::id).collect(Collectors.toSet());
        credentials.getStoredCredentialsStream().map(CredentialModel::getId).filter(id -> !wantedIds.contains(id)).toList()
                .forEach(credentials::removeStoredCredentialById);
        for (CredentialSnapshot snapshot : wanted) {
            CredentialModel credential = new CredentialModel();
            credential.setId(snapshot.id());
            credential.setType(snapshot.type());
            credential.setUserLabel(snapshot.userLabel());
            credential.setCreatedDate(snapshot.createdDate());
            credential.setSecretData(snapshot.secretData());
            credential.setCredentialData(snapshot.credentialData());
            if (credentials.getStoredCredentialById(snapshot.id()) != null) {
                credentials.updateStoredCredential(credential);
            } else {
                credentials.createStoredCredential(credential);
            }
        }
        List<String> order = wanted.stream().map(CredentialSnapshot::id).toList();
        if (!credentials.getStoredCredentialsStream().map(CredentialModel::getId).toList().equals(order)) {
            String previous = null;
            for (String id : order) {
                credentials.moveStoredCredentialTo(id, previous);
                previous = id;
            }
        }
    }

    private void realmRoles(UserModel user, List<String> names) {
        roles(user, realmRolesOf(names), false);
    }

    Set<RoleModel> realmRolesOf(List<String> names) {
        Set<RoleModel> wanted = new HashSet<>();
        for (String name : names) {
            RoleModel role = realm.getRole(name);
            if (role == null) {
                throw new MissingReferenceException(MissingReference.Kind.REALM_ROLE, name, "realm role " + name + " does not exist");
            }
            wanted.add(role);
        }
        return wanted;
    }

    private void clientRoles(UserModel user, Map<String, List<String>> names) {
        roles(user, clientRolesOf(names), true);
    }

    Set<RoleModel> clientRolesOf(Map<String, List<String>> names) {
        Set<RoleModel> wanted = new HashSet<>();
        names.forEach((clientId, roleNames) -> {
            ClientModel client = client(clientId);
            for (String name : roleNames) {
                RoleModel role = client.getRole(name);
                if (role == null) {
                    throw new MissingReferenceException(MissingReference.Kind.CLIENT_ROLE, clientId + "/" + name, "client role " + name + " of client " + clientId + " does not exist");
                }
                wanted.add(role);
            }
        });
        return wanted;
    }

    private static void roles(UserModel user, Set<RoleModel> wanted, boolean clientRoles) {
        Set<String> wantedIds = wanted.stream().map(RoleModel::getId).collect(Collectors.toSet());
        List<RoleModel> present = user.getRoleMappingsStream().filter(role -> role.isClientRole() == clientRoles).toList();
        present.stream().filter(role -> !wantedIds.contains(role.getId())).forEach(user::deleteRoleMapping);
        Set<String> presentIds = present.stream().map(RoleModel::getId).collect(Collectors.toSet());
        wanted.stream().filter(role -> !presentIds.contains(role.getId())).forEach(user::grantRole);
    }

    private ClientModel client(String clientId) {
        ClientModel client = realm.getClientByClientId(clientId);
        if (client == null) {
            throw new MissingReferenceException(MissingReference.Kind.CLIENT, clientId, "client " + clientId + " does not exist");
        }
        return client;
    }

    private void groups(UserModel user, List<String> paths) {
        Map<String, GroupModel> wanted = new LinkedHashMap<>();
        for (String path : paths) {
            GroupModel group = groupOf(path);
            wanted.put(group.getId(), group);
        }
        List<GroupModel> present = user.getGroupsStream().filter(group -> group.getType() != GroupModel.Type.ORGANIZATION).toList();
        present.stream().filter(group -> !wanted.containsKey(group.getId())).forEach(user::leaveGroup);
        Set<String> presentIds = present.stream().map(GroupModel::getId).collect(Collectors.toSet());
        wanted.values().stream().filter(group -> !presentIds.contains(group.getId())).forEach(user::joinGroup);
    }

    GroupModel groupOf(String path) {
        GroupModel group = KeycloakModelUtils.findGroupByPath(session, realm, path);
        if (group == null || group.getType() == GroupModel.Type.ORGANIZATION) {
            throw new MissingReferenceException(MissingReference.Kind.GROUP, path, "group " + path + " does not exist");
        }
        return group;
    }

    void identityProviderLinks(UserModel user, List<IdentityProviderLink> links) {
        Map<String, IdentityProviderLink> wanted = new LinkedHashMap<>();
        for (IdentityProviderLink link : links) {
            if (session.identityProviders().getByAlias(link.alias()) == null) {
                throw new MissingReferenceException(MissingReference.Kind.IDENTITY_PROVIDER, link.alias(), "identity provider " + link.alias() + " does not exist");
            }
            wanted.put(link.alias(), link);
        }
        Map<String, FederatedIdentityModel> present = session.users().getFederatedIdentitiesStream(realm, user)
                .collect(Collectors.toMap(FederatedIdentityModel::getIdentityProvider, link -> link));
        for (FederatedIdentityModel link : present.values()) {
            IdentityProviderLink match = wanted.get(link.getIdentityProvider());
            if (match == null || !Objects.equals(match.userId(), link.getUserId())) {
                session.users().removeFederatedIdentity(realm, user, link.getIdentityProvider());
            }
        }
        for (IdentityProviderLink link : wanted.values()) {
            FederatedIdentityModel model = new FederatedIdentityModel(link.alias(), link.userId(), link.username(), link.token());
            FederatedIdentityModel current = present.get(link.alias());
            if (current == null || !Objects.equals(current.getUserId(), link.userId())) {
                session.users().addFederatedIdentity(realm, user, model);
            } else if (!Objects.equals(current.getUserName(), link.username()) || !Objects.equals(current.getToken(), link.token())) {
                session.users().updateFederatedIdentity(realm, user, model);
            }
        }
    }

    // D-24: removeMember deletes a managed member, and only 26.8 has updateMembershipType.
    // Rejoining through addMember or addManagedMember also invalidates the cached membership type, which group events do not.
    private void organizations(OrganizationProvider provider, UserModel user, List<OrganizationMembership> memberships) {
        Map<String, OrganizationMembership> wanted = new LinkedHashMap<>();
        for (OrganizationMembership membership : memberships) {
            organization(provider, membership.alias());
            wanted.put(membership.alias(), membership);
        }
        if (provider == null) {
            return;
        }
        Map<String, OrganizationModel> present = new HashMap<>();
        provider.getByMember(user).forEach(organization -> present.put(organization.getAlias(), organization));
        for (OrganizationModel organization : present.values()) {
            OrganizationMembership membership = wanted.get(organization.getAlias());
            boolean managed = provider.isManagedMember(organization, user);
            if (membership == null) {
                if (managed) {
                    rejoin(provider, organization, user, false);
                }
                provider.removeMember(organization, user);
            } else if (managed != OrganizationMembership.MANAGED.equals(membership.membershipType())) {
                rejoin(provider, organization, user, !managed);
            }
        }
        for (OrganizationMembership membership : wanted.values()) {
            if (!present.containsKey(membership.alias())) {
                join(provider, provider.getByAlias(membership.alias()), user, OrganizationMembership.MANAGED.equals(membership.membershipType()));
            }
        }
    }

    // addMember sees a member of an organization group as a member, because those are subgroups of the internal group;
    // organizationGroups joins the wanted ones again.
    private void rejoin(OrganizationProvider provider, OrganizationModel organization, UserModel user, boolean managed) {
        inOrganization(organization, () -> {
            provider.getOrganizationGroupsByMember(organization, user).toList().forEach(user::leaveGroup);
            user.leaveGroup(provider.getOrganizationGroup(organization));
        });
        join(provider, organization, user, managed);
    }

    private static void join(OrganizationProvider provider, OrganizationModel organization, UserModel user, boolean managed) {
        boolean added = managed ? provider.addManagedMember(organization, user) : provider.addMember(organization, user);
        if (!added) {
            throw new ModelException("could not add user " + user.getId() + " to organization " + organization.getAlias());
        }
    }

    // Keycloak rejects changes to an organization's internal group unless the organization is in the context, as JpaOrganizationProvider sets it.
    private void inOrganization(OrganizationModel organization, Runnable change) {
        OrganizationModel current = session.getContext().getOrganization();
        session.getContext().setOrganization(organization);
        try {
            change.run();
        } finally {
            session.getContext().setOrganization(current);
        }
    }

    private void organizationGroups(OrganizationProvider provider, UserModel user, List<OrganizationGroupMembership> memberships) {
        Map<String, GroupModel> wanted = new LinkedHashMap<>();
        for (OrganizationGroupMembership membership : memberships) {
            GroupModel group = organizationGroupOf(provider, membership);
            wanted.put(group.getId(), group);
        }
        if (provider == null) {
            return;
        }
        List<GroupModel> present = new ArrayList<>();
        provider.getByMember(user).forEach(organization -> provider.getOrganizationGroupsByMember(organization, user).forEach(present::add));
        present.stream().filter(group -> !wanted.containsKey(group.getId())).forEach(user::leaveGroup);
        Set<String> presentIds = present.stream().map(GroupModel::getId).collect(Collectors.toSet());
        wanted.values().stream().filter(group -> !presentIds.contains(group.getId())).forEach(user::joinGroup);
    }

    GroupModel organizationGroupOf(OrganizationProvider provider, OrganizationGroupMembership membership) {
        OrganizationModel organization = organization(provider, membership.organizationAlias());
        GroupModel group = KeycloakModelUtils.findGroupByPath(session, realm, organization, membership.groupPath());
        if (group == null) {
            throw new MissingReferenceException(MissingReference.Kind.ORGANIZATION_GROUP, membership.organizationAlias() + membership.groupPath(),
                    "group " + membership.groupPath() + " of organization " + membership.organizationAlias() + " does not exist");
        }
        return group;
    }

    static OrganizationModel organization(OrganizationProvider provider, String alias) {
        OrganizationModel organization = provider == null ? null : provider.getByAlias(alias);
        if (organization == null) {
            throw new MissingReferenceException(MissingReference.Kind.ORGANIZATION, alias, "organization " + alias + " does not exist");
        }
        return organization;
    }

    // D-22: the target sets the consents' times
    void consents(UserModel user, List<ConsentSnapshot> consents) {
        Map<String, UserConsentModel> wanted = new LinkedHashMap<>();
        for (ConsentSnapshot snapshot : consents) {
            ClientModel client = client(snapshot.clientId());
            UserConsentModel consent = new UserConsentModel(client);
            for (String name : snapshot.clientScopes() == null ? List.<String>of() : snapshot.clientScopes()) {
                consent.addGrantedClientScope(clientScope(name));
            }
            if (Boolean.TRUE.equals(snapshot.clientGranted())) {
                consent.addGrantedClientScope(client);
            }
            wanted.put(client.getId(), consent);
        }
        session.users().getConsentsStream(realm, user.getId())
                .map(consent -> consent.getClient().getId())
                .filter(id -> !wanted.containsKey(id))
                .toList()
                .forEach(id -> session.users().revokeConsentForClient(realm, user.getId(), id));
        for (Map.Entry<String, UserConsentModel> entry : wanted.entrySet()) {
            UserConsentModel present = session.users().getConsentByClient(realm, user.getId(), entry.getKey());
            if (present == null) {
                session.users().addConsent(realm, user.getId(), entry.getValue());
            } else if (!scopeIds(present).equals(scopeIds(entry.getValue()))) {
                session.users().updateConsent(realm, user.getId(), entry.getValue());
            }
        }
    }

    // R-SPI-71: only the realm's client scopes; the client itself comes as the snapshot's flag
    private ClientScopeModel clientScope(String name) {
        ClientScopeModel scope = name == null || name.isBlank() ? null : realm.getClientScopesStream().filter(s -> name.equals(s.getName())).findFirst().orElse(null);
        if (scope == null) {
            throw new MissingReferenceException(MissingReference.Kind.CLIENT_SCOPE, name, "client scope " + name + " does not exist");
        }
        return scope;
    }

    private static Set<String> scopeIds(UserConsentModel consent) {
        return consent.getGrantedClientScopes().stream().map(ClientScopeModel::getId).collect(Collectors.toSet());
    }
}
