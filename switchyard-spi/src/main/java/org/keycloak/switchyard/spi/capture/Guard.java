// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.capture;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PessimisticLockException;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import org.jboss.logging.Logger;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.jpa.entities.UserEntity;
import org.keycloak.models.jpa.session.PersistentUserSessionEntity;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.jpa.entity.FederatedUser;

/**
 * Locks the stored rows of users and sessions in a transaction of its own and runs a read and send under the lock, so the
 * batches of one user or session leave the cluster one at a time, each reading what its predecessors committed
 * (R-SPI-28 … R-SPI-30, D-38).
 */
class Guard {

    private static final Logger LOG = Logger.getLogger(Guard.class);
    private static final long FIRST_BACKOFF_MILLIS = 5;
    private static final long MAX_BACKOFF_MILLIS = 50;
    private static final AttributeKey<Long> ATTEMPT = AttributeKey.longKey("switchyard.attempt");

    /** The work in the guard's transaction; {@code rows} is {@code null} when it runs without the lock. */
    @FunctionalInterface
    interface Work {
        void run(KeycloakSession session, RealmModel realm, Rows rows);
    }

    /**
     * The rows that the guard locked: user IDs, and session IDs with their form.
     * Under A-2, a session without a row is gone, even if a node's cache still has it (R-SPI-32).
     */
    record Rows(Set<String> users, Set<String> sessions) {

        static String key(String sessionId, boolean offline) {
            return (offline ? "1:" : "0:") + sessionId;
        }

        boolean session(String sessionId, boolean offline) {
            return sessions.contains(key(sessionId, offline));
        }

        /** None of the batch's users and sessions has a row, so nothing is locked (R-SPI-29). */
        boolean isEmpty() {
            return users.isEmpty() && sessions.isEmpty();
        }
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
                    Rows rows = lock(session, userIds, sessionIds);
                    if (realm != null) {
                        work.run(session, realm, rows);
                    }
                });
                if (attempt > 1) {
                    LOG.debugf("Guard locked users %s and sessions %s after %d attempts", userIds, sessionIds, attempt);
                }
                return true;
            } catch (LockFailed e) {
                // D-76: an event on the dispatch span
                Span.current().addEvent("switchyard.guard.retry", Attributes.of(ATTEMPT, (long) attempt));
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
                work.run(session, realm, null);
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

    /**
     * The realm ID of each user that has a stored row, or, for a user without import, a federated user row, read in a transaction of
     * its own (R-SPI-37, D-116).
     */
    Map<String, String> realms(KeycloakSession origin, Collection<String> userIds) {
        Map<String, String> realms = new HashMap<>();
        KeycloakModelUtils.runJobInTransaction(origin.getKeycloakSessionFactory(), origin.getContext(), session -> {
            EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
            em.createQuery("SELECT u.id, u.realmId FROM UserEntity u WHERE u.id IN :ids", Object[].class)
                    .setParameter("ids", userIds)
                    .getResultList()
                    .forEach(row -> realms.put((String) row[0], (String) row[1]));
            List<String> others = userIds.stream().filter(id -> !realms.containsKey(id)).toList();
            if (!others.isEmpty()) {
                em.createQuery("SELECT f.id, f.realmId FROM FederatedUser f WHERE f.id IN :ids", Object[].class)
                        .setParameter("ids", others)
                        .getResultList()
                        .forEach(row -> realms.put((String) row[0], (String) row[1]));
            }
        });
        return realms;
    }

    /** Whether federated storage holds a row for the user in the realm, which a user without import has once it stores local data (D-112). */
    boolean federatedUser(KeycloakSession session, String realmId, String userId) {
        FederatedUser row = session.getProvider(JpaConnectionProvider.class).getEntityManager().find(FederatedUser.class, userId);
        return row != null && realmId.equals(row.getRealmId());
    }

    /**
     * Locks the rows that exist without waiting, each kind in ID order: the users' rows in {@code USER_ENTITY}, then the federated
     * user rows of the users without one, then the sessions' rows (D-116).
     */
    Rows lock(KeycloakSession session, List<String> users, List<String> sessions) {
        EntityManager em = session.getProvider(JpaConnectionProvider.class).getEntityManager();
        try {
            Set<String> lockedUsers = new HashSet<>();
            Set<String> lockedSessions = new HashSet<>();
            if (!users.isEmpty()) {
                em.createQuery("SELECT u FROM UserEntity u WHERE u.id IN :ids ORDER BY u.id", UserEntity.class)
                        .setParameter("ids", users)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .setHint("jakarta.persistence.lock.timeout", 0)
                        .getResultList()
                        .forEach(user -> lockedUsers.add(user.getId()));
                List<String> others = users.stream().filter(id -> !lockedUsers.contains(id)).toList();
                if (!others.isEmpty()) {
                    em.createQuery("SELECT f FROM FederatedUser f WHERE f.id IN :ids ORDER BY f.id", FederatedUser.class)
                            .setParameter("ids", others)
                            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                            .setHint("jakarta.persistence.lock.timeout", 0)
                            .getResultList()
                            .forEach(user -> lockedUsers.add(user.getId()));
                }
            }
            if (!sessions.isEmpty()) {
                em.createQuery("SELECT s FROM PersistentUserSessionEntity s WHERE s.userSessionId IN :ids"
                                + " ORDER BY s.userSessionId, s.offline", PersistentUserSessionEntity.class)
                        .setParameter("ids", sessions)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .setHint("jakarta.persistence.lock.timeout", 0)
                        .getResultList()
                        .forEach(row -> lockedSessions.add(Rows.key(row.getUserSessionId(), "1".equals(row.getOffline()))));
            }
            return new Rows(lockedUsers, lockedSessions);
        } catch (LockTimeoutException | PessimisticLockException e) {
            // 26.6.4 throws the first, 26.8.2 the second (T-39)
            throw new LockFailed(e);
        }
    }
}
