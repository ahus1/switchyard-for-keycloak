// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.keycloak.common.util.Time;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.AuthenticatedClientSessionModel;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.SingleUseObjectProvider;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.services.managers.UserSessionManager;
import org.keycloak.switchyard.common.ClusterName;
import org.keycloak.switchyard.common.FederatedUserUpsert;
import org.keycloak.switchyard.common.GrantRevoke;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SessionSync;
import org.keycloak.switchyard.common.SingleUsePut;
import org.keycloak.switchyard.common.SingleUseRemove;
import org.keycloak.switchyard.common.StoredAdminEvent;
import org.keycloak.switchyard.common.StoredEvent;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;
import org.keycloak.switchyard.common.TokenRevoke;
import org.keycloak.switchyard.common.UserDelete;
import org.keycloak.switchyard.common.UserLogout;
import org.keycloak.switchyard.common.UserSessions;
import org.keycloak.switchyard.common.UserUpsert;
import org.keycloak.switchyard.spi.SwitchyardMetrics;
import org.keycloak.switchyard.spi.outbox.OwnerKeys;
import org.keycloak.switchyard.spi.singleuse.AssertionKeys;
import org.keycloak.switchyard.spi.singleuse.ParKeys;
import org.keycloak.switchyard.spi.singleuse.RevokedTokens;
import org.keycloak.switchyard.spi.store.DispatchStore;

/**
 * Applies the items of a batch with the model APIs, never with an {@code EventBuilder}, so the target records no events of its own (R-APL-10).
 */
final class BatchApplier {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeycloakSession session;
    private final ClusterName local;
    private final RealmModel realm;
    // R-APL-18: every conversion between Keycloak versions reads the version that captured the items; none exists yet
    private final String sourceVersion;
    private final SessionWriter sessions = new SessionWriter();
    private final UserWriter users;
    private final FederatedUserWriter federatedUsers;
    private final StoredEventWriter events;
    private final VerifiableCredentialWriter verifiableCredentials;

    BatchApplier(KeycloakSession session, RealmModel realm, ClusterName local, String sourceVersion, SwitchyardMetrics metrics) {
        this.session = session;
        this.local = local;
        this.realm = realm;
        this.sourceVersion = sourceVersion;
        this.users = new UserWriter(session, realm);
        this.federatedUsers = new FederatedUserWriter(session, realm, users);
        this.events = new StoredEventWriter(session, sourceVersion, metrics);
        this.verifiableCredentials = new VerifiableCredentialWriter(session, realm, sourceVersion);
    }

    void apply(SwitchyardPayload item) {
        switch (item) {
            case UserUpsert upsert -> {
                users.upsert(upsert);
                verifiableCredentials.apply(upsert.userId(), upsert.verifiableCredentials(), upsert.issuedVerifiableCredentials());
            }
            case FederatedUserUpsert upsert -> {
                federatedUsers.upsert(upsert);
                verifiableCredentials.apply(upsert.userId(), upsert.verifiableCredentials(), upsert.issuedVerifiableCredentials());
            }
            case SessionSync sync -> syncSession(sync);
            case SessionLogout logout -> logout(logout);
            case UserDelete delete when FederatedUserWriter.isFederated(delete.userId()) -> federatedUsers.delete(delete.userId());
            case UserDelete delete -> users.delete(delete);
            case UserLogout logout -> logoutUser(logout);
            case UserSessions all -> keepOnly(all);
            case GrantRevoke revoke -> revokeGrant(revoke);
            case SingleUsePut put -> putSingleUse(put);
            case SingleUseRemove remove -> session.getProvider(SingleUseObjectProvider.class).remove(ParKeys.fromWire(remove.key(), realm.getId()));
            case TokenRevoke revoke -> revokeToken(revoke);
            case StoredEvent event -> events.write(event);
            case StoredAdminEvent event -> events.write(event);
        }
    }

    // R-APL-17, D-42: through the wrapper, which records nothing under MIRROR_INBOUND_APPLY; an absent record is no error
    private void putSingleUse(SingleUsePut item) {
        SingleUseObjectProvider store = session.getProvider(SingleUseObjectProvider.class);
        Map<String, String> notes = item.notes() == null ? Map.of() : item.notes();
        // R-APL-29: a used client assertion or JWT grant from the other key format also under the keys this version looks up
        for (String key : AssertionKeys.keys(ParKeys.fromWire(item.key(), realm.getId()), item.notes(), sourceVersion)) {
            if (item.expiresAt() == null) {
                store.replace(key, notes);
                continue;
            }
            long left = item.expiresAt() - Time.currentTimeMillis();
            if (left > 0) {
                store.put(key, (left + 999) / 1000, notes);
            }
        }
    }

