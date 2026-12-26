// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi.store;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
import org.keycloak.switchyard.common.CaptureRecord;
import org.keycloak.switchyard.common.CaptureState;
import org.keycloak.switchyard.common.ClusterName;
import org.switchyardforkeycloak.spi.store.SwitchyardCutEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardEpochGuardEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardListedAttemptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReceiptListEntity;
import org.switchyardforkeycloak.spi.store.SwitchyardReleaseEntity;

/**
 * Keeps the outbox to the local source's running cycle: turns the work a clone copied from the other source into receipts, and removes the
 * work, dead letters, cuts, receipts with their lists, listed attempts and releases of cycles that the stored state shows have ended (R-SPI-85,
 * R-SPI-87, R-SPI-105, R-CAP-28).
 * Every method runs in the caller's transaction; {@link Cycles} runs it in transactions of their own.
 */
public final class CycleStore {

    private CycleStore() {
    }

    /**
     * What one cleanup pass removed; a pass that reached its limit in any part leaves more for the next one.
     *
     * @param lists the attempts listed with receipts and the other cluster's listed attempts (R-APL-42, R-APL-43)
     * @param releases the retired obligations not yet released (R-SPI-125)
     */
    public record Pass(int groups, int cuts, int receipts, int lists, int releases, boolean more) {

        static final Pass NONE = new Pass(0, 0, 0, 0, 0, false);
    }

    /**
     * Turns every outbox entry of another source, dead letters included, into a receipt for its epoch, source, realm and obligation ID, and
     * removes the entries with their scheduling rows, owner relations and cuts, so the clone neither sends the original source's work nor
     * applies it a second time when the original source delivers it (R-SPI-105). It also removes the original source's releases and the
     * attempts its confirmations listed, which belong to the original's own items. Returns the number of entries turned into receipts.
     */
    public static int isolateClone(EntityManager em, ClusterName self) {
        em.createQuery("DELETE FROM SwitchyardReleaseEntity r WHERE r.sourceCluster <> :self").setParameter("self", self).executeUpdate();
        em.createQuery("DELETE FROM SwitchyardListedAttemptEntity l WHERE l.sourceCluster <> :self").setParameter("self", self).executeUpdate();
        em.createQuery("INSERT INTO SwitchyardReceiptEntity (epoch, sourceCluster, realmId, obligationId)"
                + " SELECT b.epoch, b.sourceCluster, b.realmId, b.obligationId FROM SwitchyardObligationEntity b WHERE b.sourceCluster <> :self"
                + " AND NOT EXISTS (SELECT r.obligationId FROM SwitchyardReceiptEntity r WHERE r.epoch = b.epoch AND r.sourceCluster = b.sourceCluster"
                + " AND r.realmId = b.realmId AND r.obligationId = b.obligationId)")
                .setParameter("self", self)
                .executeUpdate();
        em.createQuery("DELETE FROM SwitchyardOwnerEntity o WHERE o.obligationId IN"
                + " (SELECT b.obligationId FROM SwitchyardObligationEntity b WHERE b.sourceCluster <> :self)")
                .setParameter("self", self)
                .executeUpdate();
        em.createQuery("DELETE FROM SwitchyardCutMemberEntity m WHERE m.cutId IN (SELECT c.cutId FROM SwitchyardCutEntity c WHERE c.sourceCluster <> :self)")
                .setParameter("self", self)
                .executeUpdate();
        em.createQuery("DELETE FROM SwitchyardCutEntity c WHERE c.sourceCluster <> :self").setParameter("self", self).executeUpdate();
        em.createQuery("DELETE FROM SwitchyardDispatchEntity d WHERE d.sourceCluster <> :self").setParameter("self", self).executeUpdate();
        int copied = em.createQuery("DELETE FROM SwitchyardObligationEntity b WHERE b.sourceCluster <> :self").setParameter("self", self)
                .executeUpdate();
        em.flush();
        return copied;
    }

