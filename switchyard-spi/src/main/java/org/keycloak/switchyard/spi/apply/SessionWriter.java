// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.session.UserSessionPersisterProvider;
import org.keycloak.services.managers.UserSessionManager;
import org.keycloak.switchyard.common.ClientSessionSnapshot;
import org.keycloak.switchyard.common.MissingReference;
import org.keycloak.switchyard.common.SessionSync;

/**
 * Creates and updates replicated user sessions that keep the start times of the source cluster (D-7, R-APL-4, R-APL-5).
 * <p>
 * {@code UserSessionProvider.createUserSession} always starts a session now, which would make tokens issued on the source look
 * older than the session. Writing through the persister stores the original start time, and the session provider then loads
 * the session from the database.
 * The offline form writes an offline session with the ID of the online one (A-14, R-APL-13).
 * The item lists all client sessions of its form, and the others are removed (R-APL-16).
 */
final class SessionWriter {

    UserSessionModel create(KeycloakSession session, RealmModel realm, SessionSync data, boolean offline) {
        UserModel user = session.users().getUserById(realm, data.userId());
        if (user == null) {
            throw new MissingReferenceException(MissingReference.Kind.USER, data.userId(), "user " + data.userId() + " does not exist");
        }
        if (data.started() == null) {
            throw new NotApplicableException("session " + data.sessionId() + " does not exist and the item has no start time");
        }
        state(data);
        UserSessionPersisterProvider persister = session.getProvider(UserSessionPersisterProvider.class);
        DetachedUserSession detached = new DetachedUserSession(realm, user, data, offline);
        persister.createUserSession(detached, offline);
        if (offline) {
            // The session provider sets the timestamp of a new offline client session to now, so they go through the persister too.
            for (ClientSessionSnapshot snapshot : clientSessions(data)) {
                persister.createClientSession(new DetachedClientSession(realm, client(realm, snapshot), detached, snapshot), true);
            }
        }
        UserSessionModel userSession = offline
                ? session.sessions().getOfflineUserSession(realm, data.sessionId())
                : session.sessions().getUserSession(realm, data.sessionId());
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
        // R-SML-3: a logout in progress continues on this cluster from the state and the notes that it stored on the source
        UserSessionModel.State state = state(data);
        if (state != current(userSession)) {
            userSession.setState(state);
        }
        replaceNotes(userSession.getNotes(), data.notes() == null ? Map.of() : data.notes(), userSession::setNote, userSession::removeNote);
        upsertClientSessions(session, realm, userSession, data);
    }

    static UserSessionModel.State state(SessionSync data) {
        if (data.state() == null) {
            throw new NotApplicableException("session " + data.sessionId() + " has no state");
        }
        try {
            return UserSessionModel.State.valueOf(data.state());
        } catch (IllegalArgumentException e) {
            throw new NotApplicableException("session " + data.sessionId() + " has the unknown state " + data.state());
        }
    }

    private static UserSessionModel.State current(UserSessionModel userSession) {
        return userSession.getState() == null ? UserSessionModel.State.LOGGED_IN : userSession.getState();
    }

    private void upsertClientSessions(KeycloakSession session, RealmModel realm, UserSessionModel userSession, SessionSync data) {
        for (ClientSessionSnapshot snapshot : clientSessions(data)) {
            ClientModel client = client(realm, snapshot);
            AuthenticatedClientSessionModel clientSession = userSession.getAuthenticatedClientSessionByClient(client.getId());
            if (clientSession == null) {
                clientSession = userSession.isOffline()
                        ? session.sessions().createOfflineClientSession(new DetachedClientSession(realm, client, userSession, snapshot), userSession)
                        : session.sessions().createClientSession(realm, client, userSession);
            }
            // Keycloak sets the protocol only at a login, and a logout skips client sessions without one.
            if (clientSession.getProtocol() == null) {
                clientSession.setProtocol(client.getProtocol());
            }
            if (!Objects.equals(snapshot.redirectUri(), clientSession.getRedirectUri())) {
                clientSession.setRedirectUri(snapshot.redirectUri());
            }
            if (!Objects.equals(snapshot.action(), clientSession.getAction())) {
                clientSession.setAction(snapshot.action());
            }
            Map<String, String> notes = new HashMap<>(snapshot.notes() == null ? Map.of() : snapshot.notes());
            // getStarted() reads this note
            if (snapshot.started() != null) {
                notes.put(AuthenticatedClientSessionModel.STARTED_AT_NOTE, String.valueOf(snapshot.started()));
            }
            replaceNotes(clientSession.getNotes(), notes, clientSession::setNote, clientSession::removeNote);
            if (snapshot.timestamp() != null) {
                setTimestamp(clientSession, snapshot.timestamp());
            }
        }
        removeUnlisted(session, realm, userSession, data);
    }

    // R-APL-31, D-268: the snapshot carries all notes, and Keycloak sets none on the target alone
    private static void replaceNotes(Map<String, String> present, Map<String, String> wanted, BiConsumer<String, String> set,
            Consumer<String> remove) {
        List.copyOf(present.keySet()).stream().filter(name -> !wanted.containsKey(name)).forEach(remove);
        wanted.forEach((name, value) -> {
            if (!Objects.equals(value, present.get(name))) {
                set.accept(name, value);
            }
        });
    }

    // R-APL-16: an offline session without client sessions is removed, as Keycloak does on the source
    private static void removeUnlisted(KeycloakSession session, RealmModel realm, UserSessionModel userSession, SessionSync data) {
        Set<String> listed = clientSessions(data).stream().map(ClientSessionSnapshot::clientId).collect(Collectors.toSet());
        for (AuthenticatedClientSessionModel clientSession : List.copyOf(userSession.getAuthenticatedClientSessions().values())) {
            if (listed.contains(clientSession.getClient().getClientId())) {
                continue;
            }
            if (userSession.isOffline()) {
                new UserSessionManager(session).removeClientFromOfflineUserSession(realm, userSession, clientSession.getClient(), userSession.getUser());
            } else {
                clientSession.detachFromUserSession();
            }
        }
    }

    private static List<ClientSessionSnapshot> clientSessions(SessionSync data) {
        return data.clientSessions() == null ? List.of() : data.clientSessions();
    }

    private static ClientModel client(RealmModel realm, ClientSessionSnapshot snapshot) {
        ClientModel client = realm.getClientByClientId(snapshot.clientId());
        if (client == null) {
            throw new MissingReferenceException(MissingReference.Kind.CLIENT, snapshot.clientId(), "client " + snapshot.clientId() + " does not exist");
        }
        return client;
    }

    // DV-1: deprecated for removal without replacement; approved exception
    @SuppressWarnings("removal")
    private static void setTimestamp(AuthenticatedClientSessionModel clientSession, int timestamp) {
        if (timestamp > clientSession.getTimestamp()) {
            clientSession.setTimestamp(timestamp);
        }
    }
}