    // R-APL-17: skipped once expired, as the token is then rejected anyway
    private void revokeToken(TokenRevoke item) {
        long left = item.expiresAt() == null ? 0 : item.expiresAt() - Time.currentTimeMillis();
        if (left > 0) {
            RevokedTokens.put(session, item.tokenId(), (left + 999) / 1000);
        }
    }

    // R-APL-13: the offline flag selects the session form; the other form with the same ID stays unchanged
    private UserSessionModel find(String sessionId, boolean offline) {
        return offline ? session.sessions().getOfflineUserSession(realm, sessionId) : session.sessions().getUserSession(realm, sessionId);
    }

    private void syncSession(SessionSync item) {
        boolean offline = Boolean.TRUE.equals(item.offline());
        UserSessionModel userSession = find(item.sessionId(), offline);
        if (userSession == null) {
            if (!loggingOut(item.sessionId(), offline)) {
                sessions.create(session, realm, item, offline);
            }
        } else {
            sessions.update(session, realm, userSession, item);
        }
    }

    /*
     * R-APL-39, D-381: a sync that crossed this cluster's logout of the same session would bring the session back; the logout's outbox entry
     * stays until the other cluster confirms it, which is after the other cluster removed its own copy.
     */
    private boolean loggingOut(String sessionId, boolean offline) {
        List<String> sealed = DispatchStore.sealedItems(session.getProvider(JpaConnectionProvider.class).getEntityManager(), local, realm.getId(),
                SessionLogout.TYPE, OwnerKeys.session(sessionId));
        for (String json : sealed) {
            try {
                SwitchyardItem item = MAPPER.readValue(json, SwitchyardItem.class);
                if (item.clear() != null && sessionId.equals(item.clear().sessionId()) && offline == Boolean.TRUE.equals(item.clear().offline())) {
                    return true;
                }
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("unreadable outbox entry of session " + sessionId, e);
            }
        }
        return false;
    }

    // R-APL-12, D-23: removes the online sessions without backchannel logouts, which the source already sent
    private void logoutUser(UserLogout item) {
        UserModel user = user(item.userId());
        session.sessions().getUserSessionsStream(realm, user).toList()
                .forEach(userSession -> session.sessions().removeUserSession(realm, userSession));
    }

    // R-APL-15: the batch's SESSION_SYNC items have created the listed sessions
    private void keepOnly(UserSessions item) {
        UserModel user = user(item.userId());
        List<String> online = item.online() == null ? List.of() : item.online();
        List<String> offline = item.offline() == null ? List.of() : item.offline();
        session.sessions().getUserSessionsStream(realm, user).filter(userSession -> !online.contains(userSession.getId())).toList()
                .forEach(userSession -> session.sessions().removeUserSession(realm, userSession));
        session.sessions().getOfflineUserSessionsStream(realm, user).filter(userSession -> !offline.contains(userSession.getId())).toList()
                .forEach(userSession -> session.sessions().removeOfflineUserSession(realm, userSession));
    }

    // R-APL-14
    private void revokeGrant(GrantRevoke item) {
        UserModel user = user(item.userId());
        ClientModel client = realm.getClientByClientId(item.clientId());
        if (client == null) {
            throw new NotApplicableException("client " + item.clientId() + " does not exist");
        }
        new UserSessionManager(session).revokeOfflineToken(user, client);
        if (Boolean.TRUE.equals(item.online())) {
            session.sessions().getUserSessionsStream(realm, user).toList().forEach(userSession -> {
                AuthenticatedClientSessionModel clientSession = userSession.getAuthenticatedClientSessionByClient(client.getId());
                if (clientSession != null) {
                    clientSession.detachFromUserSession();
                }
            });
        }
    }

    private UserModel user(String userId) {
        UserModel user = session.users().getUserById(realm, userId);
        if (user == null) {
            throw new NotApplicableException("user " + userId + " does not exist");
        }
        return user;
    }

    private void logout(SessionLogout item) {
        boolean offline = Boolean.TRUE.equals(item.offline());
        UserSessionModel userSession = find(item.sessionId(), offline);
        if (userSession == null) {
            return;
        }
        if (offline) {
            session.sessions().removeOfflineUserSession(realm, userSession);
        } else {
            session.sessions().removeUserSession(realm, userSession);
        }
    }
}
