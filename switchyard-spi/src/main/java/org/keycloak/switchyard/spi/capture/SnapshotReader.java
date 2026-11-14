// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.keycloak.credential.CredentialModel;
import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.credential.PasswordCredentialModel;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.PasswordCredential;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.UserUpsert;

/**
 * Reads the wire snapshots from the model inside the triggering transaction (R-SPI-6, R-SPI-7, R-SPI-8).
 */
final class SnapshotReader {

    private SnapshotReader() {
    }

    static UserUpsert user(UserModel user) {
        PasswordCredential password = user.credentialManager().getStoredCredentialsByTypeStream(PasswordCredentialModel.TYPE)
                .findFirst()
                .map(SnapshotReader::password)
                .orElse(null);
        List<String> roles = user.getRealmRoleMappingsStream().map(RoleModel::getName).sorted().toList();
        return new UserUpsert(user.getId(), user.getUsername(), user.getEmail(), user.isEmailVerified(), user.getFirstName(), user.getLastName(),
                user.isEnabled(), user.getCreatedTimestamp(), password, roles);
    }

    // The model has no accessor for the credential priority, so it is not sent.
    private static PasswordCredential password(CredentialModel credential) {
        return new PasswordCredential(credential.getId(), credential.getType(), credential.getCreatedDate(), credential.getSecretData(),
                credential.getCredentialData(), null);
    }

    static SessionSync session(UserSessionModel userSession) {
        List<ClientSessionSnapshot> clients = new ArrayList<>();
        for (AuthenticatedClientSessionModel clientSession : userSession.getAuthenticatedClientSessions().values()) {
            clients.add(new ClientSessionSnapshot(clientSession.getClient().getClientId(), clientSession.getRedirectUri(), clientSession.getAction(),
                    clientSession.getStarted(), timestamp(clientSession), new HashMap<>(clientSession.getNotes())));
        }
        Map<String, String> notes = new HashMap<>(userSession.getNotes());
        return new SessionSync(userSession.getId(), userSession.getUser().getId(), userSession.getLoginUsername(), userSession.getIpAddress(),
                userSession.getAuthMethod(), userSession.isRememberMe(), userSession.getStarted(), userSession.getLastSessionRefresh(), notes, clients);
    }

    // DV-1: the only deprecated Keycloak API the SPI uses.
    @SuppressWarnings("removal")
    private static int timestamp(AuthenticatedClientSessionModel clientSession) {
        return clientSession.getTimestamp();
    }
}
