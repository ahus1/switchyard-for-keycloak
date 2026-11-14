// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.session.UserSessionPersisterProvider;

/**
 * Creates a replicated user session that keeps the start time of the source cluster (D-7, R-APL-4).
 * <p>
 * {@code UserSessionProvider.createUserSession} always starts a session now, which would make tokens issued on the source look
 * older than the session. Writing through the persister stores the original start time, and the session provider then loads
 * the session from the database.
 */
public final class SessionWriter {

    public UserSessionModel create(KeycloakSession session, RealmModel realm, SessionData data) {
        UserModel user = session.users().getUserById(realm, data.userId());
        if (user == null) {
            throw new NotApplicableException("user " + data.userId() + " does not exist");
        }
        session.getProvider(UserSessionPersisterProvider.class).createUserSession(new DetachedUserSession(realm, user, data), false);
        UserSessionModel userSession = session.sessions().getUserSession(realm, data.id());
        if (userSession == null) {
            throw new IllegalStateException("user session " + data.id() + " was written but cannot be loaded");
        }
        if (data.clientSessions() != null) {
            for (SessionData.ClientSessionData clientSession : data.clientSessions()) {
                upsertClientSession(session, realm, userSession, clientSession);
            }
        }
        return userSession;
    }

    // DV-1: deprecated for removal without replacement; approved exception
    @SuppressWarnings("removal")
    private static void setTimestamp(AuthenticatedClientSessionModel clientSession, int timestamp) {
        if (timestamp > clientSession.getTimestamp()) {
            clientSession.setTimestamp(timestamp);
        }
    }

    public void upsertClientSession(KeycloakSession session, RealmModel realm, UserSessionModel userSession,
            SessionData.ClientSessionData data) {
        ClientModel client = realm.getClientByClientId(data.clientId());
        if (client == null) {
            throw new NotApplicableException("client " + data.clientId() + " does not exist");
        }
        AuthenticatedClientSessionModel clientSession = userSession.getAuthenticatedClientSessionByClient(client.getId());
        if (clientSession == null) {
            clientSession = session.sessions().createClientSession(realm, client, userSession);
        }
        clientSession.setRedirectUri(data.redirectUri());
        clientSession.setAction(data.action());
        if (data.notes() != null) {
            data.notes().forEach(clientSession::setNote);
        }
        setTimestamp(clientSession, data.timestamp());
    }
}
