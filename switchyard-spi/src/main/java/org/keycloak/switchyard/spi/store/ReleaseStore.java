// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.keycloak.switchyard.common.ClusterName;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;

/**
 * The releases of retired obligations: on the source the rows that wait to be released and their claim (R-SPI-125, D-391), on the target the
 * deletion of the released obligations' receipts, their lists and the stored lists that name them (R-APL-44).
 */
public final class ReleaseStore {

    private static final String LOCK_TIMEOUT = "jakarta.persistence.lock.timeout";
    // FOR NO KEY UPDATE SKIP LOCKED on PostgreSQL, as the claim of groups
    private static final int SKIP_LOCKED = -2;

    private ReleaseStore() {
    }

    /** The realms of the source and epoch that have a release row due at {@code now}, in ID order. */
    public static List<String> dueRealms(EntityManager em, ClusterName source, String epoch, long now) {
        return em.createQuery("SELECT DISTINCT r.realmId FROM SwitchyardReleaseEntity r WHERE r.sourceCluster = :source AND r.epoch = :epoch"
                + " AND r.dueAt <= :now ORDER BY r.realmId", String.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("now", now)
                .getResultList();
    }

    /**
     * Claims up to {@code limit} due release rows of the realm that no stored list of an applied item names, skipping rows that another node
     * holds locked, and moves their due time to {@code holdUntil} so that no other node sends them while this one does; the caller commits before
     * it sends. Returns the claimed obligation IDs in ID order.
     */
    public static List<String> claim(EntityManager em, ClusterName source, String epoch, String realmId, long now, long holdUntil, int limit) {
        // R-SPI-125: an obligation that a list here names waits until the other cluster released the item whose list it is (R-APL-43)
        List<SwitchyardReleaseEntity> rows = em.createQuery("SELECT r FROM SwitchyardReleaseEntity r WHERE r.sourceCluster = :source"
                + " AND r.epoch = :epoch AND r.realmId = :realm AND r.dueAt <= :now AND NOT EXISTS (SELECT l.obligationId"
                + " FROM SwitchyardReceiptListEntity l WHERE l.listedObligationId = r.obligationId) ORDER BY r.dueAt, r.obligationId",
                        SwitchyardReleaseEntity.class)
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setParameter("now", now)
                .setMaxResults(limit)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .setHint(LOCK_TIMEOUT, SKIP_LOCKED)
                .getResultList();
        TreeSet<String> claimed = new TreeSet<>();
        for (SwitchyardReleaseEntity row : rows) {
            row.setDueAt(holdUntil);
            claimed.add(row.getObligationId());
        }
        em.flush();
        return List.copyOf(claimed);
    }

    /** Deletes the release rows that the other cluster acknowledged. */
    public static int acknowledged(EntityManager em, Collection<String> obligationIds) {
        if (obligationIds.isEmpty()) {
            return 0;
        }
        return em.createQuery("DELETE FROM SwitchyardReleaseEntity r WHERE r.obligationId IN :ids").setParameter("ids", obligationIds).executeUpdate();
    }

    /** Makes the release rows of a failed release due again at {@code dueAt}. */
    public static int failed(EntityManager em, Collection<String> obligationIds, long dueAt) {
        if (obligationIds.isEmpty()) {
            return 0;
        }
        return em.createQuery("UPDATE SwitchyardReleaseEntity r SET r.dueAt = :due WHERE r.obligationId IN :ids")
                .setParameter("due", dueAt)
                .setParameter("ids", obligationIds)
                .executeUpdate();
    }

    /** Deletes the release rows of a realm that no longer exists, as nothing of it can be released. */
    public static int dropRealm(EntityManager em, ClusterName source, String epoch, String realmId) {
        return em.createQuery("DELETE FROM SwitchyardReleaseEntity r WHERE r.sourceCluster = :source AND r.epoch = :epoch AND r.realmId = :realm")
                .setParameter("source", source)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .executeUpdate();
    }

    /** What a release deleted on the target. */
    public record Released(int receipts, int lists, int listedAttempts) {
    }

    /**
     * Deletes, on the target {@code holder}, the receipts of the obligations that {@code source} released in the realm, the lists stored with
     * them, and the attempts of these obligations that the holder's stored lists name (R-APL-44); obligations it holds no receipt of are skipped.
     */
    public static Released release(EntityManager em, ClusterName holder, ClusterName source, String epoch, String realmId,
            Collection<String> obligationIds) {
        if (obligationIds.isEmpty()) {
            return new Released(0, 0, 0);
        }
        TreeSet<String> ids = new TreeSet<>(obligationIds);
        int lists = em.createQuery("DELETE FROM SwitchyardReceiptListEntity l WHERE l.epoch = :epoch AND l.sourceCluster = :source"
                + " AND l.realmId = :realm AND l.obligationId IN :ids")
                .setParameter("epoch", epoch)
                .setParameter("source", source)
                .setParameter("realm", realmId)
                .setParameter("ids", ids)
                .executeUpdate();
        int receipts = em.createQuery("DELETE FROM SwitchyardReceiptEntity r WHERE r.epoch = :epoch AND r.sourceCluster = :source"
                + " AND r.realmId = :realm AND r.obligationId IN :ids")
                .setParameter("epoch", epoch)
                .setParameter("source", source)
                .setParameter("realm", realmId)
                .setParameter("ids", ids)
                .executeUpdate();
        int listed = em.createQuery("DELETE FROM SwitchyardListedAttemptEntity a WHERE a.sourceCluster = :holder AND a.epoch = :epoch"
                + " AND a.realmId = :realm AND a.obligationId IN :ids")
                .setParameter("holder", holder)
                .setParameter("epoch", epoch)
                .setParameter("realm", realmId)
                .setParameter("ids", ids)
                .executeUpdate();
        return new Released(receipts, lists, listed);
    }
}