    /**
     * Removes up to {@code limit} groups, cuts and receipts of ended cycles: of every epoch but the running one while recording, of every epoch
     * while sleeping, including work a transaction committed after the sleep. Without a stored state nothing is known to have ended, so the
     * pass removes nothing; it never touches the stored state itself (R-SPI-85). The pass holds the first epoch guard stripe, so a wake or sleep
     * cannot change the epoch between reading the state and deleting.
     */
    public static Pass cleanEnded(EntityManager em, int limit) {
        em.find(SwitchyardEpochGuardEntity.class, (short) 0, LockModeType.PESSIMISTIC_WRITE);
        CaptureRecord state = StateStore.read(em).orElse(null);
        if (state == null) {
            return Pass.NONE;
        }
        String running = state.state() == CaptureState.RECORDING ? state.recordingEpoch() : null;

        List<String> groups = ended(em, "SELECT DISTINCT b.groupId FROM SwitchyardObligationEntity b", "b.epoch", "b.groupId", String.class, running)
                .setMaxResults(limit)
                .getResultList();
        if (!groups.isEmpty()) {
            removeGroups(em, groups);
        }
        List<SwitchyardCutEntity> cuts = ended(em, "SELECT c FROM SwitchyardCutEntity c", "c.epoch", "c.cutId", SwitchyardCutEntity.class, running)
                .setMaxResults(limit)
                .getResultList();
        if (!cuts.isEmpty()) {
            em.createQuery("DELETE FROM SwitchyardCutMemberEntity m WHERE m.cutId IN :cuts")
                    .setParameter("cuts", cuts.stream().map(SwitchyardCutEntity::getCutId).toList())
                    .executeUpdate();
            cuts.forEach(em::remove);
        }
        List<SwitchyardReceiptEntity> receipts = ended(em, "SELECT r FROM SwitchyardReceiptEntity r", "r.epoch",
                "r.epoch, r.sourceCluster, r.realmId, r.obligationId", SwitchyardReceiptEntity.class, running)
                .setMaxResults(limit)
                .getResultList();
        receipts.forEach(em::remove);
        List<SwitchyardReceiptListEntity> lists = ended(em, "SELECT l FROM SwitchyardReceiptListEntity l", "l.epoch",
                "l.epoch, l.sourceCluster, l.realmId, l.obligationId, l.attemptId, l.listedObligationId", SwitchyardReceiptListEntity.class, running)
                .setMaxResults(limit)
                .getResultList();
        lists.forEach(em::remove);
        List<SwitchyardListedAttemptEntity> listed = ended(em, "SELECT l FROM SwitchyardListedAttemptEntity l", "l.epoch",
                "l.epoch, l.realmId, l.attemptId, l.obligationId", SwitchyardListedAttemptEntity.class, running)
                .setMaxResults(limit)
                .getResultList();
        listed.forEach(em::remove);
        List<SwitchyardReleaseEntity> releases = ended(em, "SELECT r FROM SwitchyardReleaseEntity r", "r.epoch", "r.obligationId",
                SwitchyardReleaseEntity.class, running)
                .setMaxResults(limit)
                .getResultList();
        releases.forEach(em::remove);
        em.flush();
        return new Pass(groups.size(), cuts.size(), receipts.size(), lists.size() + listed.size(), releases.size(), groups.size() == limit
                || cuts.size() == limit || receipts.size() == limit || lists.size() == limit || listed.size() == limit || releases.size() == limit);
    }

    /**
     * Runs cleanup passes, each in a transaction of its own, until one leaves nothing more or {@code maxPasses} have run. Returns the last pass,
     * whose {@code more} tells whether to continue later.
     */
    public static Pass clean(Function<Function<EntityManager, Pass>, Pass> inTransaction, int limit, int maxPasses) {
        Pass pass = Pass.NONE;
        for (int i = 0; i < maxPasses; i++) {
            pass = inTransaction.apply(em -> cleanEnded(em, limit));
            if (!pass.more()) {
                break;
            }
        }
        return pass;
    }

    private static <T> TypedQuery<T> ended(EntityManager em, String select, String epoch, String order, Class<T> type, String running) {
        TypedQuery<T> query = em.createQuery(select + (running == null ? "" : " WHERE " + epoch + " <> :running") + " ORDER BY " + order, type);
        return running == null ? query : query.setParameter("running", running);
    }

    private static void removeGroups(EntityManager em, List<String> groups) {
        Set<String> obligations = new TreeSet<>();
        Set<String> owners = new TreeSet<>();
        for (Object[] member : em.createQuery("SELECT b.obligationId, b.ownerKey, b.containerKey FROM SwitchyardObligationEntity b"
                + " WHERE b.groupId IN :groups", Object[].class).setParameter("groups", groups).getResultList()) {
            obligations.add((String) member[0]);
            owners.addAll(DispatchStore.owners((String) member[1], (String) member[2]));
        }
        if (!owners.isEmpty()) {
            em.createQuery("DELETE FROM SwitchyardOwnerEntity o WHERE o.ownerKey IN :owners AND o.obligationId IN :obligations")
                    .setParameter("owners", owners)
                    .setParameter("obligations", obligations)
                    .executeUpdate();
        }
        em.createQuery("DELETE FROM SwitchyardObligationEntity b WHERE b.groupId IN :groups").setParameter("groups", groups).executeUpdate();
        em.createQuery("DELETE FROM SwitchyardDispatchEntity d WHERE d.groupId IN :groups").setParameter("groups", groups).executeUpdate();
    }
}
