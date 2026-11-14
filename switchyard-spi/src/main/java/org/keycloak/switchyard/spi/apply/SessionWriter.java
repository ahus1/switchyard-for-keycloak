// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.SessionSync;

/**
 * Creates and updates replicated user sessions that keep the start times of the source cluster (D-7, R-APL-4, R-APL-5).
 * <p>
 * {@code UserSessionProvider.createUserSession} always starts a session now, which would make tokens issued on the source look
 * older than the session. Writing through the persister stores the original start time, and the session provider then loads
 * the session from the database.
 */
final class SessionWriter {

    UserSessionModel create(KeycloakSession session, RealmModel realm, SessionSync data) {
        UserModel user = session.users().getUserById(realm, data.userId());
        if (user == null) {
            throw new NotApplicableException("user " + data.userId() + " does not exist");
        }
        if (data.started() == null) {
            throw new NotApplicableException("session " + data.sessionId() + " does not exist and the item has no start time");
        }
        session.getProvider(UserSessionPersisterProvider.class).createUserSession(new DetachedUserSession(realm, user, data), false);
        UserSessionModel userSession = session.sessions().getUserSession(realm, data.sessionId());
        if (userSession == null) {
            throw new IllegalStateException("user session " + data.sessionId() + " was written but cannot be loaded");
        }
        upsertClientSessions(session, realm, userSession, data);
        return userSession;
    }

    void update(KeycloakSession session, RealmModel realm, UserSessionModel userSession, SessionSync data) {
        if (!userSession.getUser().getId().equals(data.userId())) {
            throw new NotApplicableException("session " + data.sessionId() + " belongs to another user");
        }
        if (data.lastSessionRefresh() != null && data.lastSessionRefresh() > userSession.getLastSessionRefresh()) {
            userSession.setLastSessionRefresh(data.lastSessionRefresh());
        }
        upsertClientSessions(session, realm, userSession, data);
    }

    private void upsertClientSessions(KeycloakSession session, RealmModel realm, UserSessionModel userSession, SessionSync data) {
        if (data.clientSessions() == null) {
            return;
        }
        for (ClientSessionSnapshot snapshot : data.clientSessions()) {
            ClientModel client = realm.getClientByClientId(snapshot.clientId());
            if (client == null) {
                throw new NotApplicableException("client " + snapshot.clientId() + " does not exist");
            }
            AuthenticatedClientSessionModel clientSession = userSession.getAuthenticatedClientSessionByClient(client.getId());
            if (clientSession == null) {
                clientSession = session.sessions().createClientSession(realm, client, userSession);
            }
            if (snapshot.redirectUri() != null) {
                clientSession.setRedirectUri(snapshot.redirectUri());
            }
            if (snapshot.action() != null) {
                clientSession.setAction(snapshot.action());
            }
            if (snapshot.notes() != null) {
                snapshot.notes().forEach(clientSession::setNote);
            }
            // getStarted() reads this note
            if (snapshot.started() != null) {
                clientSession.setNote(AuthenticatedClientSessionModel.STARTED_AT_NOTE, String.valueOf(snapshot.started()));
            }
            if (snapshot.timestamp() != null) {
                setTimestamp(clientSession, snapshot.timestamp());
            }
        }
    }

    // DV-1: deprecated for removal without replacement; approved exception
    @SuppressWarnings("removal")
    private static void setTimestamp(AuthenticatedClientSessionModel clientSession, int timestamp) {
        if (timestamp > clientSession.getTimestamp()) {
            clientSession.setTimestamp(timestamp);
        }
    }
}
