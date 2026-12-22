// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.sql.Connection;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.CloneBarrierAnswer;
import org.keycloak.switchyard.common.CloneBarrierAnswer.Phase;
import org.keycloak.switchyard.common.ClusterName;
import org.switchyardforkeycloak.spi.store.SwitchyardStateEntity;

/**
 * Stores the clone-ready marker on the original active source only once the database has no transaction in progress that is older than the
 * barrier's sample (R-CAP-26, A-102). On PostgreSQL the first poll of an epoch takes the database's next transaction ID in a transaction of
 * its own and stores it with the epoch, so a restart resumes the barrier rather than restarting it; the barrier is open once the oldest
 * transaction still in progress is younger, which covers a commit that the database completes after Keycloak gave up on it.
 * The sample is never a snapshot's {@code xmax}, which lies below a running transaction that took its ID later (T-407).
 * Other databases store the marker unverified, for the operator to check (R-DOC-66). A standby never creates a marker: it is not the epoch's
 * active source (R-CAP-27). Every method runs in the caller's transaction; the controller confirms the nodes before it polls and again before it
 * marks. Staged until T-432 wires the controller's {@code CloneBarrier} to these steps.
 */
public final class CloneBarrier {

    /** What the barrier asks the database. */
    public interface Database {

        /** Whether the database is PostgreSQL, the only one whose barrier Switchyard verifies. */
        boolean verifiable();

        /** The transaction ID of the caller's transaction, which assigns one if it has none yet. */
        String currentTransactionId();

        /** Whether no transaction is in progress whose ID is not above the sample, by a snapshot taken now. */
        boolean passed(String sample);

        /** The age of the oldest transaction in progress that started before {@code since}, where Keycloak's role can see it; else {@code null}. */
        Long oldestMillis(long since);
    }

    private CloneBarrier() {
    }

    /** The database of the entity manager; PostgreSQL's functions are used only where it is PostgreSQL. */
    public static Database database(EntityManager em) {
        return new PostgresDatabase(em);
    }

