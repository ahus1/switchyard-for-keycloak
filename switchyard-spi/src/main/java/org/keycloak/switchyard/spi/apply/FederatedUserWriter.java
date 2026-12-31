// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.keycloak.credential.CredentialModel;
import org.keycloak.credential.UserCredentialStore;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.OrganizationModel;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.cache.CacheRealmProvider;
import org.keycloak.models.cache.UserCache;
import org.keycloak.models.cache.infinispan.UserCacheSession;
import org.keycloak.models.cache.infinispan.organization.InfinispanOrganizationProvider;
import org.keycloak.organization.OrganizationProvider;
import org.keycloak.storage.StorageId;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.keycloak.switchyard.common.CredentialSnapshot;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.OrganizationGroupMembership;
import org.keycloak.switchyard.common.OrganizationMembership;
import org.keycloak.switchyard.spi.user.DetachedFederatedUser;
import org.keycloak.switchyard.spi.user.FederatedStorageProxy;

/**
 * Applies a {@code FEDERATED_USER_UPSERT} and removes a user without import, through federated storage only (R-APL-24, R-APL-11, D-114, D-115).
 * <p>
 * Nothing here calls the user federation provider: the writes take the user ID or a {@link DetachedFederatedUser}.
 * The consents and identity provider links go through {@code session.users()}, which sends them to federated storage by the user ID and
 * invalidates their cache entries; group memberships go to federated storage directly, so the organization cache entries of the user are
 * invalidated here, as Keycloak's organization provider does when it adds or removes a member.
 */
final class FederatedUserWriter {

    private final KeycloakSession session;
    private final RealmModel realm;
    private final UserWriter users;

    FederatedUserWriter(KeycloakSession session, RealmModel realm, UserWriter users) {
        this.session = session;
        this.realm = realm;
        this.users = users;
    }

    static boolean isFederated(String userId) {
        return !StorageId.isLocalStorage(userId);
    }

    void upsert(FederatedUserUpsert item) {
        String userId = item.userId();
        String federationLink = new StorageId(userId).getProviderId();
        if (item.federationLink() != null && !item.federationLink().equals(federationLink)) {
            throw new NotApplicableException("user " + userId + " does not belong to user federation provider " + item.federationLink());
        }
        if (realm.getComponent(federationLink) == null) {
            throw new MissingReferenceException(MissingReference.Kind.USER_FEDERATION_PROVIDER, federationLink, "user federation provider " + federationLink + " does not exist");
        }
        UserModel user = DetachedFederatedUser.of(userId, federationLink);
        UserFederatedStorageProvider storage = storage();
        evict(user);
        if (item.notBefore() != null) {
            storage.setNotBeforeForUser(realm, userId, item.notBefore());
        }
        if (item.attributes() != null) {
            attributes(storage, userId, item.attributes());
        }
        if (item.requiredActions() != null) {
            Set<String> wanted = new HashSet<>(item.requiredActions());
            List<String> present = storage.getRequiredActionsStream(realm, userId).toList();
            present.stream().filter(action -> !wanted.contains(action)).forEach(action -> storage.removeRequiredAction(realm, userId, action));
            wanted.stream().filter(action -> !present.contains(action)).forEach(action -> storage.addRequiredAction(realm, userId, action));
        }
        if (item.credentials() != null) {
            credentials(storage, user, item.credentials());
        }
        if (item.realmRoles() != null) {
            roles(storage, userId, users.realmRolesOf(item.realmRoles()), false);
        }
        if (item.clientRoles() != null) {
            roles(storage, userId, users.clientRolesOf(item.clientRoles()), true);
        }
        if (item.groups() != null) {
            List<GroupModel> wanted = item.groups().stream().map(users::groupOf).toList();
            groups(storage, user, wanted, group -> group.getType() != GroupModel.Type.ORGANIZATION);
        }
        if (item.organizations() != null || item.organizationGroups() != null) {
            OrganizationProvider organizations = session.getProvider(OrganizationProvider.class);
            if (item.organizations() != null) {
                List<GroupModel> wanted = new ArrayList<>();
                for (OrganizationMembership membership : item.organizations()) {
                    wanted.add(organizations.getOrganizationGroup(UserWriter.organization(organizations, membership.alias())));
                }
                // a user without import is always an unmanaged member, as Keycloak's managed membership needs a stored user
                groups(storage, user, wanted, group -> group.getType() == GroupModel.Type.ORGANIZATION && group.getParentId() == null);
            }
            if (item.organizationGroups() != null) {
                List<GroupModel> wanted = new ArrayList<>();
                for (OrganizationGroupMembership membership : item.organizationGroups()) {
                    wanted.add(users.organizationGroupOf(organizations, membership));
                }
                groups(storage, user, wanted, group -> group.getType() == GroupModel.Type.ORGANIZATION && group.getParentId() != null);
            }
        }
        if (item.identityProviderLinks() != null) {
            users.identityProviderLinks(user, item.identityProviderLinks());
        }
        if (item.consents() != null) {
            users.consents(user, item.consents());
        }
        evict(user);
    }

