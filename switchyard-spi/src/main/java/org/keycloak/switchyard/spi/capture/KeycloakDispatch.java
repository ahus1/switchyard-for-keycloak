// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

import jakarta.persistence.EntityManager;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.UserSessionModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.switchyard.common.SessionLogout;
import org.keycloak.switchyard.common.SwitchyardPayload;

/**
 * The seams of {@link GroupDispatch} in Keycloak: transactions of their own, which suspend a surrounding JTA transaction, and the race guard
 * with the snapshots read under its locks (R-SPI-32, R-SPI-73). Staged: nothing in production calls it yet (T-432).
 */
public final class KeycloakDispatch {

    private KeycloakDispatch() {
    }

    /** Each call in a transaction of its own, committed when it returns, also from within the guard's transaction. */
    public static GroupDispatch.Transactions transactions(KeycloakSessionFactory factory) {
        return new GroupDispatch.Transactions() {
            @Override
            public <T> T call(Function<EntityManager, T> work) {
                return KeycloakModelUtils.runJobInTransactionWithResult(factory,
                        session -> work.apply(session.getProvider(JpaConnectionProvider.class).getEntityManager()));
            }
        };
    }

    /** The guard of {@code origin}'s node; the deadline is on {@code clock}, which the guard's own time does not share. */
    public static GroupDispatch.Guarded guarded(Guard guard, KeycloakSession origin, LongSupplier clock) {
        return (realmId, users, sessions, deadlineMillis, work) -> guard.run(origin, realmId, users, sessions,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMillis - clock.getAsLong()),
                (session, realm, rows) -> work.accept(snapshots(session, realm, rows)));
    }

    static GroupDispatch.Snapshots snapshots(KeycloakSession session, RealmModel realm, Guard.Rows rows) {
        return new GroupDispatch.Snapshots() {
            @Override
            public String realmName() {
                return realm.getName();
            }

            @Override
            public SwitchyardPayload user(String userId) {
                UserModel local = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
                return Resync.userItem(session, realm, userId, local);
            }

            // R-SPI-32: under the lock, a session without a row is gone
            @Override
            public SwitchyardPayload session(String sessionId, String userId, boolean offline) {
                UserSessionModel userSession = !rows.session(sessionId, offline) ? null
                        : offline
                        ? session.sessions().getOfflineUserSession(realm, sessionId)
                        : session.sessions().getUserSession(realm, sessionId);
                return userSession == null ? new SessionLogout(sessionId, userId, offline ? Boolean.TRUE : null) : SnapshotReader.session(userSession);
            }
        };
    }
}