    /**
     * Takes the sample once for the epoch, in a transaction of its own that the caller commits before {@link #check}. A later poll keeps the
     * stored sample, so neither a retry nor a restart moves the barrier.
     */
    public static CloneBarrierAnswer sample(EntityManager em, Database db, String epoch, ClusterName self, long now) {
        SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON, LockModeType.PESSIMISTIC_WRITE);
        if (entity != null) {
            em.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        }
        CloneBarrierAnswer settled = settled(entity, epoch, self);
        if (settled != null) {
            return settled;
        }
        if (!db.verifiable()) {
            return answer(Phase.UNVERIFIED, entity, null);
        }
        if (entity.getCloneBarrierSample() == null) {
            entity.setCloneBarrierSample(db.currentTransactionId());
            entity.setCloneBarrierAt(now);
            em.flush();
        }
        return answer(Phase.WAITING, entity, null);
    }

    /** Checks the stored sample with a fresh snapshot, in a transaction after the one that took it. */
    public static CloneBarrierAnswer check(EntityManager em, Database db, String epoch, ClusterName self) {
        SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON);
        if (entity != null) {
            em.refresh(entity);
        }
        CloneBarrierAnswer settled = settled(entity, epoch, self);
        if (settled != null) {
            return settled;
        }
        return open(db, entity);
    }

    /**
     * Stores the marker under the row's lock once the barrier is open, as verified on PostgreSQL and unverified elsewhere; the same marker
     * again answers as stored, so a retry succeeds. While the barrier waits, or before a sample, nothing is written.
     *
     * @throws IllegalArgumentException for a marker that is blank or longer than 36 characters
     */
    public static CloneBarrierAnswer mark(EntityManager em, Database db, String epoch, String marker, ClusterName self, long now) {
        if (marker == null || marker.isBlank() || marker.length() > 36) {
            throw new IllegalArgumentException("A clone-ready marker needs 1 to 36 characters");
        }
        SwitchyardStateEntity entity = em.find(SwitchyardStateEntity.class, SwitchyardStateEntity.SINGLETON, LockModeType.PESSIMISTIC_WRITE);
        if (entity != null) {
            em.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        }
        CloneBarrierAnswer settled = settled(entity, epoch, self);
        if (settled != null) {
            return marker.equals(entity == null ? null : entity.getCloneMarker()) ? settled : refused(entity);
        }
        boolean verifiable = db.verifiable();
        if (verifiable) {
            CloneBarrierAnswer open = open(db, entity);
            if (open.phase() != Phase.OPEN) {
                return open;
            }
        }
        entity.setCloneMarker(marker);
        entity.setCloneMarkedAt(now);
        entity.setCloneVerified(verifiable);
        em.flush();
        return answer(verifiable ? Phase.OPEN : Phase.UNVERIFIED, entity, null);
    }

    // the answer when nothing is left to wait for: refused for another epoch or cluster, the stored marker's when there is one; else null
    private static CloneBarrierAnswer settled(SwitchyardStateEntity entity, String epoch, ClusterName self) {
        if (entity == null || entity.getCaptureMode() != CaptureState.RECORDING || epoch == null || !epoch.equals(entity.getEpoch())
                || entity.getActiveSource() != self) {
            return refused(entity);
        }
        if (entity.getCloneMarker() != null) {
            return answer(Boolean.TRUE.equals(entity.getCloneVerified()) ? Phase.OPEN : Phase.UNVERIFIED, entity, null);
        }
        return null;
    }

    private static CloneBarrierAnswer open(Database db, SwitchyardStateEntity entity) {
        if (!db.verifiable()) {
            return answer(Phase.UNVERIFIED, entity, null);
        }
        String sample = entity.getCloneBarrierSample();
        if (sample == null) {
            return answer(Phase.WAITING, entity, null);
        }
        if (db.passed(sample)) {
            return answer(Phase.OPEN, entity, null);
        }
        return answer(Phase.WAITING, entity, db.oldestMillis(entity.getCloneBarrierAt()));
    }

    private static CloneBarrierAnswer refused(SwitchyardStateEntity entity) {
        return answer(Phase.REFUSED, entity, null);
    }

    private static CloneBarrierAnswer answer(Phase phase, SwitchyardStateEntity entity, Long oldestMillis) {
        return new CloneBarrierAnswer(phase, entity == null ? null : entity.getCloneBarrierAt(), oldestMillis,
                entity == null ? null : StateStore.toRecord(entity));
    }

    private static final class PostgresDatabase implements Database {

        private final EntityManager em;
        private Boolean verifiable;

        PostgresDatabase(EntityManager em) {
            this.em = em;
        }

        @Override
        public boolean verifiable() {
            if (verifiable == null) {
                verifiable = em.<Connection, Boolean>callWithConnection(connection -> "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName()));
            }
            return verifiable;
        }

        @Override
        public String currentTransactionId() {
            return String.valueOf(em.createNativeQuery("SELECT CAST(pg_current_xact_id() AS TEXT)").getSingleResult());
        }

        @Override
        public boolean passed(String sample) {
            Object passed = em.createNativeQuery("SELECT pg_snapshot_xmin(pg_current_snapshot()) > CAST(CAST(?1 AS TEXT) AS xid8)")
                    .setParameter(1, sample)
                    .getSingleResult();
            return Boolean.TRUE.equals(passed);
        }

        @Override
        public Long oldestMillis(long since) {
            Object oldest = em.createNativeQuery("SELECT CAST(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(xact_start))) * 1000 AS BIGINT) FROM pg_stat_activity"
                    + " WHERE backend_xid IS NOT NULL AND pid <> pg_backend_pid() AND xact_start < to_timestamp(CAST(?1 AS DOUBLE PRECISION) / 1000)")
                    .setParameter(1, since)
                    .getSingleResult();
            return oldest == null ? null : ((Number) oldest).longValue();
        }
    }
}