    /**
     * Removes the user's data from federated storage, as {@code UserStorageManager.removeUser} does around the federation's own removal,
     * which the apply never calls, as it would remove the user from the federation's store (D-115).
     * The pre-removal event comes before the removal, so the organization cache still finds the user's organizations.
     */
    void delete(String userId) {
        UserModel user = DetachedFederatedUser.of(userId, new StorageId(userId).getProviderId());
        evict(user);
        users.identityProviderLinks(user, List.of());
        users.consents(user, List.of());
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
        storage().preRemove(realm, user);
        session.getKeycloakSessionFactory().publish(new UserModel.UserRemovedEvent() {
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
        evict(user);
    }

    private UserFederatedStorageProvider storage() {
        return FederatedStorageProxy.unwrap(UserStorageUtil.userFederatedStorage(session));
    }

    private void evict(UserModel user) {
        UserCache cache = session.getProvider(UserCache.class);
        if (cache != null) {
            // the external ID stands in for the username, which the detached model lacks
            cache.evict(realm, DetachedFederatedUser.of(user.getId(), user.getFederationLink(), new StorageId(user.getId()).getExternalId()));
        }
    }

    private void attributes(UserFederatedStorageProvider storage, String userId, Map<String, List<String>> wanted) {
        Map<String, List<String>> present = new LinkedHashMap<>(storage.getAttributes(realm, userId));
        present.keySet().stream().filter(name -> !wanted.containsKey(name)).toList().forEach(name -> storage.removeAttribute(realm, userId, name));
        wanted.forEach((name, values) -> {
            if (!Objects.equals(present.get(name), values)) {
                storage.setAttribute(realm, userId, name, values);
            }
        });
    }

    // created with their IDs, then put in the item's order, as the user's local credentials (UserWriter)
    private void credentials(UserFederatedStorageProvider storage, UserModel user, List<CredentialSnapshot> wanted) {
        String userId = user.getId();
        Set<String> wantedIds = wanted.stream().map(CredentialSnapshot::id).collect(Collectors.toSet());
        storage.getStoredCredentialsStream(realm, userId).map(CredentialModel::getId).filter(id -> !wantedIds.contains(id)).toList()
                .forEach(id -> storage.removeStoredCredential(realm, userId, id));
        for (CredentialSnapshot snapshot : wanted) {
            CredentialModel credential = new CredentialModel();
            credential.setId(snapshot.id());
            credential.setType(snapshot.type());
            credential.setUserLabel(snapshot.userLabel());
            credential.setCreatedDate(snapshot.createdDate());
            credential.setSecretData(snapshot.secretData());
            credential.setCredentialData(snapshot.credentialData());
            if (storage.getStoredCredentialById(realm, userId, snapshot.id()) != null) {
                storage.updateCredential(realm, userId, credential);
            } else {
                storage.createCredential(realm, userId, credential);
            }
        }
        List<String> order = wanted.stream().map(CredentialSnapshot::id).toList();
        if (!storage.getStoredCredentialsStream(realm, userId).map(CredentialModel::getId).toList().equals(order)) {
            if (!(storage instanceof UserCredentialStore store)) {
                throw new IllegalStateException("federated storage " + storage.getClass().getName() + " cannot order credentials");
            }
            String previous = null;
            for (String id : order) {
                store.moveCredentialTo(realm, user, id, previous);
                previous = id;
            }
        }
    }

    private void roles(UserFederatedStorageProvider storage, String userId, Set<RoleModel> wanted, boolean clientRoles) {
        Set<String> wantedIds = wanted.stream().map(RoleModel::getId).collect(Collectors.toSet());
        List<RoleModel> present = storage.getRoleMappingsStream(realm, userId).filter(role -> role.isClientRole() == clientRoles).toList();
        present.stream().filter(role -> !wantedIds.contains(role.getId())).forEach(role -> storage.deleteRoleMapping(realm, userId, role));
        Set<String> presentIds = present.stream().map(RoleModel::getId).collect(Collectors.toSet());
        wanted.stream().filter(role -> !presentIds.contains(role.getId())).forEach(role -> storage.grantRole(realm, userId, role));
    }

    // the exact set of the user's groups that the filter selects
    private void groups(UserFederatedStorageProvider storage, UserModel user, List<GroupModel> wanted, Predicate<GroupModel> kind) {
        String userId = user.getId();
        Set<String> wantedIds = wanted.stream().map(GroupModel::getId).collect(Collectors.toSet());
        List<GroupModel> present = storage.getGroupsStream(realm, userId).filter(kind).toList();
        Set<String> presentIds = present.stream().map(GroupModel::getId).collect(Collectors.toSet());
        List<GroupModel> left = present.stream().filter(group -> !wantedIds.contains(group.getId())).toList();
        List<GroupModel> joined = wanted.stream().filter(group -> !presentIds.contains(group.getId())).distinct().toList();
        left.forEach(group -> storage.leaveGroup(realm, userId, group));
        joined.forEach(group -> storage.joinGroup(realm, userId, group));
        Stream.concat(left.stream(), joined.stream()).map(GroupModel::getOrganization).filter(Objects::nonNull).distinct()
                .forEach(organization -> invalidateMembership(organization, user));
    }

    // what InfinispanOrganizationProvider.registerMemberInvalidation does, which is not public; the keys are the same in 26.6 and 26.8
    private void invalidateMembership(OrganizationModel organization, UserModel user) {
        if (session.getProvider(UserCache.class) instanceof UserCacheSession cache) {
            cache.registerInvalidation(realm.getId() + ".org.member." + user.getId() + ".orgs");
            cache.registerInvalidation(realm.getId() + ".org." + organization.getId() + ".member." + user.getId() + ".membership");
            cache.registerInvalidation(realm.getId() + ".org." + organization.getId() + ".member." + user.getId() + ".groups");
        }
        CacheRealmProvider realms = session.getProvider(CacheRealmProvider.class);
        if (realms != null) {
            realms.registerInvalidation(InfinispanOrganizationProvider.cacheKeyOrgMemberCount(realm, organization));
        }
    }
}
