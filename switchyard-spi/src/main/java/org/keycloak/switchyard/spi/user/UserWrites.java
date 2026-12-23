// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.user;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.switchyard.spi.capture.WriterCapture;

/** Hands a user write that took effect through a wrapped provider to the writer capture (R-SPI-46, R-SPI-56, D-89). */
final class UserWrites {

    private UserWrites() {
    }

    /** A write that names no realm takes the realm of the session's context; the writer looks it up when the context has none. */
    static void written(KeycloakSession session, WriterCapture writer, RealmModel realm, String userId, boolean federated, boolean removed) {
        // writes also happen outside of requests, for example on a realm import at startup
        if (userId == null || !session.getTransactionManager().isActive()) {
            return;
        }
        RealmModel named = realm != null ? realm : session.getContext().getRealm();
        String realmId = named != null ? named.getId() : null;
        if (removed) {
            writer.userRemoved(session, realmId, userId);
        } else if (federated) {
            writer.federatedUser(session, realmId, userId);
        } else {
            writer.user(session, realmId, userId);
        }
    }
}
