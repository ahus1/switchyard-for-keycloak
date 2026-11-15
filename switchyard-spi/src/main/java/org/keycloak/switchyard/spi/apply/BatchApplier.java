// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.apply;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.switchyard.common.GrantRevoke;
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
    private final UserWriter users;

    BatchApplier(KeycloakSession session, RealmModel realm) {
        this.session = session;
        this.realm = realm;
        this.users = new UserWriter(session, realm);
    }

    void apply(SwitchyardPayload item) {
        switch (item) {
            case UserUpsert upsert -> users.upsert(upsert);
            case SessionSync sync -> syncSession(sync);
            case SessionLogout logout -> logout(logout);
            case UserDelete delete -> users.delete(delete);
            case UserLogout logout -> throw notYetSupported(logout);
            case GrantRevoke revoke -> throw notYetSupported(revoke);
        }
    }

    // T-21 defines these items on the wire; T-27 applies them.
    private static NotApplicableException notYetSupported(SwitchyardPayload item) {
        return new NotApplicableException("this version does not apply " + item.getClass().getSimpleName() + " items yet");
    }

    // R-APL-13: the offline flag selects the session form; the other form with the same ID stays unchanged
    private UserSessionModel find(String sessionId, boolean offline) {
        return offline ? session.sessions().getOfflineUserSession(realm, sessionId) : session.sessions().getUserSession(realm, sessionId);
    }

    private void syncSession(SessionSync item) {
        boolean offline = Boolean.TRUE.equals(item.offline());
        UserSessionModel userSession = find(item.sessionId(), offline);
        if (userSession == null) {
            sessions.create(session, realm, item, offline);
        } else {
            sessions.update(session, realm, userSession, item);
        }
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
