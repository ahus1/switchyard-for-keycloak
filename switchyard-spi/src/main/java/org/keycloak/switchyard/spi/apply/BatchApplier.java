// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.keycloak.credential.CredentialModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.PasswordCredential;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Applies the items of a batch with the model APIs, never with an {@code EventBuilder}, so the target records no events (R-APL-10).
 */
final class BatchApplier {

    private final KeycloakSession session;
    private final RealmModel realm;
    private final SessionWriter sessions = new SessionWriter();

    BatchApplier(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realm = realm;
    }

    void apply(SwitchyardPayload item) {
        switch (item) {
            case UserUpsert upsert -> upsertUser(upsert);
            case SessionSync sync -> syncSession(onlineOnly(sync.offline(), sync));
            case SessionLogout logout -> logout(onlineOnly(logout.offline(), logout));
            case UserDelete delete -> throw notYetSupported(delete);
            case UserLogout logout -> throw notYetSupported(logout);
            case GrantRevoke revoke -> throw notYetSupported(revoke);
        }
    }

    // T-21 defines these items on the wire; T-25 … T-27 apply them.
    private static <T extends SwitchyardPayload> T onlineOnly(Boolean offline, T item) {
        if (Boolean.TRUE.equals(offline)) {
            throw notYetSupported(item);
        }
        return item;
    }

    private static NotApplicableException notYetSupported(SwitchyardPayload item) {
        return new NotApplicableException("this version does not apply " + item.getClass().getSimpleName() + " items yet");
    }

    private void upsertUser(UserUpsert item) {
        UserModel user = session.users().getUserById(realm, item.userId());
        if (item.username() != null) {
            UserModel owner = session.users().getUserByUsername(realm, item.username());
            if (owner != null && !owner.getId().equals(item.userId())) {
                throw new NotApplicableException("username " + item.username() + " belongs to another user");
            }
        }
        if (user == null) {
            if (item.username() == null) {
                throw new NotApplicableException("user " + item.userId() + " does not exist and the item has no username");
            }
            user = session.users().addUser(realm, item.userId(), item.username(), false, false);
        } else if (item.username() != null && !item.username().equalsIgnoreCase(user.getUsername())) {
            user.setUsername(item.username());
        }
        if (item.email() != null) {
            user.setEmail(item.email());
        }
        if (item.emailVerified() != null) {
            user.setEmailVerified(item.emailVerified());
        }
        if (item.firstName() != null) {
            user.setFirstName(item.firstName());
        }
        if (item.lastName() != null) {
            user.setLastName(item.lastName());
        }
        if (item.enabled() != null) {
            user.setEnabled(item.enabled());
        }
        if (item.createdTimestamp() != null) {
            user.setCreatedTimestamp(item.createdTimestamp());
        }
        if (item.password() != null) {
            replacePassword(user, item.password());
        }
        if (item.realmRoles() != null) {
            setRealmRoles(user, item.realmRoles());
        }
    }

    private static void replacePassword(UserModel user, PasswordCredential password) {
        CredentialModel credential = new CredentialModel();
        credential.setId(password.id());
        credential.setType(password.type() == null ? "password" : password.type());
        credential.setCreatedDate(password.createdDate());
        credential.setSecretData(password.secretData());
        credential.setCredentialData(password.credentialData());
        SubjectCredentialManager credentials = user.credentialManager();
        if (credentials.getStoredCredentialById(password.id()) != null) {
            credentials.updateStoredCredential(credential);
        } else {
            credentials.createStoredCredential(credential);
        }
        credentials.getStoredCredentialsByTypeStream(credential.getType())
                .map(CredentialModel::getId)
                .filter(id -> !id.equals(password.id()))
                .toList()
                .forEach(credentials::removeStoredCredentialById);
    }

    private void setRealmRoles(UserModel user, List<String> names) {
        Set<RoleModel> wanted = new HashSet<>();
        Set<String> wantedIds = new HashSet<>();
        for (String name : names) {
            RoleModel role = realm.getRole(name);
            if (role == null) {
                throw new NotApplicableException("realm role " + name + " does not exist");
            }
            wanted.add(role);
            wantedIds.add(role.getId());
        }
        user.getRealmRoleMappingsStream().filter(role -> !wantedIds.contains(role.getId())).toList().forEach(user::deleteRoleMapping);
        Set<String> present = new HashSet<>();
        user.getRealmRoleMappingsStream().forEach(role -> present.add(role.getId()));
        wanted.stream().filter(role -> !present.contains(role.getId())).forEach(user::grantRole);
    }

    private void syncSession(SessionSync item) {
        UserSessionModel userSession = session.sessions().getUserSession(realm, item.sessionId());
        if (userSession == null) {
            sessions.create(session, realm, item, false);
        } else {
            sessions.update(session, realm, userSession, item);
        }
    }

    private void logout(SessionLogout item) {
        UserSessionModel userSession = session.sessions().getUserSession(realm, item.sessionId());
        if (userSession != null) {
            session.sessions().removeUserSession(realm, userSession);
        }
    }
}
