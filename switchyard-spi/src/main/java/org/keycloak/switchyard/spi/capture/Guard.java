// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PessimisticLockException;
import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;

/**
 * Locks the stored rows of users and sessions in a transaction of its own and runs a read and send under the lock, so the
 * batches of one user or session leave the cluster one at a time, each reading what its predecessors committed
 * (R-SPI-28 … R-SPI-30, D-38).
 */
class Guard {

    private static final Logger LOG = Logger.getLogger(Guard.class);
    private static final long FIRST_BACKOFF_MILLIS = 5;
    private static final long MAX_BACKOFF_MILLIS = 50;

    /** The work in the guard's transaction; {@code withoutRows} tells that none of the rows exists, so nothing is locked (R-SPI-29). */
    @FunctionalInterface
    interface Work {
        void run(KeycloakSession session, RealmModel realm, boolean withoutRows);
    }

    /** A lock that another transaction holds. */
    static final class LockFailed extends RuntimeException {
        LockFailed(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Retries the lock until {@code deadlineNanos} and runs the work under it; returns {@code false} if the lock could not be
     * taken in time, so the work did not run. The work does not run if the realm no longer exists.
     */
    boolean run(KeycloakSession origin, String realmId, Collection<String> users, Collection<String> sessions, long deadlineNanos, Work work) {
        List<String> userIds = users.stream().distinct().sorted().toList();
        List<String> sessionIds = sessions.stream().distinct().sorted().toList();
        long backoff = FIRST_BACKOFF_MILLIS;
        for (int attempt = 1; ; attempt++) {
            try {
                transaction(origin, realmId, (session, realm) -> {
                    boolean withoutRows = lock(session, userIds, sessionIds) == 0;
                    if (realm != null) {
                        work.run(session, realm, withoutRows);
                    }
                });
                if (attempt > 1) {
                    LOG.debugf("Guard locked users %s and sessions %s after %d attempts", userIds, sessionIds, attempt);
                }
                return true;
            } catch (LockFailed e) {
                LOG.debugf("Guard attempt %d for users %s and sessions %s failed: %s", attempt, userIds, sessionIds,
                        e.getCause().getClass().getSimpleName());
            }
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            // Full jitter keeps nodes that wait for the same row from retrying in step.
            long sleep = Math.min(TimeUnit.NANOSECONDS.toMillis(remaining), ThreadLocalRandom.current().nextLong(backoff + 1));
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
        }
    }

    /** Runs the work in a transaction of its own without a lock (R-SPI-31, R-SPI-43). */
    void unguarded(KeycloakSession origin, String realmId, Work work) {
        transaction(origin, realmId, (session, realm) -> {
            if (realm != null) {
                work.run(session, realm, false);
            }
        });
    }

    /** A job in a new transaction with the realm set in its context; the realm is {@code null} if it no longer exists. */
    @FunctionalInterface
    interface Job {
        void run(KeycloakSession session, RealmModel realm);
    }

    // D-38: one transaction per attempt, because a failed lock leaves a PostgreSQL transaction unusable; an exception rolls it back
    void transaction(KeycloakSession origin, String realmId, Job job) {
        KeycloakModelUtils.runJobInTransaction(origin.getKeycloakSessionFactory(), origin.getContext(), session -> {
            RealmModel realm = session.realms().getRealm(realmId);
            if (realm != null) {
                session.getContext().setRealm(realm);
            }
            job.run(session, realm);
        });
    }

    /** Locks the rows that exist without waiting, users first, each kind in ID order; returns how many it locked. */
    int lock(KeycloakSession session, List<String> users, List<String> sessions) {
        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        try {
            int rows = 0;
            if (!users.isEmpty()) {
                rows += em.createQuery("SELECT u FROM UserEntity u WHERE u.id IN :ids ORDER BY u.id")
                        .setParameter("ids", users)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .setHint("jakarta.persistence.lock.timeout", 0)
                        .getResultList().size();
            }
            if (!sessions.isEmpty()) {
                rows += em.createQuery("SELECT s FROM PersistentUserSessionEntity s WHERE s.userSessionId IN :ids"
                                + " ORDER BY s.userSessionId, s.offline")
                        .setParameter("ids", sessions)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .setHint("jakarta.persistence.lock.timeout", 0)
                        .getResultList().size();
            }
            return rows;
        } catch (LockTimeoutException | PessimisticLockException e) {
            // 26.6.4 throws the first, 26.8.2 the second (T-39)
            throw new LockFailed(e);
        }
    }
}
