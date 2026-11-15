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
